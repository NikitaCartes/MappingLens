package xyz.nikitacartes.mappinglens.service

import org.junit.jupiter.api.io.TempDir
import xyz.nikitacartes.mappinglens.Fixtures
import java.nio.file.Path
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** Pure-logic checks for the Myers-primary patch engine (the index is empty). */
class DiffAlgorithmTest {
    @TempDir
    private lateinit var tmp: Path
    private val service by lazy { DiffService(Fixtures.newDb(tmp)) }

    @Test
    fun `detects a single line change`() {
        val diff = service.diffLinesForTest(listOf("a", "b", "c"), listOf("a", "x", "c"), ignoreWhitespace = false)
        assertEquals(listOf(" a", "-b", "+x", " c"), diff)
    }

    @Test
    fun `ignoreWhitespace collapses reindentation but keeps real changes`() {
        val old = listOf("\tint x = 1;", "\treturn x;")
        val new = listOf("    int x = 1;", "    return y;")
        assertEquals(0, service.diffLinesForTest(old, new, ignoreWhitespace = false).count { it.startsWith(" ") })
        val ws = service.diffLinesForTest(old, new, ignoreWhitespace = true)
        assertEquals(1, ws.count { it.startsWith(" ") }) // reindented `int x = 1;` is unchanged
        assertEquals(1, ws.count { it.startsWith("-") }) // `return x;` -> `return y;` is real
        assertEquals(1, ws.count { it.startsWith("+") })
    }

    @Test
    fun `one insertion in a large file stays one hunk, not a whole-file dump`() {
        // Guards the regression that dumped a 4k-line class as one -/+ block once the LCS matrix
        // exceeded its limit. Myers must report exactly the single insertion.
        val big = (1..3000).map { "line $it" }
        val inserted = big.toMutableList().apply { add(1500, "INSERTED") }
        val diff = service.diffLinesForTest(big, inserted, ignoreWhitespace = false)
        assertEquals(0, diff.count { it.startsWith("-") })
        assertEquals(listOf("+INSERTED"), diff.filter { it.startsWith("+") })
    }

    @Test
    fun `two files with little in common keep the most lines possible`() {
        // Too many changes for Myers, so this is the LCS table, with lines beyond one word of 64 bits.
        val random = Random(1)
        fun file(size: Int) = List(size) { "line ${random.nextInt(900)}" }
        val old = listOf("same") + file(2500) + "end"
        val new = listOf("same") + file(2300) + "end"
        val diff = service.diffLinesForTest(old, new, ignoreWhitespace = false)
        assertEquals(old, diff.filter { it[0] != '+' }.map { it.drop(1) })
        assertEquals(new, diff.filter { it[0] != '-' }.map { it.drop(1) })

        var row = IntArray(new.size + 1)
        for (line in old) {
            val next = IntArray(new.size + 1)
            for (j in new.indices) next[j + 1] = if (line == new[j]) row[j] + 1 else maxOf(row[j + 1], next[j])
            row = next
        }
        assertEquals(row.last(), diff.count { it.startsWith(" ") })
    }
}
