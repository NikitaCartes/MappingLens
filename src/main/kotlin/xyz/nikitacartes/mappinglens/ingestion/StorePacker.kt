package xyz.nikitacartes.mappinglens.ingestion

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.slf4j.LoggerFactory
import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.data.GitCraftStore
import xyz.nikitacartes.mappinglens.db.PackFile
import xyz.nikitacartes.mappinglens.db.StoreFiles
import xyz.nikitacartes.mappinglens.db.ZipJar
import xyz.nikitacartes.mappinglens.service.ClassJar
import xyz.nikitacartes.mappinglens.version.VersionCatalog
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import kotlin.io.path.extension
import kotlin.io.path.exists
import kotlin.io.path.getLastModifiedTime
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name

/**
 * Copies what the program reads from the GitCraft store into the two [PackFile]s, and deletes the old
 * files of the store after that.
 *
 * GitCraft reads the files of a version until the commit of that version. A later run skips the version,
 * so the files are of no more use to GitCraft. When GitCraft needs a file again, it downloads the file.
 */
class StorePacker(private val config: AppConfig) {
    private val log = LoggerFactory.getLogger(StorePacker::class.java)
    private val root = config.sources.artifactStorePath()
    private val loose = StoreFiles(root)

    // The files on the disk alone, in every namespace: a file that one configuration leaves out can be read by another.
    private val sources = config.sources.copy(packs = "")
    private val store = GitCraftStore(root, Paths.get(config.sources.intermediaryMappings))

    private class Item(
        val path: Path, val pack: PackFile, val replaced: List<String>,
        /** The version and the start of the file name, for a jar that has relatives in other versions. */
        val role: Pair<String, String>? = null,
        val keeps: (String) -> Boolean,
    )

    /**
     * Packs the store, and deletes the files that are older than [deleteAfter] when it is set. A list of
     * the packed files goes to [list], in the format of `find -printf '%p %s\n'`. Returns the files that failed.
     */
    fun run(deleteAfter: Duration?, list: Path?): List<Path> {
        PackFile.create(StoreFiles.jarsPack(config.databasePath)).use { jars ->
            PackFile.create(StoreFiles.mappingsPack(config.databasePath)).use { mappings ->
                val versions = store.candidateIds()
                val read = versions.flatMap { jarItems(it, jars) + mappingItems(it, mappings) }
                val libraries = libraries(versions, jars)
                val failed = pack(read + libraries, versions)
                if (deleteAfter != null) {
                    listOf(jars, mappings).forEach(PackFile::sync)
                    delete(FileTime.from(Instant.now() - deleteAfter), read, libraries, versions)
                }
                if (list != null) {
                    val lines = (jars.files() + mappings.files()).filterKeys { it.substringBefore('/') !in setOf(LIBRARIES, LISTS) }
                    Files.write(list, lines.map { (path, size) -> "${root.resolve(path).invariantSeparatorsPathString} $size" }.sorted())
                }
                return failed
            }
        }
    }

    private fun key(path: Path) = root.relativize(path).invariantSeparatorsPathString

    private fun jarItems(version: String, pack: PackFile): List<Item> = listOf(
        sources.officialJar(version) to "",
        store.remappedJar(version, "yarn") to "merged-remapped-map_yarn",
        store.remappedJar(version, "mojmap") to "merged-remapped-map_mojmap",
        store.decompiledJar(version, "yarn") to "merged-map_yarn",
        store.decompiledJar(version, "mojmap") to "merged-map_mojmap",
    ).mapNotNull { (jar, prefix) ->
        jar?.let { Item(it, pack, sameRole(pack, it, prefix), version to prefix) { name -> name.endsWith(".class") || name.endsWith(".java") || name == "version.json" } }
    }

    /** What the pack holds in the folder of [path] for the same purpose. A new build has another name. */
    private fun sameRole(pack: PackFile, path: Path, prefix: String): List<String> {
        val folder = key(path.parent)
        return pack.list(folder).filter { it.startsWith(prefix) && it != path.name }.map { "$folder/$it" }
    }

    private fun mappingItems(version: String, pack: PackFile): List<Item> =
        (listOfNotNull(store.yarnTiny(version), store.intermediaryTiny(version)?.takeIf { it.startsWith(root) }) + store.mojmapTinies(version))
            .map { tiny -> Item(tiny, pack, if ("-yarn-build." in tiny.name) sameRole(pack, tiny, "$version-yarn-build.") else emptyList()) { true } }

    /** The jars with the role of [item] in its own version and in the ones before it, the nearest one first. */
    private fun relatives(item: Item, versions: List<String>): List<String> {
        val (version, prefix) = item.role ?: return emptyList()
        val folder = key(item.path.parent.parent)
        return versions.subList(0, versions.indexOf(version) + 1).asReversed().asSequence()
            .flatMap { other -> item.pack.list("$folder/$other").filter { it.startsWith(prefix.ifEmpty { "merged-" }) }.map { "$folder/$other/$it" } }
            .take(RELATIVES).toList()
    }

    /**
     * The intermediary names of the obfuscated classes, or the mojmap names of a version without them. An
     * obfuscated name has no package, and a class with one keeps its name.
     */
    private fun stableNames(version: String): Map<String, String> =
        (listOfNotNull(store.intermediaryTiny(version) ?: store.yarnTiny(version)).ifEmpty { store.mojmapTinies(version) })
            .filter { it.exists() }.flatMap { Files.readAllLines(it) }.map { it.split('\t') }
            .filter { it.size > 2 && (it[0] == "c" || it[0] == "CLASS") && '/' !in it[1] && it[2].isNotEmpty() }.associate { it[1] to it[2] }

    /** The libraries that the versions name, and the list of them for each version. */
    private fun libraries(versions: List<String>, pack: PackFile): List<Item> {
        val names = versions.flatMapTo(sortedSetOf()) { version ->
            val list = key(sources.libraryList(version))
            if (pack.size(list) != null && loose.names(root.resolve("mc-versions/$version")).isEmpty()) return@flatMapTo emptyList()
            val libraries = sources.newestMcMeta(version)?.let(sources::libraryBasenames).orEmpty()
            val text = libraries.joinToString("\n").encodeToByteArray()
            if (libraries.isNotEmpty() && pack.open(list)?.read("")?.contentEquals(text) != true) pack.add(list, text.size.toLong(), 0, mapOf("" to text))
            libraries
        }
        return names.map { root.resolve(LIBRARIES).resolve(it) }.filter { it.isRegularFile() }.map { Item(it, pack, emptyList(), keeps = ClassJar::isOnClassPath) }
    }

    private fun pack(items: List<Item>, versions: List<String>): List<Path> {
        val todo = items.filterNot { it.pack.holds(key(it.path), it.path) }
        if (todo.isEmpty()) return emptyList()
        log.info("Packing {} files", todo.size)
        val failed = ArrayList<Path>()
        readAhead(todo, ::contents) { item, files ->
            try {
                item.pack.add(
                    key(item.path), Files.size(item.path), item.path.getLastModifiedTime().toMillis(), files.getOrThrow(),
                    stableNames = if (item.role?.second == "") stableNames(item.role.first) else emptyMap(),
                    relatives = relatives(item, versions), replaced = item.replaced,
                )
            } catch (e: Exception) {
                log.error("Failed to pack {}: {}", item.path, e.message, e)
                failed.add(item.path)
            }
        }
        log.info("Packed {} files", todo.size - failed.size)
        return failed
    }

    private fun contents(item: Item): Map<String, ByteArray> {
        if (item.path.extension != "jar") return mapOf("" to Files.readAllBytes(item.path))
        val isLibrary = item.path.parent.name == LIBRARIES
        return ZipJar(item.path).use { jar ->
            jar.names.filter(item.keeps).associateWith { name -> jar.read(name)!!.let { if (isLibrary) withoutCode(it) else it } }
        }
    }

    /** The compiler reads the declarations of a library and never the code. */
    private fun withoutCode(bytes: ByteArray): ByteArray =
        ClassWriter(0).also { ClassReader(bytes).accept(it, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG) }.toByteArray()

    /**
     * Deletes the files that did not change since [limit]. A file that the program reads goes away only
     * when its pack holds it. The folders stay, because they tell which versions the store knows.
     */
    private fun delete(limit: FileTime, read: List<Item>, libraries: List<Item>, versions: List<String>) {
        val unpacked = (read + libraries).filterNot { it.pack.holds(key(it.path), it.path) }.mapTo(HashSet()) { it.path }
        var count = 0
        var size = 0L
        fun delete(files: List<Path>) = files.filter { it !in unpacked && it.isRegularFile() && it.getLastModifiedTime() < limit }.forEach {
            val bytes = Files.size(it)
            try {
                Files.delete(it)
                size += bytes
                count++
            } catch (e: IOException) {
                log.warn("Failed to delete {}: {}", it, e.message)
            }
        }
        for (folder in listOf("mc-versions", "remapped-mc", "decompiled")) {
            children(root.resolve(folder)).filter { it.isDirectory() }.forEach { delete(children(it)) }
        }
        delete(children(root.resolve("mappings")))

        val metadata = children(root.resolve("mc-meta/mojang-launcher")).groupBy { VersionCatalog.canonicalFromMetaName(it.name) }
        metadata.forEach { (version, files) -> if (version != null) delete(files.sortedByDescending { it.getLastModifiedTime() }.drop(1)) }

        // GitCraft needs the libraries to build a version, and the next version uses most of the same ones.
        val recent = versions.filter { loose.names(root.resolve("mc-versions/$it")).isNotEmpty() } + versions.takeLast(1)
        val used = recent.flatMapTo(HashSet()) { sources.newestMcMeta(it)?.let(sources::libraryBasenames).orEmpty() }
        delete(libraries.map { it.path }.filter { it.name !in used })
        log.info("Deleted {} files of {} MB that did not change since {}", count, size / 1_000_000, limit)
    }

    private fun children(folder: Path): List<Path> = if (folder.isDirectory()) Files.list(folder).use { it.toList() } else emptyList()

    private companion object {
        const val LIBRARIES = "libraries"
        const val LISTS = "library-lists"

        /** An unobfuscated variant stands between two versions, so the nearest jar alone is not enough. */
        const val RELATIVES = 4
    }
}
