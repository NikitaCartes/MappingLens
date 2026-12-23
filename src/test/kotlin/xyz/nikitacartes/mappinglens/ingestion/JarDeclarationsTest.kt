package xyz.nikitacartes.mappinglens.ingestion

import org.junit.jupiter.api.Test
import org.objectweb.asm.Opcodes.ACC_PRIVATE
import org.objectweb.asm.Opcodes.ACC_PUBLIC
import org.objectweb.asm.Opcodes.ACC_STATIC
import xyz.nikitacartes.mappinglens.ingestion.JarDeclarations.Official
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the class files add to the mapping files, over headers written by hand. */
class JarDeclarationsTest {

    private fun member(official: String, desc: String, intermediary: String? = null, yarn: String? = null, mojmap: String? = null) =
        UnifiedMemberEntry(official, desc, intermediary, null, yarn, mojmap)

    private fun cls(
        official: String, intermediary: String?, yarn: String?, mojmap: String?, vararg methods: UnifiedMemberEntry,
    ) = UnifiedClassEntry(official, intermediary, yarn, mojmap, methods.toList(), emptyList(), CorrespondenceResolver.PRESENCE_BOTH)

    private fun header(vararg supertypes: String, members: Map<String, Int>) =
        ClassHeader(ACC_PUBLIC, listOf("java/lang/Object") + supertypes, members)

    private fun List<UnifiedClassEntry>.method(owner: String, key: String) = single { it.obfName == owner }
        .methods.singleOrNull { "${it.obfName}:${it.obfDesc}" == key }

    /** `c` extends `b`, which extends `a`. The mappings name `a.a` and `a.b` alone. */
    private val classes = listOf(
        cls("a", "class_1", "Base", "Base", member("a", "(La;)V", "method_1", "act", "act"), member("b", "()V", "method_2", "hide", "hide")),
        cls("b", "class_2", "Middle", "Middle"),
        cls("c", "class_3", "Leaf", "Leaf", member("a", "(La;)V", mojmap = "act"), member("b", "()V", mojmap = "own")),
    )
    private val headers = mapOf(
        "a" to header(members = mapOf("a:(La;)V" to ACC_PUBLIC, "b:()V" to ACC_PRIVATE)),
        "b" to header("a", members = emptyMap()),
        "c" to header("b", members = mapOf("a:(La;)V" to ACC_PUBLIC, "b:()V" to ACC_PUBLIC, "x:()V" to ACC_STATIC)),
    )

    @Test
    fun `an override takes its names from the declaration above it`() {
        val joined = JarDeclarations.join(classes, headers, Official.LISTED, hasIntermediary = true, hasYarn = true)
        val act = joined.method("c", "a:(La;)V")!!
        assertEquals(listOf("method_1", "act", "act"), listOf(act.intermediaryName, act.yarnName, act.mojmapName))
        assertEquals("(Lclass_1;)V", act.intermediaryDesc)
        assertEquals(ACC_PUBLIC, act.access)
        assertTrue(act.overrides && !joined.method("a", "a:(La;)V")!!.overrides)
        val own = joined.method("c", "b:()V")!!
        assertNull(own.intermediaryName, "a private method is not overridden")
        assertNull(joined.method("c", "x:()V"), "the mojmap file lists every declaration that has a name")
    }

    @Test
    fun `a version without a mojmap file gets its overrides from the jar`() {
        val listed = classes.map { c -> c.copy(mojmapName = null, methods = c.methods.filter { it.intermediaryName != null }) }
        val joined = JarDeclarations.join(listed, headers, Official.UNLISTED, hasIntermediary = true, hasYarn = true)
        assertEquals("method_1", joined.method("c", "a:(La;)V")!!.intermediaryName)
        assertNull(joined.method("c", "x:()V"), "no namespace names this one")
    }

    @Test
    fun `a name that the obfuscation kept is the name in every namespace`() {
        val kept = listOf(cls("net/Kept", null, null, "net/Kept", member("run", "()V", mojmap = "run"), member("a", "()V", mojmap = "go")))
        val jar = mapOf("net/Kept" to header(members = mapOf("run:()V" to ACC_PUBLIC, "a:()V" to ACC_PUBLIC)))
        val joined = JarDeclarations.join(kept, jar, Official.LISTED, hasIntermediary = true, hasYarn = false).single()
        assertEquals(listOf("net/Kept", null), listOf(joined.intermediaryName, joined.yarnName), "a version without yarn gets no yarn name")
        assertEquals(listOf("run", null), joined.methods.map { it.intermediaryName })
    }

    @Test
    fun `an unobfuscated version gets every class and member of its jar`() {
        val mapped = listOf(cls("A", "class_1", null, "A", member("tick", "()V", "method_1", mojmap = "tick")))
        val jar = mapOf(
            "A" to header(members = mapOf("tick:()V" to ACC_PUBLIC, "tick:(I)V" to ACC_PUBLIC, "count:I" to ACC_PRIVATE)),
            "B" to header("A", members = mapOf("tick:()V" to ACC_PUBLIC)),
        )
        val joined = JarDeclarations.join(mapped, jar, Official.MOJMAP, hasIntermediary = true, hasYarn = false)
        assertEquals(listOf("A", "B"), joined.map { it.mojmapName })
        assertEquals("tick", joined.method("A", "tick:(I)V")!!.mojmapName)
        assertEquals("count", joined.first().fields.single().mojmapName)
        assertEquals("method_1", joined.method("B", "tick:()V")!!.intermediaryName)
    }

    @Test
    fun `a bridge method that yarn lists twice is kept once`() {
        val twice = listOf(cls("a", "class_1", "A", "A", member("b", "()V", "method_1", "go", "go"), member("method_1", "()V", "method_1", "go")))
        val jar = mapOf("a" to header(members = mapOf("b:()V" to ACC_PUBLIC)))
        val joined = JarDeclarations.join(twice, jar, Official.LISTED, hasIntermediary = true, hasYarn = true).single()
        assertEquals(listOf("b"), joined.methods.map { it.obfName })
        assertEquals(2, JarDeclarations.join(twice, emptyMap(), Official.LISTED, true, true).single().methods.size, "without its header nothing is known")
    }
}
