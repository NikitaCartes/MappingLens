package xyz.nikitacartes.mappinglens.db

import xyz.nikitacartes.mappinglens.config.lruCache
import xyz.nikitacartes.mappinglens.db.IndexFile.Companion.inTransaction
import xyz.nikitacartes.mappinglens.db.IndexFile.Companion.number
import xyz.nikitacartes.mappinglens.db.IndexFile.Companion.one
import xyz.nikitacartes.mappinglens.db.IndexFile.Companion.rows
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.sql.PreparedStatement
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.Inflater
import kotlin.concurrent.withLock

/**
 * Files of the GitCraft store in one SQLite file, each content one time.
 *
 * Two versions of Minecraft share most of their classes and their sources, so the jars of 555 versions
 * take a fiftieth of their size here. A row of `files` stands for one jar or one mapping file, and it
 * lists the numbers of the names and of the contents. A mapping file holds one content without a name.
 *
 * Most contents hold only their differences to the content of an older version, see [Delta].
 *
 * The obfuscated names change with every version, so no class of an obfuscated jar returns. The pack
 * holds such a class with the intermediary names of all classes, see [ClassNames].
 */
class PackFile private constructor(private val file: Path, writable: Boolean) : AutoCloseable {
    private class Row(val id: Int, val size: Long, val modified: Long)

    /**
     * The numbers of the names in ascending order and the content of each one. In an obfuscated jar, [stable]
     * has the number of the intermediary name of each class, or 0 for a class without one.
     */
    private class Listing(val names: IntArray, val contents: IntArray, val stable: IntArray) {
        /** The place of each intermediary name. */
        val places by lazy { IntMap(stable.size).also { map -> stable.forEachIndexed { at, name -> if (name != 0) map[name] = at } } }

        /** The content of the file with the same name in every version, or 0. */
        fun contentOf(name: Int, stableName: Int): Int {
            val at = if (stableName == 0) names.binarySearch(name) else places[stableName]
            return if (at < 0) 0 else contents[at]
        }
    }

    private class Reader(val conn: Connection) {
        private val data: PreparedStatement = conn.prepareStatement("SELECT data FROM contents WHERE id = ?")
        val inflater = Inflater()

        fun stored(id: Int): ByteArray = data.one(id) { it.getBytes(1) }!!
    }

    /** What the file held at one moment. A [StringTable] that grows is a copy, so a reader keeps its own. */
    private class State(val seen: Int, val names: StringTable, val rows: Map<String, Row>, val folders: Map<String, List<String>>)

    private val conn = IndexFile.open(file, writable)
    private val lock = ReentrantLock()
    private val idle = ConcurrentLinkedQueue<Reader>()
    private val listings = lruCache<Int, Listing>(LISTINGS)

    // A request over many versions reads a class of each one, and the next one is based on the last one.
    private val recent = lruCache<Int, ByteArray>(RECENT)

    @Volatile
    private var state = State(-1, StringTable(), emptyMap(), emptyMap())

    init {
        state()
    }

    /** What the file holds now. A call that comes while another one reads the changes gets the state before them. */
    private fun state(): State {
        if (!lock.tryLock()) return state
        try {
            val now = conn.number("PRAGMA data_version")
            if (now != state.seen) conn.inTransaction { reload(now) }
        } finally {
            lock.unlock()
        }
        return state
    }

    private fun reload(seen: Int) {
        val names = conn.rows("SELECT data FROM names WHERE first >= ${state.names.size} ORDER BY first") { inflate(it.getBytes(1)) }
            .fold(state.names) { old, block -> (if (old === state.names) old.copy() else old).also { all -> block.decodeToString().split('\n').forEach(all::add) } }
        val rows = conn.rows("SELECT path, id, size, modified FROM files ORDER BY path") { it.getString(1) to Row(it.getInt(2), it.getLong(3), it.getLong(4)) }.toMap()
        state = State(seen, names, rows, rows.keys.groupBy({ it.substringBeforeLast('/') }) { it.substringAfterLast('/') })
    }

    /** The names of the files in [folder], in ascending order. */
    fun list(folder: String): List<String> = state().folders[folder].orEmpty()

    /** The folders directly under [folder]. */
    fun folders(folder: String): List<String> =
        state().folders.keys.filter { it.substringBeforeLast('/', "") == folder }.map { it.substringAfterLast('/') }

    /** Every file with the size that it had on the disk. */
    fun files(): Map<String, Long> = state().rows.mapValues { it.value.size }

    /** The size that the file at [path] had on the disk, or null when the pack does not hold it. */
    fun size(path: String): Long? = state().rows[path]?.size

    /** Whether the pack holds [file], as the disk has it now, at [path]. */
    fun holds(path: String, file: Path): Boolean =
        state().rows[path]?.let { it.size == Files.size(file) && it.modified == Files.getLastModifiedTime(file).toMillis() } == true

    fun open(path: String): Jar? {
        val state = state()
        return listing(state, path)?.let { PackedJar(state.names, it) }
    }

    private fun listing(state: State, path: String): Listing? {
        val row = state.rows[path] ?: return null
        return listings[row.id] ?: read { reader ->
            reader.conn.rows("SELECT entries FROM files WHERE id = ${row.id}") { IntUnpacker(inflate(it.getBytes(1))) }.firstOrNull()
                ?.let { ints -> Listing(ints.nextArray(), ints.nextArray(), ints.nextArray()) }
        }?.also { listings[row.id] = it }
    }

    private inner class PackedJar(private val table: StringTable, private val listing: Listing) : Jar {
        override val names: List<String> get() = listing.names.map { table[it].orEmpty() }.sorted()

        override fun read(name: String): ByteArray? {
            val at = listing.names.binarySearch(table.find(name.ifEmpty { null }))
            if (at < 0) return null
            val content = read { it.content(listing.contents[at]) }
            return if (listing.stable.isEmpty()) content else ClassNames.decode(content, ::obfuscated)
        }

        private fun obfuscated(stable: String): String = table[listing.names[listing.places[table.find(stable)]]]!!.removeSuffix(".class")

        override fun close() = Unit
    }

    private fun Reader.content(id: Int): ByteArray {
        recent[id]?.let { return it }
        val stored = stored(id)
        val bytes = inflate(stored, inflater)
        val base = baseOf(stored)
        return (if (base == 0) bytes else Delta.apply(bytes, content(base))).also { recent[id] = it }
    }

    private fun <T> read(block: (Reader) -> T): T {
        val reader = idle.poll() ?: Reader(IndexFile.open(file, writable = false))
        return try {
            block(reader)
        } finally {
            idle += reader
        }
    }

    /**
     * Writes the [files] of the jar at [path], and reads all of them again. The jar can go away after
     * that, so a difference is an error and takes the jar out of the pack. The pack drops [replaced].
     *
     * @param stableNames the intermediary names by the names of the classes, for an obfuscated jar.
     * @param relatives jars that share most of the files, the nearest one first.
     */
    fun add(
        path: String, size: Long, modified: Long, files: Map<String, ByteArray>,
        stableNames: Map<String, String> = emptyMap(), relatives: List<String> = emptyList(), replaced: List<String> = emptyList(),
    ) {
        val state = state()
        val names = state.names.copy()
        val first = names.size
        val entries = files.entries.map { (name, bytes) -> names.add(name.ifEmpty { null }) to bytes }.sortedBy { it.first }
        // A name goes back only when the jar holds the class.
        val renamed = stableNames.filterKeys { "$it.class" in files }
        val stable = if (renamed.isEmpty()) IntArray(0) else IntArray(entries.size) { at ->
            names.add(renamed[names[entries[at].first]?.removeSuffix(".class")])
        }
        val older = relatives.mapNotNull { listing(state, it) }
        val parts = (0 until entries.size).toList().parallelStream().map { at ->
            val (name, bytes) = entries[at]
            val bases = older.map { it.contentOf(name, stable.getOrElse(at) { 0 }) }.filter { it != 0 }.distinct().take(CANDIDATES)
            (if (stable.isEmpty()) bytes else ClassNames.encode(bytes, renamed::get)) to bases
        }.toList()
        lock.withLock {
            conn.inTransaction {
                val contents = write(parts)
                if (names.size > first) {
                    val block = deflate((first until names.size).joinToString("\n") { names[it]!! }.encodeToByteArray())
                    conn.prepareStatement("INSERT INTO names(first, data) VALUES ($first, ?)").use { it.setBytes(1, block); it.executeUpdate() }
                }
                val listing = IntPacker().apply { addAll(IntArray(entries.size) { entries[it].first }); addAll(contents); addAll(stable) }.deflated()
                // ponytail: the contents of a dropped jar stay, under 1 MB for each new yarn build. A rebuild of the pack drops them.
                conn.prepareStatement("DELETE FROM files WHERE path = ?").use { ps -> (replaced + path).forEach { ps.setString(1, it); ps.executeUpdate() } }
                conn.prepareStatement("INSERT INTO files(path, size, modified, entries) VALUES (?, $size, $modified, ?)").use {
                    it.setString(1, path)
                    it.setBytes(2, listing)
                    it.executeUpdate()
                }
                reload(state.seen)
            }
        }
        val jar = open(path)!!
        val same = files.entries.parallelStream().allMatch { (name, bytes) -> bytes.contentEquals(jar.read(name)) }
        if (!same) {
            lock.withLock {
                conn.prepareStatement("DELETE FROM files WHERE path = ?").use { it.setString(1, path); it.executeUpdate() }
                reload(state.seen)
            }
            error("The pack gives other bytes for $path")
        }
    }

    /** The number of each one of [contents], which come with their possible bases. A content that the file does not hold goes into it. */
    private fun write(contents: List<Pair<ByteArray, List<Int>>>): IntArray {
        val hashes = contents.parallelStream().map { ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(it.first)).long }.toList()
        val ids = HashMap<Long, Int>()
        conn.prepareStatement("SELECT id FROM contents WHERE hash = ?").use { ps ->
            for (hash in hashes) if (hash !in ids) {
                ps.setLong(1, hash)
                ps.executeQuery().use { if (it.next()) ids[hash] = it.getInt(1) }
            }
        }
        val new = hashes.indices.filter { hashes[it] !in ids }.distinctBy { hashes[it] }
        val data = new.parallelStream().map { at ->
            val (bytes, bases) = contents[at]
            Delta.shrink(bytes, read { reader -> bases.mapNotNull { Delta.base(it, reader::stored) } })
        }.toList()
        var next = conn.number("SELECT IFNULL(MAX(id), 0) FROM contents")
        conn.prepareStatement("INSERT INTO contents(id, hash, data) VALUES (?, ?, ?)").use { ps ->
            new.forEachIndexed { at, position ->
                ids[hashes[position]] = ++next
                ps.setInt(1, next)
                ps.setLong(2, hashes[position])
                ps.setBytes(3, data[at])
                ps.executeUpdate()
            }
        }
        return IntArray(hashes.size) { ids.getValue(hashes[it]) }
    }

    /** Puts everything on the disk, so that the files on the disk can go away. */
    fun sync() = lock.withLock { conn.createStatement().use { it.execute("PRAGMA wal_checkpoint(TRUNCATE)") } }

    override fun close() {
        conn.close()
        generateSequence { idle.poll() }.forEach { it.conn.close(); it.inflater.end() }
    }

    companion object {
        /** With how many older contents a new one is compared. */
        private const val CANDIDATES = 2

        // ponytail: 70 KB each. A request over all versions reads 1,000 of them, which costs 0.2 ms each.
        private const val LISTINGS = 256

        // ponytail: 8 KB each on average, and 20 MB when all of them are among the largest classes.
        private const val RECENT = 64

        fun open(file: Path): PackFile = PackFile(file, writable = false)

        fun create(file: Path): PackFile {
            Files.createDirectories(file.parent)
            IndexFile.open(file, writable = true).use(::createTables)
            return PackFile(file, writable = true)
        }

        private fun createTables(conn: Connection) = conn.createStatement().use { st ->
            st.execute("CREATE TABLE IF NOT EXISTS names(first INTEGER PRIMARY KEY, data BLOB NOT NULL)")
            st.execute("CREATE TABLE IF NOT EXISTS contents(id INTEGER PRIMARY KEY, hash INTEGER NOT NULL UNIQUE, data BLOB NOT NULL)")
            // The number of a deleted row must not return, because a reader keeps the listing of a number.
            st.execute(
                "CREATE TABLE IF NOT EXISTS files(id INTEGER PRIMARY KEY AUTOINCREMENT, path TEXT NOT NULL UNIQUE, " +
                    "size INTEGER NOT NULL, modified INTEGER NOT NULL, entries BLOB NOT NULL)"
            )
        }
    }
}
