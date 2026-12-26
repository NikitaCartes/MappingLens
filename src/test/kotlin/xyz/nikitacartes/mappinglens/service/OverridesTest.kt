package xyz.nikitacartes.mappinglens.service

import org.objectweb.asm.Opcodes
import xyz.nikitacartes.mappinglens.db.ClassDecl
import kotlin.test.Test
import kotlin.test.assertEquals

class OverridesTest {

    // abstract class Renderer<S extends State> { void draw(S s); private void own(); static void make(); void near(); }
    // class LivingRenderer extends Renderer<Living> { void draw(Living s); void draw(Item i); void own(); static void make(); }
    // class CreeperRenderer extends LivingRenderer { void draw(Living s); }, and b/Far has a near() in another package.
    private val classes = mapOf(
        "a/Renderer" to decl(listOf("java/lang/Object"), listOf("a/LivingRenderer"), "draw:(La/State;)V", "own:()V", "make:()V", "near:()V", "<init>:()V"),
        "a/LivingRenderer" to decl(
            listOf("a/Renderer"), listOf("a/CreeperRenderer", "b/Far"),
            "draw:(La/Item;)V", "draw:(La/Living;)V", "draw:(La/State;)V", "own:()V", "make:()V", "<init>:()V",
        ),
        "a/CreeperRenderer" to decl(listOf("a/LivingRenderer"), emptyList(), "draw:(La/Living;)V", "near:()V"),
        "b/Far" to decl(listOf("a/LivingRenderer"), emptyList(), "near:()V"),
        "a/State" to decl(emptyList(), listOf("a/Living")),
        "a/Living" to decl(listOf("a/State"), emptyList()),
        "a/Item" to decl(emptyList(), emptyList()),
    )
    private val flags = mapOf(
        "a/Renderer" to mapOf("own:()V" to Opcodes.ACC_PRIVATE, "make:()V" to Opcodes.ACC_STATIC, "near:()V" to 0),
        "a/LivingRenderer" to mapOf("make:()V" to Opcodes.ACC_STATIC, "draw:(La/State;)V" to (Opcodes.ACC_PUBLIC or Opcodes.ACC_SYNTHETIC)),
    )

    private fun decl(supertypes: List<String>, subtypes: List<String>, vararg members: String) = ClassDecl(0, supertypes, subtypes, members.toList())

    private val overrides = Overrides(classes::get) { flags[it].orEmpty() }

    @Test
    fun `an override is joined through its bridge`() {
        val draw = overrides.of("a/Renderer").single { it.method == "a/Renderer:draw:(La/State;)V" }
        assertEquals(listOf("a/LivingRenderer:draw:(La/Living;)V", "a/CreeperRenderer:draw:(La/Living;)V"), draw.overriddenBy)
        val creeper = overrides.of("a/CreeperRenderer").single { it.method.startsWith("a/CreeperRenderer:draw") }
        assertEquals(listOf("a/LivingRenderer:draw:(La/Living;)V", "a/Renderer:draw:(La/State;)V"), creeper.overrides)
        assertEquals(emptyList(), creeper.overriddenBy)
    }

    @Test
    fun `private, static and constructor declarations override nothing`() {
        assertEquals(listOf("a/LivingRenderer:draw:(La/Living;)V"), overrides.of("a/LivingRenderer").map { it.method })
    }

    @Test
    fun `a package-private method has no override in another package`() {
        assertEquals(listOf("a/CreeperRenderer:near:()V"), overrides.of("a/Renderer").single { it.method == "a/Renderer:near:()V" }.overriddenBy)
        assertEquals(emptyList(), overrides.of("b/Far"))
    }

    @Test
    fun `the family is the same from each of its methods`() {
        val family = listOf("a/Renderer:draw:(La/State;)V", "a/LivingRenderer:draw:(La/Living;)V", "a/CreeperRenderer:draw:(La/Living;)V")
        for (key in family) assertEquals(family.toSet(), overrides.family(key).map { it.key }.toSet())
        assertEquals(emptySet(), overrides.family("a/Renderer:<init>:()V"))
    }
}
