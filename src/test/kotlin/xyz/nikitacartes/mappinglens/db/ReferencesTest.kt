package xyz.nikitacartes.mappinglens.db

import xyz.nikitacartes.mappinglens.service.ReferenceService.Referrer
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class ReferencesTest {

    @Test
    fun `the callers come back with their counts, nulls and synthetic names`() {
        val members = mapOf(
            "" to mapOf(Referrer("A", null, null, "class") to 1),
            "foo:()V" to mapOf(
                Referrer("A", "m", "()V", "method") to 2,
                Referrer("A", "tick", "()V", "method", synthetic = "lambda\$tick\$3") to 1,
            ),
        )
        assertEquals(members, References.decode(References.encode(members)))
    }
}
