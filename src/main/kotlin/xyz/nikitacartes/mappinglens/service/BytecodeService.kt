package xyz.nikitacartes.mappinglens.service

import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.config.lruCache
import xyz.nikitacartes.mappinglens.db.IndexFile
import xyz.nikitacartes.mappinglens.ingestion.GitSourceRepository
import xyz.nikitacartes.mappinglens.ingestion.JarAnalyzer
import xyz.nikitacartes.mappinglens.model.BlameResponse
import xyz.nikitacartes.mappinglens.model.BytecodeResponse
import xyz.nikitacartes.mappinglens.model.SourceResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import org.objectweb.asm.commons.Remapper

class BytecodeService(private val config: AppConfig, private val file: IndexFile) {

    // The names of the members by their obfuscated keys. The limit comes from `cache.name-maps`.
    private val nameMapCache = lruCache<Pair<String, String>, BytecodeNameMaps>(config.cache.nameMaps)

    /**
     * Loads a JAR for the version and produces a textual disassembly via ASM Textifier.
     *
     * For `yarn`/`mojmap`, the pre-remapped JAR under `artifact-store/remapped-mc/{version}/`
     * is used directly with the requested class name, so no name has to be looked up. The
     * obfuscated merged JAR plus a remapper over the index is used as the fallback (and is required for the `intermediary` namespace).
     */
    fun bytecode(versionId: String, className: String, namespace: String): BytecodeResponse? {
        if (namespace == "yarn" || namespace == "mojmap") {
            config.sources.remappedJar(versionId, namespace)?.let { remappedJar ->
                config.sources.open(remappedJar).use { JarAnalyzer.disassembleText(it, className) }?.let { text ->
                    return BytecodeResponse(versionId, className, text)
                }
            }
        }
        val obfName = resolveObfName(versionId, className, namespace) ?: return null
        val jar = locateJar(versionId) ?: return null
        val remapper = bytecodeRemapper(versionId, namespace)
        val text = config.sources.open(jar).use { JarAnalyzer.disassembleText(it, obfName, remapper) } ?: return null
        return BytecodeResponse(versionId, className, text)
    }

    fun source(versionId: String, className: String, namespace: String): SourceResponse? {
        val mappingType = if (namespace == "mojmap") "mojmap" else "yarn"
        val sourceClassName = resolveSourceClassName(versionId, className, namespace, mappingType) ?: className
        // Nested classes (Outer$Inner) live in the top-level class's .java file, so strip the
        // "$Inner" suffix to find the file. Try {root}/{version}/{file} first, then {root}/{file}.
        val rel = "${sourceClassName.substringBefore('$')}.java"
        val source = sourceText(versionId, mappingType, rel) ?: return null
        return SourceResponse(versionId, sourceClassName, mappingType, source, rel)
    }

    /** The text of one source file, out of the decompiled jar or else out of the source repository. */
    fun sourceText(versionId: String, mappingType: String, relativePath: String): String? {
        readSourceFromArtifactStore(versionId, mappingType, relativePath)?.let { return it }
        val rootPath = Paths.get(if (mappingType == "yarn") config.sources.yarnRepo else config.sources.mojmapRepo)
        if (!rootPath.exists()) return null
        val gitSource = GitSourceRepository(rootPath)
        if (gitSource.isGitWorkTree()) return gitSource.read(versionId, relativePath)
        val file = GitSourceRepository.filesystemSourceRoot(rootPath)?.resolve(relativePath) ?: return null
        return if (Files.isRegularFile(file)) Files.readString(file) else null
    }

    /**
     * Version that last changed each line of the class source, line 1 first.
     *
     * ponytail: the git worktree answers this, the decompiled-source jars cannot. A version that is
     * indexed from the artifact store alone therefore has no blame.
     */
    fun blame(versionId: String, className: String, namespace: String): BlameResponse? {
        val mappingType = if (namespace == "mojmap") "mojmap" else "yarn"
        val rootPath = Paths.get(if (mappingType == "yarn") config.sources.yarnRepo else config.sources.mojmapRepo)
        if (!rootPath.exists()) return null
        val sourceClassName = resolveSourceClassName(versionId, className, namespace, mappingType) ?: className
        val rel = "${sourceClassName.substringBefore('$')}.java"
        val perLine = GitSourceRepository(rootPath).blame(versionId, rel) ?: return null
        val (versions, lines) = blameIndex(perLine, variantBases(perLine.toSet()))
        return BlameResponse(versionId, sourceClassName, mappingType, rel, versions, lines)
    }

    /**
     * The per-line versions of a blame as the distinct list the response carries plus one index per
     * line into that list. Every id in [variantBase] is replaced by the version it is a variant of,
     * before the list is cut, so a base and its variant fold into one entry. Pure over the two
     * inputs (no repository, no database), so it is unit-testable.
     */
    internal fun blameIndex(perLine: List<String>, variantBase: Map<String, String>): Pair<List<String>, List<Int>> {
        val lines = perLine.map { variantBase[it] ?: it }
        val versions = lines.distinct()
        val index = versions.withIndex().associate { (i, v) -> v to i }
        return versions to lines.map { index.getValue(it) }
    }

    /**
     * The `_unobfuscated` ids among [ids], each mapped to the version it is a variant of. A variant
     * is a second pass over a build already indexed, so its commit changes only how the decompiler
     * named things. Blaming a line on the variant reports a rename as a change and names a version
     * that `/versions` does not list, so the line is attributed to the base version instead.
     */
    private fun variantBases(ids: Set<String>): Map<String, String> {
        val index = file.index()
        return ids.mapNotNull { id -> index.version(id)?.variantOf?.let { id to it } }.toMap()
    }

    /**
     * Class names in [versionId] and [namespace] whose simple name is the simple name of [className].
     * A 404 hint for a class that moved package (`.../monster/ZombifiedPiglin` became
     * `.../monster/zombie/ZombifiedPiglin` in 1.21.11) or for an ambiguous simple name.
     */
    fun classCandidates(versionId: String, className: String, namespace: String, limit: Int = 10): List<String> =
        file.index().names(versionId)?.classesInAnyPackage(namespace, className.substringAfterLast('/')).orEmpty()
            .mapNotNull { it.name(namespace) }.take(limit)

    private fun readSourceFromArtifactStore(versionId: String, mappingType: String, relativePath: String): String? {
        val sourceJar = config.sources.decompiledSourceJar(versionId, mappingType) ?: return null
        return config.sources.open(sourceJar).use { zip ->
            val entry = zip.getEntry(relativePath) ?: return null
            zip.getInputStream(entry).bufferedReader().use { it.readText() }
        }
    }

    private fun resolveSourceClassName(versionId: String, className: String, fromNamespace: String, toMappingType: String): String? {
        val names = file.index().names(versionId) ?: return null
        // A class that moved package misses on its full name, and a bare simple name never matches
        // one. Both resolve when exactly one class of this version carries that simple name.
        return names.classNamed(fromNamespace, className)?.name(toMappingType)
            ?: names.classesInAnyPackage(fromNamespace, className.substringAfterLast('/')).singleOrNull()?.name(toMappingType)
    }

    private fun resolveObfName(versionId: String, className: String, namespace: String): String? =
        file.index().names(versionId)?.classNamed(namespace, className)?.obfuscated

    private data class BytecodeNameMaps(
        val classes: Map<String, String>,
        val methods: Map<MemberKey, String>,
        val fields: Map<MemberKey, String>,
    )

    private data class MemberKey(val owner: String, val name: String, val descriptor: String)

    private fun bytecodeRemapper(versionId: String, namespace: String): Remapper? {
        if (namespace == "obfuscated" || namespace == "obf") return null
        val key = versionId to namespace
        val maps = nameMapCache[key] ?: loadBytecodeNameMaps(versionId, namespace).also { nameMapCache[key] = it }
        if (maps.classes.isEmpty() && maps.methods.isEmpty() && maps.fields.isEmpty()) return null
        return object : Remapper() {
            override fun map(internalName: String): String = maps.classes[internalName] ?: internalName

            override fun mapMethodName(owner: String, name: String, descriptor: String): String =
                maps.methods[MemberKey(owner, name, descriptor)] ?: name

            override fun mapFieldName(owner: String, name: String, descriptor: String): String =
                maps.fields[MemberKey(owner, name, descriptor)] ?: name
        }
    }

    private fun loadBytecodeNameMaps(versionId: String, namespace: String): BytecodeNameMaps {
        val classes = HashMap<String, String>()
        val methods = HashMap<MemberKey, String>()
        val fields = HashMap<MemberKey, String>()
        for (cls in file.index().names(versionId)?.classes.orEmpty()) {
            val owner = cls.obfuscated ?: continue
            classes[owner] = cls.name(namespace) ?: owner
            for (member in cls.methods + cls.fields) {
                val key = MemberKey(owner, member.obfuscated ?: continue, member.obfuscatedDesc ?: continue)
                (if (member.isMethod) methods else fields)[key] = member.name(namespace) ?: continue
            }
        }
        return BytecodeNameMaps(classes, methods, fields)
    }

    private fun locateJar(versionId: String): Path? {
        val jarsDir = config.sources.minecraftJarsPath()
        val versionDir = jarsDir.resolve(versionId)
        if (!versionDir.exists() || !versionDir.isDirectory()) return null
        val candidates = Files.list(versionDir).use { stream ->
            stream.filter { p -> p.name.endsWith(".jar") }.toList()
        }
        // Prefer "merged-*.jar", then "client-*.jar"
        return candidates.firstOrNull { it.name.startsWith("merged-") }
            ?: candidates.firstOrNull { it.name.startsWith("client") }
            ?: candidates.firstOrNull()
    }
}
