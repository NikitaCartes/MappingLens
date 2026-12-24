package xyz.nikitacartes.mappinglens.db

import xyz.nikitacartes.mappinglens.config.lruCache
import xyz.nikitacartes.mappinglens.db.IndexFile.Companion.inTransaction
import xyz.nikitacartes.mappinglens.db.IndexFile.Companion.number
import xyz.nikitacartes.mappinglens.db.IndexFile.Companion.rows
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.sql.PreparedStatement
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Files of the GitCraft store in one SQLite file, each content one time.
 *
 * Two versions of Minecraft share most of their classes and their sources, so the jars of 555 versions
 * take a twentieth of their size here. A row of `files` stands for one jar or one mapping file, and it
 * lists the numbers of the names and of the contents. A mapping file holds one content without a name.
 *
 * The obfuscated names change with every version, so no class of an obfuscated jar returns. Its code
 * does. A row with `strings` stores the code of a class apart from the text of the names, see [split].
 */
class PackFile private constructor(private val file: Path, writable: Boolean) : AutoCloseable {
    private class Row(val id: Int, val size: Long, val modified: Long)

    /** The numbers of the names in ascending order, the content of each one, and the blocks of [split] texts. */
    private class Listing(val names: IntArray, val contents: IntArray, val strings: IntArray)

    private class Reader(val conn: Connection) {
        val content: PreparedStatement = conn.prepareStatement("SELECT data FROM contents WHERE id = ?")
    }

    /** What the file held at one moment. A [StringTable] that grows is a copy, so a reader keeps its own. */
    private class State(val seen: Int, val names: StringTable, val rows: Map<String, Row>, val folders: Map<String, List<String>>)

    private val conn = IndexFile.open(file, writable)
    private val lock = ReentrantLock()
    private val idle = ConcurrentLinkedQueue<Reader>()
    private val listings = lruCache<Int, Listing>(LISTINGS)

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
        val row = state.rows[path] ?: return null
        val listing = listings[row.id] ?: read { reader ->
            reader.conn.rows("SELECT entries FROM files WHERE id = ${row.id}") { IntUnpacker(it.getBytes(1)) }.firstOrNull()
                ?.let { ints -> Listing(ints.nextArray(), ints.nextArray(), ints.nextArray()) }
        }?.also { listings[row.id] = it } ?: return null
        return PackedJar(state.names, listing)
    }

    private inner class PackedJar(private val table: StringTable, private val listing: Listing) : Jar {
        // A scan of the whole jar reads each block for 128 classes.
        private val blocks = arrayOfNulls<ByteArray>(listing.strings.size)

        override val names: List<String> get() = listing.names.map { table[it].orEmpty() }.sorted()

        override fun read(name: String): ByteArray? {
            val at = listing.names.binarySearch(table.find(name.ifEmpty { null }))
            if (at < 0) return null
            return read { reader ->
                val content = reader.content(listing.contents[at])
                if (listing.strings.isEmpty()) return@read content
                val number = at / BLOCK
                val block = ByteBuffer.wrap(blocks[number] ?: reader.content(listing.strings[number]).also { blocks[number] = it })
                repeat(at % BLOCK) { block.position(block.position() + 4 + block.getInt(block.position())) }
                join(ByteArray(block.getInt()).also(block::get), content)
            }
        }

        override fun close() = Unit
    }

    private fun Reader.content(id: Int): ByteArray {
        content.setInt(1, id)
        return inflate(content.executeQuery().use { it.next(); it.getBytes(1) })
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
     */
    fun add(
        path: String, size: Long, modified: Long, files: Map<String, ByteArray>,
        splitNames: Boolean = false, replaced: List<String> = emptyList(),
    ) {
        val names = state().names.copy()
        val first = names.size
        val entries = files.entries.map { (name, bytes) -> names.add(name.ifEmpty { null }) to bytes }.sortedBy { it.first }
        val parts = entries.parallelStream().map { (_, bytes) -> if (splitNames) split(bytes) else EMPTY to bytes }.toList()
        lock.withLock {
            conn.inTransaction {
                val contents = write(parts.map { it.second })
                val strings = if (!splitNames) IntArray(0) else write(
                    parts.chunked(BLOCK) { block ->
                        ByteBuffer.allocate(block.sumOf { it.first.size + 4 }).apply { block.forEach { putInt(it.first.size).put(it.first) } }.array()
                    }
                )
                if (names.size > first) {
                    val block = deflate((first until names.size).joinToString("\n") { names[it]!! }.encodeToByteArray())
                    conn.prepareStatement("INSERT INTO names(first, data) VALUES ($first, ?)").use { it.setBytes(1, block); it.executeUpdate() }
                }
                val listing = IntPacker().apply { addAll(IntArray(entries.size) { entries[it].first }); addAll(contents); addAll(strings) }.deflated()
                // ponytail: the contents of a dropped jar stay, about 2 MB for each new yarn build. A rebuild of the pack drops them.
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

    /** The number of each one of [contents]. A content that the file does not hold goes into it. */
    private fun write(contents: List<ByteArray>): IntArray {
        val hashes = contents.parallelStream().map { ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(it)).long }.toList()
        val ids = HashMap<Long, Int>()
        conn.prepareStatement("SELECT id FROM contents WHERE hash = ?").use { ps ->
            for (hash in hashes) if (hash !in ids) {
                ps.setLong(1, hash)
                ps.executeQuery().use { if (it.next()) ids[hash] = it.getInt(1) }
            }
        }
        val new = hashes.indices.filter { hashes[it] !in ids }.distinctBy { hashes[it] }
        val data = new.parallelStream().map { deflate(contents[it]) }.toList()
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
        generateSequence { idle.poll() }.forEach { it.conn.close() }
    }

    companion object {
        /** The classes that share one block of texts. A block costs 1 ms to read and holds about 150 KB. */
        private const val BLOCK = 128

        // ponytail: 70 KB each. A request over all versions reads 1,000 of them, which costs 0.2 ms each.
        private const val LISTINGS = 256
        private val EMPTY = ByteArray(0)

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

        /**
         * The text constants of the class file [bytes], and the class file without them. The second part
         * holds no name, so it stays the same when the obfuscation of the next version gives new names.
         * A file that is not a class has no text.
         */
        internal fun split(bytes: ByteArray): Pair<ByteArray, ByteArray> {
            if (!isClass(bytes)) return EMPTY to bytes
            val strings = ByteArrayOutputStream(bytes.size)
            val rest = ByteArrayOutputStream(bytes.size)
            rest.write(bytes, 0, HEADER)
            val end = walkConstants(ByteBuffer.wrap(bytes)) { at, size ->
                if (bytes[at] == TEXT) {
                    rest.write(TEXT.toInt())
                    strings.write(bytes, at + 1, size - 1)
                } else {
                    rest.write(bytes, at, size)
                }
            }
            rest.write(bytes, end, bytes.size - end)
            return strings.toByteArray() to rest.toByteArray()
        }

        /** The class file that [split] gave the two parts of. */
        internal fun join(strings: ByteArray, rest: ByteArray): ByteArray {
            if (!isClass(rest)) return rest
            val out = ByteArrayOutputStream(strings.size + rest.size)
            out.write(rest, 0, HEADER)
            var text = 0
            val end = walkConstants(ByteBuffer.wrap(rest), textIsApart = true) { at, size ->
                out.write(rest, at, size)
                if (rest[at] == TEXT) {
                    val length = 2 + (ByteBuffer.wrap(strings).getShort(text).toInt() and 0xFFFF)
                    out.write(strings, text, length)
                    text += length
                }
            }
            out.write(rest, end, rest.size - end)
            return out.toByteArray()
        }

        private const val HEADER = 10
        private const val TEXT: Byte = 1

        private fun isClass(bytes: ByteArray) = bytes.size > HEADER && ByteBuffer.wrap(bytes).getInt() == 0xCAFEBABE.toInt()

        /** Gives the position and the size of each constant to [visit], and returns the position after the last one. */
        private fun walkConstants(bytes: ByteBuffer, textIsApart: Boolean = false, visit: (Int, Int) -> Unit): Int {
            var at = HEADER
            var left = (bytes.getShort(HEADER - 2).toInt() and 0xFFFF) - 1
            while (left > 0) {
                val tag = bytes.get(at).toInt()
                val size = 1 + when (tag) {
                    1 -> if (textIsApart) 0 else 2 + (bytes.getShort(at + 1).toInt() and 0xFFFF)
                    3, 4, 9, 10, 11, 12, 17, 18 -> 4
                    5, 6 -> 8
                    7, 8, 16, 19, 20 -> 2
                    15 -> 3
                    else -> error("Unknown constant $tag in a class file")
                }
                visit(at, size)
                at += size
                // A long or a double takes two numbers of the constant pool.
                left -= if (tag == 5 || tag == 6) 2 else 1
            }
            return at
        }
    }
}
