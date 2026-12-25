package xyz.nikitacartes.mappinglens.db

import org.slf4j.LoggerFactory
import xyz.nikitacartes.mappinglens.config.AppConfig
import java.nio.LongBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.locks.ReentrantLock

/**
 * The index on disk: one SQLite file with everything but the resource explorer.
 *
 * Content is stored one time and a version is a list of numbers, so the file of all 555 versions takes
 * a twentieth of what one row for each version and class took. There are two kinds of content:
 *
 *  - The names, in `strings`, `classes` and `official`. The server keeps all of them in memory as a
 *    [MappingIndex]. A row of these tables holds everything that one run added.
 *  - The declarations, the references and the words of the sources, in `decls`, `refs` and the FTS5
 *    tables. They are read from the file one class at a time.
 *
 * A row of `parts` holds the numbers of one kind for one version. Content is only ever added, so a
 * reader that holds an older index still finds everything it knows about.
 */
class IndexFile private constructor(internal val file: Path) : AutoCloseable {
    private val idle = ConcurrentLinkedQueue<Connection>()

    // Tells whether another connection wrote to the file. It sees the changes since its own last
    // answer, so it has a connection for itself.
    private val watch = open(file, writable = false)
    private val refresh = ReentrantLock()
    private var seen = -1

    @Volatile
    private var current = MappingIndex.EMPTY

    init {
        index()
    }

    /**
     * The names as the file holds them now. A request that comes while another one reads the changes
     * gets the index from before them.
     */
    fun index(): MappingIndex {
        if (!refresh.tryLock()) return current
        try {
            val now = watch.number("PRAGMA data_version")
            if (now != seen) {
                current = watch.inTransaction { load(watch, current) }
                seen = now
            }
        } finally {
            refresh.unlock()
        }
        return current
    }

    /**
     * A connection for one request. Opening one costs more than most of the queries, so [release]
     * keeps it for the next request.
     */
    fun borrow(): Connection = idle.poll() ?: open(file, writable = false)

    fun release(conn: Connection) {
        idle += conn
    }

    fun <T> read(block: (Connection) -> T): T {
        val conn = borrow()
        return try {
            block(conn)
        } finally {
            release(conn)
        }
    }

    override fun close() {
        watch.close()
        generateSequence { idle.poll() }.forEach { it.close() }
    }

    companion object {
        private val log = LoggerFactory.getLogger(IndexFile::class.java)

        /** `mappinglens.db` gives `mappinglens-index.db`. */
        fun path(databasePath: String): Path {
            val main = Paths.get(databasePath).toAbsolutePath()
            return main.resolveSibling(main.fileName.toString().removeSuffix(".db") + "-index.db")
        }

        /** Opens the index for the server, which never writes to it. */
        fun open(databasePath: String): IndexFile {
            val file = path(databasePath)
            require(Files.exists(file)) { "Index not found at $file. Build it first with: mappinglens index" }
            return IndexFile(file)
        }

        internal fun open(file: Path, writable: Boolean): Connection =
            DriverManager.getConnection("jdbc:sqlite:${file.toString().replace('\\', '/')}").apply {
                createStatement().use { st ->
                    if (writable) {
                        st.execute("PRAGMA journal_mode=WAL;")
                        st.execute("PRAGMA synchronous=NORMAL;")
                        st.execute("PRAGMA cache_size=-262144;")   // 256 MiB
                    } else {
                        st.execute("PRAGMA query_only=ON;")
                        st.execute("PRAGMA mmap_size=8589934592;") // 8 GiB
                        st.execute("PRAGMA cache_size=-4096;")     // 4 MiB
                    }
                    st.execute("PRAGMA temp_store=MEMORY;")
                    st.execute("PRAGMA busy_timeout=3000;")
                }
            }

        /** What differs between [old] and the file, added to [old]. */
        internal fun load(conn: Connection, old: MappingIndex): MappingIndex {
            val started = System.nanoTime()
            val stored = conn.rows("SELECT version, kind, id, jar FROM parts") {
                MappingIndex.PartKey(it.getInt(1), it.getString(2)) to MappingIndex.Part(it.getInt(3), it.getString(4))
            }.toMap()
            val added = stored.filter { (key, part) -> old.parts[key]?.id != part.id }
            // A replaced part takes its bits with it before the new one sets its own.
            val removed = old.parts.filter { (key, part) -> stored[key]?.id != part.id }.keys

            val strings = conn.blocks("strings", old.strings.size)
                .parallelStream().map { inflate(it).decodeToString().split('\n') }.toList()
                .fold(old.strings) { table, names -> (if (table === old.strings) table.copy() else table).also { names.forEach(it::add) } }
            val classes = addClasses(old.classes, conn.blocks("classes", old.classes.size))
            val official = arrayListOf(*old.officialMembers)
            conn.blocks("official", old.officialMembers.size).parallelStream().map { IntUnpacker(inflate(it)) }
                .map { ints -> buildList { while (ints.hasNext) add(ints.nextArray()) } }.toList().forEach { official += it }
            val texts = conn.blocks("texts", old.textPaths.size).map { IntUnpacker(inflate(it)) }
                .map { ints -> buildList { while (ints.hasNext) { add(ints.next()); repeat(3) { ints.next() } } }.toIntArray() }
                .fold(old.textPaths) { all, more -> all + more }

            val lists = HashMap(old.lists)
            removed.filter { it.kind == MappingIndex.NAMES }.forEach { lists -= it.version }
            val data = conn.prepareStatement("SELECT data FROM parts WHERE id = ?").use { ps ->
                added.map { (key, part) -> key to ps.one(part.id) { it.getBytes(1) }!! }
            }
            val numbers = data.parallelStream().map { (key, bytes) ->
                val ints = IntUnpacker(inflate(bytes))
                val first = ints.nextArray()
                if (key.kind != MappingIndex.NAMES) return@map Triple(key, first, null)
                Triple(key, first, ClassList(first, ints.nextArray(), ints.nextArray(), ints.nextArray()))
            }.toList()
            numbers.forEach { (key, _, list) -> if (list != null) lists[key.version] = list }

            val kinds = (removed + added.keys).mapTo(HashSet()) { it.kind }
            val byKind = numbers.groupBy { it.first.kind }
            val sets = old.sets + kinds.parallelStream().map { kind ->
                kind to addToSets(
                    old.sets[kind],
                    removed.filter { it.kind == kind }.map { it.version },
                    byKind[kind].orEmpty().map { (key, ids) -> key.version to ids },
                )
            }.toList()

            val index = MappingIndex(
                strings, versions(conn), classes, official.toTypedArray(), lists, texts, stored, sets,
            )
            log.info(
                "Read {} new parts in {} ms: {} versions, {} names, {} classes",
                added.size, (System.nanoTime() - started) / 1_000_000, index.versions.size, strings.size, classes.size,
            )
            return index
        }

        private fun addClasses(old: ClassContents, blocks: List<ByteArray>): ClassContents {
            if (blocks.isEmpty()) return old
            val unpacked = blocks.parallelStream().map(::unpackClasses).toList()
            val all = old.grown(old.size + unpacked.sumOf { it.size })
            var at = old.size
            for (block in unpacked) {
                block.intermediary.copyInto(all.intermediary, at)
                block.yarn.copyInto(all.yarn, at)
                block.mojmap.copyInto(all.mojmap, at)
                block.flags.copyInto(all.flags, at)
                block.methods.copyInto(all.methods, at)
                block.members.copyInto(all.members, at)
                at += block.size
            }
            return all
        }

        private fun addToSets(old: VersionSets?, removed: List<Int>, added: List<Pair<Int, IntArray>>): VersionSets {
            val size = maxOf(old?.size ?: 0, added.maxOfOrNull { (_, ids) -> (ids.maxOrNull() ?: -1) + 1 } ?: 0)
            val sets = old?.copyOf(size) ?: arrayOfNulls(size)
            // The old index goes on to use the sets that it has.
            val own = BooleanArray(size)
            fun own(id: Int, version: Int): LongArray {
                val set = sets[id]
                val length = maxOf(set?.size ?: 0, (version shr 6) + 1)
                if (set != null && own[id] && set.size == length) return set
                own[id] = true
                return (set?.copyOf(length) ?: LongArray(length)).also { sets[id] = it }
            }
            for (version in removed) {
                for (id in sets.indices) if (sets[id].holds(version)) own(id, version).let { it[version shr 6] = it[version shr 6] and (1L shl version).inv() }
            }
            for ((version, ids) in added) {
                for (id in ids) own(id, version).let { it[version shr 6] = it[version shr 6] or (1L shl version) }
            }
            // Most contents stand in the same run of versions as many others, and those share one set.
            val same = HashMap<LongBuffer, LongArray>()
            for (id in sets.indices) sets[id] = sets[id]?.let { set -> same.getOrPut(LongBuffer.wrap(set)) { set } }
            return sets
        }

        internal fun versions(conn: Connection): List<VersionRow> = conn.rows("SELECT * FROM versions") { row ->
            fun int(name: String) = row.getInt(name).takeIf { !row.wasNull() }
            VersionRow(
                id = row.getInt("id"),
                versionId = row.getString("version_id"),
                releaseType = row.getString("release_type"),
                releaseTime = row.getString("release_time"),
                protocolVersion = int("protocol_version"),
                dataVersion = int("data_version"),
                resourcePackVersion = row.getString("resource_pack_version"),
                dataPackVersion = row.getString("data_pack_version"),
                javaVersion = int("java_version"),
                indexedAt = row.getString("indexed_at"),
                hasYarn = row.getBoolean("has_yarn"),
                hasMojmap = row.getBoolean("has_mojmap"),
                hasIntermediary = row.getBoolean("has_intermediary"),
                sortIndex = int("sort_index"),
                variantOf = row.getString("variant_of"),
                classCount = row.getInt("class_count"),
                methodCount = row.getInt("method_count"),
                fieldCount = row.getInt("field_count"),
                inputs = row.getString("inputs"),
            )
        }.sortedWith(compareBy({ it.sortIndex ?: Int.MAX_VALUE }, { it.versionId }))

        internal fun createTables(conn: Connection) = conn.createStatement().use { st ->
            st.execute(
                "CREATE TABLE IF NOT EXISTS versions(id INTEGER PRIMARY KEY AUTOINCREMENT, version_id TEXT NOT NULL UNIQUE, " +
                    "release_type TEXT NOT NULL, release_time TEXT, protocol_version INTEGER, data_version INTEGER, " +
                    "resource_pack_version TEXT, data_pack_version TEXT, java_version INTEGER, indexed_at TEXT NOT NULL, " +
                    "has_yarn INTEGER, has_mojmap INTEGER, has_intermediary INTEGER, sort_index INTEGER, variant_of TEXT, " +
                    "class_count INTEGER, method_count INTEGER, field_count INTEGER, inputs TEXT)"
            )
            st.execute(
                "CREATE TABLE IF NOT EXISTS parts(id INTEGER PRIMARY KEY AUTOINCREMENT, version INTEGER NOT NULL, " +
                    "kind TEXT NOT NULL, jar TEXT, data BLOB NOT NULL)"
            )
            // Holds every column but the data, so a start does not read the data to list the parts.
            st.execute("CREATE INDEX IF NOT EXISTS parts_kind ON parts(version, kind, jar)")
            for (table in listOf("strings", "classes", "official", "texts")) {
                st.execute("CREATE TABLE IF NOT EXISTS $table(first INTEGER PRIMARY KEY, data BLOB NOT NULL)")
            }
            for (table in listOf("decls", "refs")) {
                st.execute(
                    "CREATE TABLE IF NOT EXISTS $table(id INTEGER PRIMARY KEY, ns INTEGER NOT NULL, owner INTEGER NOT NULL, " +
                        "hash INTEGER NOT NULL, data BLOB NOT NULL, UNIQUE(ns, owner, hash))"
                )
            }
            for (ns in AppConfig.ALL_MAPPINGS) st.execute("CREATE VIRTUAL TABLE IF NOT EXISTS ${ns}_words USING fts5(text, content='')")
        }

        /**
         * The classes of one block. The first [ClassContents.WIDTH] numbers of a class are its names, its
         * flags and the count of its methods. The same count of numbers follows for each member.
         */
        internal fun packClasses(classes: List<IntArray>): ByteArray {
            val out = IntPacker()
            val last = IntArray(2 * ClassContents.WIDTH)
            for (cls in classes) {
                out.add(cls.size)
                cls.forEachIndexed { at, value ->
                    // Names are numbered in the order they arrive, so the next one of a column is near the last.
                    val step = value - last[columnOf(at)]
                    out.add(if (value == 0) 0 else if (step >= 0) step + 1 else step)
                    if (value != 0) last[columnOf(at)] = value
                }
            }
            return out.deflated()
        }

        private fun unpackClasses(block: ByteArray): ClassContents {
            val ints = IntUnpacker(inflate(block))
            val last = IntArray(2 * ClassContents.WIDTH)
            val rows = buildList {
                while (ints.hasNext) add(
                    IntArray(ints.next()) { at ->
                        val step = ints.next()
                        if (step == 0) 0 else {
                            last[columnOf(at)] += if (step > 0) step - 1 else step
                            last[columnOf(at)]
                        }
                    }
                )
            }
            fun column(at: Int) = IntArray(rows.size) { rows[it][at] }
            return ClassContents(
                rows.size, column(0), column(1), column(2), column(3), column(4),
                Array(rows.size) { rows[it].copyOfRange(ClassContents.WIDTH, rows[it].size) },
            )
        }

        private fun columnOf(at: Int) = if (at < ClassContents.WIDTH) at else ClassContents.WIDTH + at % ClassContents.WIDTH

        private fun Connection.blocks(table: String, from: Int): List<ByteArray> =
            rows("SELECT data FROM $table WHERE first >= $from ORDER BY first") { it.getBytes(1) }

        internal fun <T> Connection.rows(sql: String, row: (ResultSet) -> T): List<T> =
            createStatement().use { st -> st.executeQuery(sql).use { rs -> buildList { while (rs.next()) add(row(rs)) } } }

        internal fun Connection.number(sql: String): Int = rows(sql) { it.getInt(1) }.single()

        /** The first row of the statement for [key], or null when there is none. */
        internal fun <T> PreparedStatement.one(key: Int, row: (ResultSet) -> T): T? {
            setInt(1, key)
            return executeQuery().use { if (it.next()) row(it) else null }
        }

        internal fun <T> Connection.inTransaction(block: () -> T): T {
            autoCommit = false
            try {
                return block().also { commit() }
            } catch (e: Throwable) {
                rollback()
                throw e
            } finally {
                autoCommit = true
            }
        }
    }
}
