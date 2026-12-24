package xyz.nikitacartes.mappinglens.db

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import xyz.nikitacartes.mappinglens.Fixtures
import xyz.nikitacartes.mappinglens.db.NameWords.Column
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NameWordsTest {

    /** The search over the names in memory has to answer like the full-text table that it replaced. */
    @Test
    fun `the matches and the ranks are those of FTS5`(@TempDir tmp: Path) {
        val random = Random(1)
        val parts = listOf("block", "Block", "state", "getState", "a", "b", "Entity", "tick", "Ünit")
        fun word() = parts[random.nextInt(parts.size)]
        fun some(name: () -> String) = if (random.nextInt(4) == 0) null else name()
        val classes = List(60) { at ->
            Fixtures.cls(
                some { "net/${word()}/${word()}$at" + if (at % 5 == 0) "\$${word()}" else "" }, "net/minecraft/class_$at",
                some { "net/${word()}/${word()}" }, some { "${word()}$at" },
                methods = List(random.nextInt(4)) { Fixtures.member(some(::word), "()V", "method_$at", "()V", some(::word), word()) },
                fields = List(random.nextInt(4)) { Fixtures.member(some(::word), "I", "field_$at", "I", some(::word), word()) },
            )
        }
        val db = Fixtures.newDb(tmp)
        Fixtures.write(db, Fixtures.version("1.0") to classes)
        val names = db.index().names("1.0")!!

        DriverManager.getConnection("jdbc:sqlite::memory:").use { conn ->
            conn.createStatement().use { it.execute("CREATE VIRTUAL TABLE names USING fts5(yarn, mojmap, intermediary, obfuscated, simple)") }
            val rows = classes.flatMapIndexed { position, cls ->
                val full = cls.yarnName ?: cls.mojmapName ?: cls.intermediaryName!!
                val own = listOf(cls.yarnName, cls.mojmapName, cls.intermediaryName, cls.obfName, full.substringAfterLast('/').substringAfterLast('$'))
                listOf(Triple(position, null as Int?, 0) to own) + (cls.methods + cls.fields).mapIndexed { at, member ->
                    fun owned(owner: String?, name: String?) = name?.let { "${owner.orEmpty()}#$it" }
                    Triple(position, at, if (at < cls.methods.size) 1 else 2) to listOf(
                        owned(cls.yarnName, member.yarnName), owned(cls.mojmapName, member.mojmapName),
                        owned(cls.intermediaryName, member.intermediaryName), member.obfName,
                        member.yarnName ?: member.mojmapName ?: member.intermediaryName,
                    )
                }
            }
            conn.prepareStatement("INSERT INTO names(rowid, yarn, mojmap, intermediary, obfuscated, simple) VALUES (?, ?, ?, ?, ?, ?)").use { ps ->
                rows.forEachIndexed { id, (_, values) ->
                    ps.setInt(1, id)
                    values.forEachIndexed { at, value -> ps.setString(at + 2, value) }
                    ps.executeUpdate()
                }
            }

            var matches = 0
            for (phrases in listOf(listOf("block"), listOf("st"), listOf("net/block"), listOf("block", "tick"), listOf("entity#a"), listOf("unit"), listOf("none"))) {
                for (prefix in listOf(true, false)) for (columns in listOf(Column.entries.toSet(), setOf(Column.YARN, Column.SIMPLE))) {
                    val query = phrases.joinToString(" AND ") { "\"$it\"" } + if (prefix) "*" else ""
                    val filter = columns.joinToString(" ") { it.name.lowercase() }
                    val expected = conn.createStatement().use { st ->
                        st.executeQuery("SELECT rowid, rank FROM names WHERE names MATCH '{$filter} : ($query)'").use { rs ->
                            buildMap { while (rs.next()) put(rows[rs.getInt(1)].first, rs.getDouble(2)) }
                        }
                    }
                    val found = db.index().words.search(names, phrases, prefix, columns, kind = null)
                        .associate { Triple(it.position, it.member, it.kind) to it.rank }
                    assertEquals(expected.keys, found.keys, query)
                    for ((row, rank) in expected) assertEquals(rank, found.getValue(row), 1e-9, "$query $row")
                    matches += found.size
                }
            }
            assertTrue(matches > 100, "the queries have to match something: $matches")
        }
    }
}
