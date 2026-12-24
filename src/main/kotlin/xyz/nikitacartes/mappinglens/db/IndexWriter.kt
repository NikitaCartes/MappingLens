package xyz.nikitacartes.mappinglens.db

import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.db.IndexFile.Companion.inTransaction
import xyz.nikitacartes.mappinglens.db.IndexFile.Companion.number
import xyz.nikitacartes.mappinglens.db.IndexFile.Companion.rows
import xyz.nikitacartes.mappinglens.ingestion.SourceFileInfo
import xyz.nikitacartes.mappinglens.ingestion.UnifiedClassEntry
import xyz.nikitacartes.mappinglens.ingestion.UnifiedMemberEntry
import xyz.nikitacartes.mappinglens.service.Descriptors
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import java.sql.Connection
import java.sql.Statement

/**
 * Writes the index. The `index` command is the only writer, and each call is one transaction, so a
 * server that reads the file sees a version with all of its parts or not at all.
 */
class IndexWriter(databasePath: String) : AutoCloseable {
    private val conn: Connection = IndexFile.path(databasePath).let { file ->
        Files.createDirectories(file.parent)
        IndexFile.open(file, writable = true)
    }

    // The numbers of the content that the file holds.
    private lateinit var strings: StringTable
    private lateinit var classes: Numbering
    private lateinit var official: Numbering
    private lateinit var texts: HashMap<Text, Int>

    private data class Text(val namespace: Int, val path: Int, val hash: Long)

    init {
        IndexFile.createTables(conn)
        reload()
    }

    private fun reload() {
        val index = IndexFile.load(conn, MappingIndex.EMPTY)
        strings = index.strings
        classes = Numbering()
        val old = index.classes
        for (id in 0 until old.size) {
            classes.add(intArrayOf(old.intermediary[id], old.yarn[id], old.mojmap[id], old.flags[id], old.methods[id], 0) + old.members[id]!!)
        }
        official = Numbering().also { all -> index.officialMembers.forEach { all.add(it!!) } }
        texts = HashMap()
        conn.rows("SELECT data FROM texts ORDER BY first") { IntUnpacker(it.getBytes(1)) }.forEach { ints ->
            while (ints.hasNext) {
                val path = ints.next()
                texts[Text(ints.next(), path, (ints.next().toLong() shl 32) or (ints.next().toLong() and 0xFFFFFFFFL))] = texts.size
            }
        }
        classes.written()
        official.written()
    }

    /** Distinct lists of integers, numbered in the order they arrive. */
    private class Numbering {
        private class Key(val values: IntArray) {
            private val hash = values.contentHashCode()
            override fun hashCode() = hash
            override fun equals(other: Any?) = other is Key && other.values.contentEquals(values)
        }

        private val ids = HashMap<Key, Int>()
        private val added = ArrayList<IntArray>()

        fun add(values: IntArray): Int = ids.getOrPut(Key(values)) { added += values; ids.size }

        /** The first number that is new since the last call, and the content from there on. */
        fun written(): Pair<Int, List<IntArray>> = (ids.size - added.size to added.toList()).also { added.clear() }
    }

    /** Every version of the index with the files that it was read from. */
    fun inputs(): Map<String, Set<String>> =
        conn.rows("SELECT version_id, inputs FROM versions") { it.getString(1) to it.getString(2)?.lines().orEmpty().toSet() }.toMap()

    /** Every version of the index. The names are not read, so this costs nothing. */
    fun versions(): List<VersionRow> = IndexFile.versions(conn)

    /** The stamp of the jar that each part of [kind] was read from, by the id of the version. */
    fun stamps(kind: String): Map<Int, String?> =
        conn.rows("SELECT version, jar FROM parts WHERE kind = '$kind'") { it.getInt(1) to it.getString(2) }.toMap()

    /**
     * Adds a version, or replaces everything but its declarations and its references. The [row]
     * carries no id and no counts. The [sources] of a namespace are null where the scan failed.
     */
    fun writeVersion(row: VersionRow, entries: List<UnifiedClassEntry>, sources: Map<String, List<SourceFileInfo>?>) = write {
        val firstString = strings.size
        val version = writeRow(
            row.copy(classCount = entries.size, methodCount = entries.sumOf { it.methods.size }, fieldCount = entries.sumOf { it.fields.size })
        )
        writePart(version, MappingIndex.NAMES, null, packNames(entries))
        conn.createStatement().use { it.execute("DELETE FROM parts WHERE version = $version AND kind LIKE 'sources-%'") }
        for ((namespace, files) in sources) if (files != null) writePart(version, "sources-$namespace", null, packSources(namespace, files))

        writeStrings(firstString)
        classes.written().let { (first, new) -> if (new.isNotEmpty()) writeBlock("classes", first, IndexFile.packClasses(new)) }
        official.written().let { (first, new) ->
            if (new.isNotEmpty()) writeBlock("official", first, IntPacker().apply { new.forEach(::addAll) }.deflated())
        }
    }

    private fun packNames(entries: List<UnifiedClassEntry>): ByteArray {
        // Class identity by official name, the same choice the member names make: intermediary first,
        // mojmap where a version carries none.
        val stableOf = HashMap<String, String>(entries.size * 2)
        val officialOf = HashMap<String, String>(entries.size * 2)
        for (cls in entries) {
            val obf = cls.obfName ?: continue
            val stable = cls.intermediaryName ?: cls.mojmapName ?: continue
            stableOf[obf] = stable
            officialOf.putIfAbsent(stable, obf)
        }
        // The same descriptors return all over a version, and rewriting one costs more than finding it.
        val stableDescs = HashMap<String, String>()
        val lost = IntPacker()
        val lostDescs = ArrayList<Int>()

        val out = IntPacker()
        val contents = IntArray(entries.size)
        val officialNames = IntArray(entries.size)
        val officialMembers = IntArray(entries.size)
        entries.forEachIndexed { position, cls ->
            val members = cls.methods + cls.fields
            val values = IntArray((members.size + 1) * ClassContents.WIDTH)
            values[0] = strings.add(cls.intermediaryName)
            values[1] = strings.add(cls.yarnName)
            values[2] = strings.add(cls.mojmapName)
            values[3] = (cls.access ?: ClassContents.NO_ACCESS) or (ClassContents.PRESENCES.indexOf(cls.presence) shl ClassContents.PRESENCE_SHIFT)
            values[4] = cls.methods.size
            officialNames[position] = strings.add(cls.obfName)
            members.forEachIndexed { at, member ->
                val stableDesc = member.obfDesc?.let { desc -> stableDescs.getOrPut(desc) { Descriptors.mapTypes(desc) { stableOf[it] } } }
                if (stableDesc != null && Descriptors.mapTypes(stableDesc) { officialOf[it] } != member.obfDesc) {
                    lostDescs += listOf(position, at, strings.add(member.obfDesc))
                }
                val first = (at + 1) * ClassContents.WIDTH
                values[first + ClassContents.INTERMEDIARY] = strings.add(member.intermediaryName)
                values[first + ClassContents.INTERMEDIARY_DESC] = strings.add(member.intermediaryDesc)
                values[first + ClassContents.STABLE_DESC] = strings.add(stableDesc)
                values[first + ClassContents.YARN] = strings.add(member.yarnName)
                values[first + ClassContents.MOJMAP] = strings.add(member.mojmapName)
                values[first + ClassContents.FLAGS] =
                    (member.access ?: ClassContents.NO_ACCESS) or (if (member.overrides) ClassContents.OVERRIDES else 0)
            }
            contents[position] = classes.add(values)
            officialMembers[position] = official.add(IntArray(members.size) { strings.add(members[it].obfName) })
        }
        for (column in listOf(contents, officialNames, officialMembers, lostDescs.toIntArray())) out.addAll(column)
        return out.deflated()
    }

    /** The texts of one version. A text that no version held before also goes to the full-text table. */
    private fun packSources(namespace: String, files: List<SourceFileInfo>): ByteArray {
        val ns = namespaceId(namespace)
        val first = texts.size
        val block = IntPacker()
        val ids = conn.prepareStatement("INSERT INTO ${namespace}_words(rowid, text) VALUES (?, ?)").use { words ->
            files.map { file ->
                val text = Text(ns, strings.add(file.relativePath), java.lang.Long.parseUnsignedLong(file.contentHash, 0, 16, 16))
                texts.getOrPut(text) {
                    texts.size.also { id ->
                        block.add(text.path)
                        block.add(ns)
                        block.add((text.hash ushr 32).toInt())
                        block.add(text.hash.toInt())
                        words.setInt(1, id)
                        words.setString(2, file.text)
                        words.executeUpdate()
                    }
                }
            }
        }
        if (texts.size > first) writeBlock("texts", first, block.deflated())
        return IntPacker().apply { addAll(ids.distinct().sorted().toIntArray()) }.deflated()
    }

    private fun writeRow(row: VersionRow): Int {
        val columns = listOf(
            "version_id" to row.versionId, "release_type" to row.releaseType, "release_time" to row.releaseTime,
            "protocol_version" to row.protocolVersion, "data_version" to row.dataVersion,
            "resource_pack_version" to row.resourcePackVersion, "data_pack_version" to row.dataPackVersion,
            "java_version" to row.javaVersion, "indexed_at" to row.indexedAt, "has_yarn" to row.hasYarn,
            "has_mojmap" to row.hasMojmap, "has_intermediary" to row.hasIntermediary, "sort_index" to row.sortIndex,
            "variant_of" to row.variantOf, "class_count" to row.classCount, "method_count" to row.methodCount,
            "field_count" to row.fieldCount, "inputs" to row.inputs,
        )
        val names = columns.joinToString { it.first }
        val update = columns.joinToString { "${it.first} = excluded.${it.first}" }
        conn.prepareStatement(
            "INSERT INTO versions($names) VALUES (${columns.joinToString { "?" }}) ON CONFLICT(version_id) DO UPDATE SET $update RETURNING id"
        ).use { ps ->
            columns.forEachIndexed { at, (_, value) -> ps.setObject(at + 1, value) }
            return ps.executeQuery().use { it.next(); it.getInt(1) }
        }
    }

    /** Sets the rank of every version to its place in [rankOf], and returns how many had another one. */
    fun writeRanks(rankOf: Map<String, Int>): Int = write {
        conn.prepareStatement("UPDATE versions SET sort_index = ? WHERE id = ?").use { ps ->
            versions().filter { it.sortIndex != rankOf[it.versionId] }.onEach { version ->
                ps.setObject(1, rankOf[version.versionId])
                ps.setInt(2, version.id)
                ps.executeUpdate()
            }.size
        }
    }

    /**
     * Replaces the part [table]-[namespace] of a version, where [content] holds the text of each class.
     * The table is `decls` or `refs`, and [jar] is the stamp of the jar that the text comes from.
     */
    fun writeOwners(version: Int, table: String, namespace: String, jar: String, content: Map<String, ByteArray>) = write {
        val ns = namespaceId(namespace)
        val firstString = strings.size
        class Row(val owner: Int, val hash: Long, val text: ByteArray)
        val rows = content.entries.parallelStream().map { (owner, text) -> owner to (text to hash(text)) }.toList()
            .map { (owner, text) -> Row(strings.add(owner), text.second, text.first) }
        val known = conn.prepareStatement("SELECT id FROM $table WHERE ns = $ns AND owner = ? AND hash = ?").use { ps ->
            rows.map { row ->
                ps.setInt(1, row.owner)
                ps.setLong(2, row.hash)
                ps.executeQuery().use { if (it.next()) it.getInt(1) else null }
            }
        }
        val new = rows.filterIndexed { at, _ -> known[at] == null }.let { rest -> rest.zip(rest.parallelStream().map { deflate(it.text) }.toList()) }
        val added = conn.prepareStatement("INSERT INTO $table(ns, owner, hash, data) VALUES ($ns, ?, ?, ?)").use { ps ->
            val first = conn.number("SELECT IFNULL(MAX(id), 0) FROM $table") + 1
            new.forEach { (row, data) ->
                ps.setInt(1, row.owner)
                ps.setLong(2, row.hash)
                ps.setBytes(3, data)
                ps.addBatch()
            }
            ps.executeBatch()
            first until first + new.size
        }
        val ids = (known.filterNotNull() + added).sorted().toIntArray()
        writePart(version, "$table-$namespace", jar, IntPacker().apply { addAll(ids) }.deflated())
        writeStrings(firstString)
    }

    private fun hash(text: ByteArray): Long = ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(text)).long

    private fun writePart(version: Int, kind: String, jar: String?, data: ByteArray) {
        conn.createStatement().use { it.execute("DELETE FROM parts WHERE version = $version AND kind = '$kind'") }
        conn.prepareStatement("INSERT INTO parts(version, kind, jar, data) VALUES ($version, '$kind', ?, ?)").use { ps ->
            ps.setString(1, jar)
            ps.setBytes(2, data)
            ps.executeUpdate()
        }
    }

    /** The names from [first] on. No name of a class file holds a line break. */
    private fun writeStrings(first: Int) {
        if (strings.size == first) return
        writeBlock("strings", first, deflate((first until strings.size).joinToString("\n") { strings[it]!! }.encodeToByteArray()))
    }

    private fun writeBlock(table: String, first: Int, data: ByteArray) =
        conn.prepareStatement("INSERT INTO $table(first, data) VALUES ($first, ?)").use { ps ->
            ps.setBytes(1, data)
            ps.executeUpdate()
        }

    /** A failure leaves numbers behind that the file does not know, so they are read again. */
    private fun <T> write(block: () -> T): T = try {
        conn.inTransaction(block)
    } catch (e: Throwable) {
        reload()
        throw e
    }

    override fun close() = conn.close()

    companion object {
        /** The number that a row carries for [namespace]. */
        internal fun namespaceId(namespace: String): Int = AppConfig.ALL_MAPPINGS.indexOf(namespace)
    }
}
