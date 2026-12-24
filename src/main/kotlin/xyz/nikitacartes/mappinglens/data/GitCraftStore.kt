package xyz.nikitacartes.mappinglens.data

import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.db.IndexFile
import xyz.nikitacartes.mappinglens.ingestion.CorrespondenceResolver
import xyz.nikitacartes.mappinglens.ingestion.JarDeclarations
import xyz.nikitacartes.mappinglens.ingestion.MojmapMerge
import xyz.nikitacartes.mappinglens.ingestion.TinyV2Parser
import xyz.nikitacartes.mappinglens.ingestion.UnifiedClassEntry
import xyz.nikitacartes.mappinglens.ingestion.UnobfuscatedJarScanner
import xyz.nikitacartes.mappinglens.version.VersionCatalog
import xyz.nikitacartes.mappinglens.version.VersionMeta
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.stream.Collectors
import java.util.zip.ZipFile
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/**
 * Read-only access to the GitCraft data store, keyed by **canonical version id** (the space-form
 * name; see REWRITE_PLAN.md section 5–section 6). This is the single place that knows the on-disk layout.
 *
 * Mapping tiny files have deterministic names, so they are resolved by membership in a cached
 * directory listing. Jar files embed unpredictable ids (`...-id_eb144c0d-6f27430b.jar`), so they are
 * resolved by glob over the (small) per-version directory and cached. Nothing here is ever written.
 */
class GitCraftStore(
    val artifactStore: Path,
    val intermediaryMappingsDir: Path,
    /** Intermediary for the unobfuscated releases; see `SourcesConfig.unobfuscatedIntermediaryMappings`. */
    val unobfuscatedIntermediaryDir: Path? = null,
    val catalog: VersionCatalog = VersionCatalog.load(artifactStore),
    /**
     * The named namespaces to read; see `AppConfig.mappings`. A namespace left out is resolved as if
     * the store held no file for it, which is what a store built without it looks like anyway.
     */
    val mappings: Set<String> = AppConfig.ALL_MAPPINGS,
) {
    private val log = LoggerFactory.getLogger(GitCraftStore::class.java)
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val mappingsDir = artifactStore.resolve("mappings")
    private val decompiledDir = artifactStore.resolve("decompiled")
    private val remappedDir = artifactStore.resolve("remapped-mc")
    private val mcVersionsDir = artifactStore.resolve("mc-versions")

    // The mappings dir holds thousands of files for ~600 versions; list it once.
    private val mappingNames: Set<String> by lazy { listNames(mappingsDir) }
    private val intermediaryNames: Set<String> by lazy { listNames(intermediaryMappingsDir) }
    private val unobfuscatedIntermediaryNames: Set<String> by lazy {
        unobfuscatedIntermediaryDir?.let { listNames(it) } ?: emptySet()
    }

    private val jarCache = ConcurrentHashMap<String, Optional<Path>>()

    /** Resolved on-disk sources for one version. */
    data class VersionSources(
        val canonical: String,
        val intermediary: Path?,
        val yarn: Path?,
        val mojmaps: List<Path>,
        /** True for Mojang's pre-deobfuscated releases (26.x / `_unobfuscated`) with no tiny mappings. */
        val unobfuscated: Boolean,
        val unobfuscatedJar: Path?,
        val meta: VersionMeta?,
        /**
         * Intermediary tiny for an [unobfuscated] version, whose `official` namespace is the
         * unobfuscated name. It names the jar rather than replacing it, so it decorates the scan
         * instead of taking the mapping path.
         */
        val unobfuscatedIntermediary: Path? = null,
    ) {
        val hasYarn get() = yarn != null
        val hasIntermediary get() = intermediary != null

        /**
         * True when intermediary names are available for this version — what `versions.has_intermediary`
         * records. Yarn's merged tiny v2 is official->intermediary->named, so a yarn file carries the
         * intermediary namespace even when no standalone intermediary tiny was downloaded (the artifact
         * store only holds those up to 20w09a). [CorrespondenceResolver] reads that column already.
         */
        val hasIntermediaryNames get() = intermediary != null || yarn != null || unobfuscatedIntermediary != null

        /**
         * True when the `official` namespace already holds the Mojang name. Mojang's unobfuscated
         * releases publish no obfuscation mappings, so no mojmap tiny exists and none is needed.
         * The intermediary of those releases comes from its own repository, and membership in that
         * repository is what marks a version as unobfuscated once yarn covers it too.
         */
        val officialIsMojmap get() = unobfuscated || unobfuscatedIntermediary != null
        val hasMojmap get() = mojmaps.isNotEmpty() || officialIsMojmap
        val hasAny get() = hasYarn || hasIntermediary || mojmaps.isNotEmpty() || (unobfuscated && unobfuscatedJar != null)
    }

    // ---------------------------------------------------------------- mapping tiny resolution

    /**
     * FabricMC/intermediary spells two of its files with underscores where the Mojang launcher id
     * uses dots (`mappings/1_16_combat-0.tiny` for `1.16_combat-0`). GitCraft carries the same table
     * as `GitCraftQuirks.yarnInconsistentVersionNaming` and normalizes on read, so only this
     * repository is affected. Left untranslated, the repository's own spelling enters [versionIds]
     * as a second, intermediary-only version next to the real one, and the real one never finds its
     * intermediary tiny.
     */
    private val intermediaryFileStem = mapOf(
        "1.15_combat-6" to "1_15_combat-6",
        "1.16_combat-0" to "1_16_combat-0",
    )
    private val canonicalOfIntermediaryFileStem = intermediaryFileStem.entries.associate { (k, v) -> v to k }

    /** Intermediary mappings (tiny v1). Prefers the dedicated intermediary repo over artifact-store. */
    fun intermediaryTiny(version: String): Path? {
        val stem = intermediaryFileStem[version] ?: version
        if ("$stem.tiny" in intermediaryNames) return intermediaryMappingsDir.resolve("$stem.tiny")
        if ("$version-intermediary.tiny" in intermediaryNames) return intermediaryMappingsDir.resolve("$version-intermediary.tiny")
        if ("$version-intermediary.tiny" in mappingNames) return mappingsDir.resolve("$version-intermediary.tiny")
        return null
    }

    /**
     * Intermediary tiny for an unobfuscated version (tiny v1, `official`->`intermediary`, where
     * `official` is the unobfuscated name). Kept apart from [intermediaryTiny] because the two come
     * from different repositories and mean different things for the same version id.
     */
    fun unobfuscatedIntermediaryTiny(version: String): Path? =
        unobfuscatedIntermediaryDir?.takeIf { "$version.tiny" in unobfuscatedIntermediaryNames }
            ?.resolve("$version.tiny")

    /** Yarn merged mappings (tiny v2, official->intermediary->named), highest build number. */
    fun yarnTiny(version: String): Path? {
        if ("yarn" !in mappings) return null
        val prefix = "$version-yarn-build."
        return mappingNames.asSequence()
            .filter { it.startsWith(prefix) && it.endsWith(".tiny") && !it.contains("-constants") && !it.contains("-unpick") }
            .maxByOrNull { it.removePrefix(prefix).removeSuffix(".tiny").toIntOrNull() ?: -1 }
            ?.let { mappingsDir.resolve(it) }
    }

    /**
     * Mojmap tiny files (official->named): the combined `-moj`, or the separate client+server pair.
     * Current GitCraft writes the pair only, because it names the file after the jar it maps. The
     * combined name stays supported: a store built before GitCraft's pipeline refactor holds those
     * files, and such a store must stay readable.
     */
    fun mojmapTinies(version: String): List<Path> =
        if ("mojmap" !in mappings) emptyList()
        else listOf("$version-moj.tiny", "$version-client-moj.tiny", "$version-server-moj.tiny")
            .filter { it in mappingNames }
            .map { mappingsDir.resolve(it) }

    // ---------------------------------------------------------------- jar resolution (glob + cache)

    /** Decompiled `.java` source jar for yarn/mojmap. */
    fun decompiledJar(version: String, namespace: String): Path? =
        cachedJar("dec|$version|$namespace") { firstJar(decompiledDir.resolve(version), "merged-map_$namespace") }

    /** Remapped (named) `.class` jar for yarn/mojmap — used for bytecode. */
    fun remappedJar(version: String, namespace: String): Path? =
        cachedJar("rem|$version|$namespace") { firstJar(remappedDir.resolve(version), "merged-remapped-map_$namespace") }

    /** Obfuscated merged client+server jar. */
    fun obfMergedJar(version: String): Path? =
        cachedJar("obf|$version") { firstJar(mcVersionsDir.resolve(version), "merged-") }

    private fun cachedJar(key: String, resolve: () -> Path?): Path? =
        jarCache.computeIfAbsent(key) { Optional.ofNullable(resolve()) }.orElse(null)

    /** The numbers of `version.json`. A pack version is text, because it has a minor part since 25w31a. */
    data class GameInfo(
        val protocolVersion: Int?,
        val dataVersion: Int?,
        val resourcePackVersion: String?,
        val dataPackVersion: String?,
        val javaVersion: Int?,
    )

    /**
     * The `version.json` that Minecraft's own jar carries at its root (present since 18w47b). No
     * Mojang launcher manifest holds these numbers, so the jar is the only source. Null for the
     * versions published before that file existed, and for a version whose jars are not in the store.
     */
    fun gameInfo(version: String): GameInfo? {
        val jar = obfMergedJar(version) ?: remappedJar(version, "mojmap") ?: remappedJar(version, "yarn") ?: return null
        return try {
            ZipFile(jar.toFile()).use { zip ->
                val entry = zip.getEntry("version.json") ?: return null
                val obj = zip.getInputStream(entry).use { json.parseToJsonElement(it.reader().readText()) }.jsonObject
                GameInfo(
                    protocolVersion = obj.number("protocol_version"),
                    dataVersion = obj.number("world_version"),
                    resourcePackVersion = packVersion(obj["pack_version"], "resource"),
                    dataPackVersion = packVersion(obj["pack_version"], "data"),
                    javaVersion = obj.number("java_version"),
                )
            }
        } catch (e: Exception) {
            log.warn("Failed to read version.json from {}: {}", jar, e.message)
            null
        }
    }

    /**
     * The pack format of one [kind]. Mojang wrote one number for both kinds, then a number for each
     * (20w45a), then a major and a minor part for each (25w31a).
     */
    private fun packVersion(value: JsonElement?, kind: String): String? {
        val formats = value as? JsonObject ?: return (value as? JsonPrimitive)?.contentOrNull
        val major = formats.number("${kind}_major") ?: return formats.number(kind)?.toString()
        return "$major.${formats.number("${kind}_minor") ?: 0}"
    }

    private fun JsonObject.number(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

    private fun firstJar(dir: Path, prefix: String): Path? {
        if (!dir.exists() || !dir.isDirectory()) return null
        return Files.list(dir).use { stream ->
            stream.filter { it.name.startsWith(prefix) && it.name.endsWith(".jar") }
                .sorted(compareBy { it.name })
                .findFirst()
                .orElse(null)
        }
    }

    // ---------------------------------------------------------------- enumeration

    /**
     * All resolvable canonical version ids, ordered by semver. The id universe is the union of the
     * version catalog, the artifact-store version folders, and the mapping file prefixes; ids that
     * resolve to no usable data are dropped.
     */
    fun versionIds(): List<String> {
        val ids = LinkedHashSet<String>()
        ids += catalog.all().map { it.canonical }
        ids += subdirNames(decompiledDir)
        ids += subdirNames(remappedDir)
        ids += subdirNames(mcVersionsDir)
        ids += intermediaryVersionNames()
        ids += artifactMappingVersionNames()

        val resolvable = ids.filter { resolve(it).hasAny }
        log.info("Enumerated {} resolvable versions (of {} candidate ids)", resolvable.size, ids.size)
        return catalog.sorted(resolvable)
    }

    fun resolve(version: String): VersionSources {
        val intermediary = intermediaryTiny(version)
        val yarn = yarnTiny(version)
        val mojmaps = mojmapTinies(version)
        // Resolved for every version, not only the ones without tiny mappings: yarn now covers the
        // unobfuscated releases too, and this file is what tells them apart from an obfuscated
        // version that Mojang published no mappings for (everything before 19w36a).
        val unobfuscatedIntermediary = unobfuscatedIntermediaryTiny(version)
        if (intermediary == null && yarn == null && mojmaps.isEmpty()) {
            val jar = unobfuscatedJar(version)
            if (jar != null) {
                return VersionSources(
                    version, null, null, emptyList(),
                    unobfuscated = true, unobfuscatedJar = jar, meta = catalog.get(version),
                    unobfuscatedIntermediary = unobfuscatedIntermediary,
                )
            }
        }
        return VersionSources(
            version, intermediary, yarn, mojmaps, unobfuscated = false,
            // Resolved for a yarn-covered unobfuscated release too, although the mappings drive the
            // parse there. The jar is the only complete record of what the version declares, and
            // [parseUnified] reads it to fill the members the tiny file leaves out.
            unobfuscatedJar = if (unobfuscatedIntermediary != null) unobfuscatedJar(version) else null,
            meta = catalog.get(version), unobfuscatedIntermediary = unobfuscatedIntermediary,
        )
    }

    private fun unobfuscatedJar(version: String): Path? =
        remappedJar(version, "mojmap") ?: obfMergedJar(version)

    /** The jar whose names are the `official` namespace of the version. */
    private fun officialJar(src: VersionSources): Path? = src.unobfuscatedJar ?: obfMergedJar(src.canonical)

    /**
     * Everything the index reads for [version]: the format of the rows, and the name and the size of
     * each file. A version is indexed again when this set gains an entry, which happens when a new
     * yarn build, a jar or an intermediary file lands after the version was indexed. An entry that
     * goes away does not count, so a store that drops its jars keeps its index.
     */
    fun inputs(version: String): Set<String> {
        val src = resolve(version)
        val files = listOfNotNull(src.intermediary, src.unobfuscatedIntermediary, src.yarn, officialJar(src)) +
            src.mojmaps + mappings.mapNotNull { decompiledJar(version, it) }
        return files.mapTo(sortedSetOf("format $INDEX_FORMAT"), IndexFile::stamp)
    }

    // ---------------------------------------------------------------- parse convenience

    /**
     * Resolve, parse and join all of a version's mappings into the unified obf-keyed view, with the
     * access flags and the names that only the jar tells. Used by the offline indexer; the server
     * never calls this.
     */
    fun parseUnified(version: String): List<UnifiedClassEntry> {
        val src = resolve(version)
        val classes = parseMappings(src)
        val jar = officialJar(src) ?: return classes
        val official = when {
            src.officialIsMojmap -> JarDeclarations.Official.MOJMAP
            src.hasMojmap -> JarDeclarations.Official.LISTED
            else -> JarDeclarations.Official.UNLISTED
        }
        return JarDeclarations.join(classes, JarDeclarations.scan(jar), official, src.hasIntermediaryNames, src.hasYarn)
    }

    private fun parseMappings(src: VersionSources): List<UnifiedClassEntry> {
        if (src.unobfuscated && src.unobfuscatedJar != null) {
            return UnobfuscatedJarScanner.scan(
                src.unobfuscatedJar,
                src.unobfuscatedIntermediary?.let { TinyV2Parser.parse(it) },
            )
        }
        val intermediary = src.intermediary?.let { TinyV2Parser.parse(it) }
        val yarn = src.yarn?.let { TinyV2Parser.parse(it) }
        val mojmap = MojmapMerge.merge(src.mojmaps.map { TinyV2Parser.parse(it) })
        val unified = CorrespondenceResolver.resolve(intermediary, yarn, mojmap)
        if (!src.officialIsMojmap || src.mojmaps.isNotEmpty()) return unified
        // An unobfuscated release that yarn covers: the `official` namespace of the yarn tiny holds
        // the Mojang name, and no mojmap tiny exists to carry it. Read the mojmap namespace off
        // official, otherwise the version reaches the index with yarn names alone.
        return unified.map(::mojmapFromOfficial)
    }

    /** Every class of an unobfuscated release exists in both namespaces, hence `PRESENCE_BOTH`. */
    private fun mojmapFromOfficial(cls: UnifiedClassEntry): UnifiedClassEntry = cls.copy(
        mojmapName = cls.obfName,
        methods = cls.methods.map { it.copy(mojmapName = it.obfName) },
        fields = cls.fields.map { it.copy(mojmapName = it.obfName) },
        presence = CorrespondenceResolver.PRESENCE_BOTH,
    )

    // ---------------------------------------------------------------- helpers

    private fun listNames(dir: Path): Set<String> =
        if (dir.isDirectory()) Files.list(dir).use { it.map(Path::name).collect(Collectors.toSet()) } else emptySet()

    private fun subdirNames(dir: Path): List<String> =
        if (dir.isDirectory()) Files.list(dir).use { s -> s.filter { it.isDirectory() }.map(Path::name).collect(Collectors.toList()) } else emptyList()

    private fun intermediaryVersionNames(): List<String> = intermediaryNames.mapNotNull { n ->
        when {
            n.endsWith("-intermediary-v1.tiny") -> null
            n.endsWith("-intermediary.tiny") -> n.removeSuffix("-intermediary.tiny")
            n.endsWith(".tiny") -> n.removeSuffix(".tiny")
            else -> null
        }?.let { canonicalOfIntermediaryFileStem[it] ?: it }
    }

    private fun artifactMappingVersionNames(): List<String> = mappingNames.mapNotNull { n ->
        when {
            n.endsWith("-client-moj.tiny") -> n.removeSuffix("-client-moj.tiny")
            n.endsWith("-server-moj.tiny") -> n.removeSuffix("-server-moj.tiny")
            n.endsWith("-moj.tiny") -> n.removeSuffix("-moj.tiny")
            n.contains("-yarn-build.") && n.endsWith(".tiny") -> n.substringBefore("-yarn-build.")
            else -> null
        }
    }

    companion object {
        /** The format of the indexed rows. Raise it when the same files give different rows. */
        const val INDEX_FORMAT = 1
    }
}
