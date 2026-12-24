package xyz.nikitacartes.mappinglens.db

import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/** The files of one jar, which lies on the disk or in a [PackFile]. */
interface Jar : AutoCloseable {
    /** In ascending order, so that the index does not depend on where the jar lies. */
    val names: List<String>
    fun read(name: String): ByteArray?
}

class ZipJar(private val zip: ZipFile) : Jar {
    constructor(path: Path) : this(ZipFile(path.toFile()))

    override val names: List<String> get() = zip.entries().asSequence().filter { !it.isDirectory }.map { it.name }.sorted().toList()
    override fun read(name: String): ByteArray? = zip.getEntry(name)?.let { entry -> zip.getInputStream(entry).use { it.readBytes() } }
    override fun close() = zip.close()
}

/**
 * The GitCraft store at [root]. GitCraft writes files to the disk, and the `pack` command moves them to
 * the packs. A path names the same file in both places, and the file on the disk comes first.
 */
class StoreFiles(private val root: Path, private val packPaths: List<Path> = emptyList(), private val openJarLimit: Int = 128) : AutoCloseable {
    // The first run of the `pack` command can come while the server runs, so a missing pack is looked for again.
    private val opened = ConcurrentHashMap<Path, PackFile>()
    private val packs: List<PackFile>
        get() = packPaths.mapNotNull { path -> opened[path] ?: if (Files.exists(path)) opened.computeIfAbsent(path, PackFile::open) else null }

    private val openJars = object : LinkedHashMap<Path, ZipFile>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<Path, ZipFile>): Boolean =
            (size > openJarLimit).also { if (it) eldest.value.close() }
    }

    /** The name of [path] in a pack, or null for a path outside of the store. */
    private fun key(path: Path): String? = if (path.startsWith(root)) root.relativize(path).invariantSeparatorsPathString else null

    fun exists(path: Path): Boolean = Files.exists(path) || key(path)?.let { key -> packs.any { it.size(key) != null } } == true

    /** The names of the files and of the folders in [folder]. */
    fun names(folder: Path): Set<String> {
        val names = HashSet<String>()
        if (folder.isDirectory()) Files.list(folder).use { all -> all.forEach { names += it.name } } else names += committed(folder).keys
        key(folder)?.let { key -> packs.forEach { names += it.list(key); names += it.folders(key) } }
        return names
    }

    /** The first jar of [folder] with [prefix]. A jar on the disk is newer than the one in a pack. */
    fun firstJar(folder: Path, prefix: String): Path? {
        fun List<String>.first() = filter { it.startsWith(prefix) && it.endsWith(".jar") }.minOrNull()?.let(folder::resolve)
        val loose = if (folder.isDirectory()) Files.list(folder).use { all -> all.map { it.name }.toList() } else emptyList()
        return loose.first() ?: key(folder)?.let { key -> packs.firstNotNullOfOrNull { it.list(key).first() } }
    }

    /** The identity of a file. GitCraft puts the ids of the inputs in the name, and a pack keeps the size. */
    fun stamp(path: Path): String =
        "${path.name}|" + when {
            Files.exists(path) -> Files.size(path)
            else -> packs.firstNotNullOfOrNull { key(path)?.let(it::size) } ?: committed(path.parent).getValue(path.name)
        }

    /**
     * Opens the jar at [path] for one request, which closes it. A second file of the same jar stays open
     * here, because Java reads the list of the entries one time for all open files of a jar. That list
     * costs more than the read of a class. Windows does not let GitCraft replace an open file, so nothing
     * stays open there.
     */
    fun open(path: Path): Jar {
        val zip = try {
            if (File.separatorChar == '/') synchronized(openJars) { openJars[path] ?: openJars.put(path, ZipFile(path.toFile())) }
            ZipFile(path.toFile())
        } catch (e: NoSuchFileException) {
            return packed(path) ?: throw e
        }
        return ZipJar(zip)
    }

    /** The content of a file that is not a jar. */
    fun read(path: Path): ByteArray = try {
        Files.readAllBytes(path)
    } catch (e: NoSuchFileException) {
        packed(path)?.read("") ?: git(path.parent.parent, "cat-file", "blob", "HEAD:${path.parent.name}/${path.name}") ?: throw e
    }

    private val committedFolders = ConcurrentHashMap<Path, Map<String, Long>>()

    /** The files of [folder] with their sizes in the last commit of a git repository that has no working tree. */
    private fun committed(folder: Path): Map<String, Long> = committedFolders.computeIfAbsent(folder) {
        git(folder.parent, "ls-tree", "-l", "HEAD", "${folder.name}/")?.decodeToString().orEmpty().lines().filter { it.isNotEmpty() }
            .associate { it.substringAfterLast('/') to it.substringBefore('\t').substringAfterLast(' ').toLong() }
    }

    private fun git(repository: Path?, vararg args: String): ByteArray? {
        if (repository == null || !Files.exists(repository.resolve("HEAD"))) return null
        val process = ProcessBuilder("git", "-C", repository.toString(), *args).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        return process.inputStream.readBytes().takeIf { process.waitFor() == 0 }
    }

    private fun packed(path: Path): Jar? = key(path)?.let { key -> packs.firstNotNullOfOrNull { it.open(key) } }

    /** Closes the files that stay open between the requests. A later call opens them again. */
    override fun close() {
        packPaths.forEach { opened.remove(it)?.close() }
        synchronized(openJars) {
            openJars.values.forEach { it.close() }
            openJars.clear()
        }
    }

    companion object {
        /** `mappinglens.db` gives `mappinglens-jars.db`, which holds everything that the server reads. */
        fun jarsPack(databasePath: String): Path = pack(databasePath, "jars")

        /** The mapping files, which only a new index of a version reads. */
        fun mappingsPack(databasePath: String): Path = pack(databasePath, "mappings")

        private fun pack(databasePath: String, name: String): Path {
            val main = Paths.get(databasePath).toAbsolutePath()
            return main.resolveSibling("${main.fileName.toString().removeSuffix(".db")}-$name.db")
        }
    }
}
