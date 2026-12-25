package xyz.nikitacartes.mappinglens.db

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import xyz.nikitacartes.mappinglens.Fixtures
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class IndexFileTest {

    @Test
    fun `the server requires the index to already exist`(@TempDir tmp: Path) {
        assertFailsWith<IllegalArgumentException> { IndexFile.open(tmp.resolve("missing.db").toString()) }
    }

    @Test
    fun `the server reads but cannot mutate the index`(@TempDir tmp: Path) {
        val db = Fixtures.newDb(tmp)
        assertEquals(0, db.index().versions.size)
        assertFails { db.read { conn -> conn.createStatement().use { it.execute("DELETE FROM versions") } } }
    }

    @Test
    fun `a running server sees what the indexer replaces and adds`(@TempDir tmp: Path) {
        val db = Fixtures.newDb(tmp)
        val version = Fixtures.version("1.21")
        Fixtures.write(db, version to listOf(Fixtures.cls("pkg/Gone"), Fixtures.cls("pkg/Kept")))
        val before = db.index()
        assertNotNull(before.names("1.21")!!.classNamed("mojmap", "pkg/Gone"))

        Fixtures.write(db, version to listOf(Fixtures.cls("pkg/Kept"), Fixtures.cls("pkg/New")), Fixtures.version("1.21.1") to emptyList())
        val names = db.index().names("1.21")!!
        assertEquals(listOf("pkg/Kept", "pkg/New"), names.classes.map { it.mojmap })
        assertNull(names.classNamed("mojmap", "pkg/Gone"))
        assertEquals(2, db.index().versions.size)
        assertNotNull(before.names("1.21")!!.classNamed("mojmap", "pkg/Gone"), "a request goes on with the index it started with")
    }

    @Test
    fun `the texts of a class are stored as differences, also in an index of an older program`(@TempDir tmp: Path) {
        val path = tmp.resolve("texts.db").toString()
        val texts = (1..40).map { version -> (1..300).joinToString("\n") { "line $it of ${if (it == version) "this" else "every"} version" }.encodeToByteArray() }
        fun stored(): Map<Int, ByteArray> = Fixtures.openDb(path).use { db ->
            db.read { conn -> conn.createStatement().executeQuery("SELECT id, data FROM refs").use { buildMap { while (it.next()) put(it.getInt(1), it.getBytes(2)) } } }
        }
        fun check(message: String) {
            val rows = stored()
            fun text(id: Int): ByteArray = rows.getValue(id).let { if (baseOf(it) == 0) inflate(it) else Delta.apply(inflate(it), text(baseOf(it))) }
            assertEquals(texts.map { it.decodeToString() }, rows.keys.sorted().map { text(it).decodeToString() }, message)
            assertEquals(3, rows.values.count { baseOf(it) == 0 }, "$message: a way to a full text has at most 16 steps")
        }
        IndexWriter(path).use { writer ->
            texts.forEachIndexed { at, text ->
                writer.writeVersion(Fixtures.version("1.$at"), listOf(Fixtures.cls("pkg/Foo")), emptyMap())
                writer.writeOwners(at + 1, "refs", "mojmap", "jar", mapOf("pkg/Foo" to text))
            }
        }
        check("a new index")

        IndexFile.open(IndexFile.path(path), writable = true).use { conn ->
            conn.prepareStatement("UPDATE refs SET data = ? WHERE id = ?").use { ps ->
                texts.forEachIndexed { at, text -> ps.setBytes(1, deflate(text)); ps.setInt(2, at + 1); ps.executeUpdate() }
            }
            conn.createStatement().use { it.execute("PRAGMA user_version=0") }
        }
        assertEquals(40, stored().values.count { baseOf(it) == 0 })
        IndexWriter(path).use { it.shrinkOldTexts() }
        check("an old index")
        // As after a run that stopped before its end.
        IndexFile.open(IndexFile.path(path), writable = true).use { conn -> conn.createStatement().use { it.execute("PRAGMA user_version=0") } }
        IndexWriter(path).use { it.shrinkOldTexts() }
        check("a second run")
    }

    @Test
    fun `a write that fails leaves nothing behind`(@TempDir tmp: Path) {
        val path = tmp.resolve("fails.db").toString()
        IndexWriter(path).use { writer ->
            val classes = listOf(Fixtures.cls("pkg/Foo"))
            val broken = Fixtures.source("pkg/Foo.java").copy(contentHash = "not a hash")
            assertFails { writer.writeVersion(Fixtures.version("1.0"), classes, mapOf("mojmap" to listOf(broken))) }
            writer.writeVersion(Fixtures.version("1.1"), classes, emptyMap())
        }
        val index = Fixtures.openDb(path).index()
        assertEquals(listOf("1.1"), index.versions.map { it.versionId })
        assertEquals("pkg/Foo", index.names("1.1")!!.classes.single().mojmap)
    }
}
