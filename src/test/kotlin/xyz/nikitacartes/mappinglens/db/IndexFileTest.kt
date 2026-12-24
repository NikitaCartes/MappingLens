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
