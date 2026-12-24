package xyz.nikitacartes.mappinglens.service

import xyz.nikitacartes.mappinglens.model.SourceToken
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TokenServiceTest {

    private val source = """
        package p;
        import java.util.List;
        public class Foo {
            int count;
            List<String> items;
            String[] arr;
            void run(String s, int n) {
                this.count = n;
                s.trim();
                items.size();
            }
            <T> T id(T x) { return x; }
            Runnable task = new Runnable() {
                public void run() { items.clear(); }
            };
        }
    """.trimIndent()

    // Resolved against the JDK alone (Foo itself is resolved from the same compilation unit).
    private val tokens: List<SourceToken> =
        TokenService.tokensFor("p/Foo", source, emptyList())

    private fun find(type: String, name: String?, className: String): SourceToken? =
        tokens.firstOrNull { it.type == type && it.name == name && it.className == className }

    @Test
    fun `method descriptors use JVM param and return types`() {
        val run = find("method", "run", "p/Foo")
        assertNotNull(run, "run() should resolve")
        assertEquals("(Ljava/lang/String;I)V", run.descriptor)
        assertTrue(run.declaration)

        assertEquals("()Ljava/lang/String;", find("method", "trim", "java/lang/String")?.descriptor)
        assertEquals("()I", find("method", "size", "java/util/List")?.descriptor)
    }

    @Test
    fun `field descriptors cover primitive, generic-erased, and array types`() {
        assertEquals("I", find("field", "count", "p/Foo")?.descriptor)
        assertEquals("Ljava/util/List;", find("field", "items", "p/Foo")?.descriptor)
        assertEquals("[Ljava/lang/String;", find("field", "arr", "p/Foo")?.descriptor)
    }

    @Test
    fun `type variables erase to Object`() {
        assertEquals("(Ljava/lang/Object;)Ljava/lang/Object;", find("method", "id", "p/Foo")?.descriptor)
    }

    @Test
    fun `class tokens carry internal owner names`() {
        assertNotNull(find("class", null, "java/lang/String"), "String type should be a class token")
        assertNotNull(find("class", null, "java/util/List"), "List type should be a class token")
    }

    @Test
    fun `a member of an anonymous class has no token, and the code inside has`() {
        assertTrue(tokens.none { '-' in it.className }, "JavaParser makes up a random name for the class")
        assertNotNull(find("class", null, "java/lang/Runnable"))
        assertNotNull(find("method", "clear", "java/util/List"))
    }

    @Test
    fun `a name in a lambda, a switch or a record header has a token`() {
        val found = tokensOf(
            """
            record Foo(java.util.List<String> items, Thread.State state) {
                int size() {
                    items.forEach(it -> it.trim());
                    return switch (state) { case NEW -> 1; default -> 2; };
                }
            }
            """
        )
        assertTrue(found.any { it.name == "trim" && it.descriptor == "()Ljava/lang/String;" })
        assertTrue(found.any { it.name == "NEW" && it.className == "java/lang/Thread\$State" && it.type == "field" })
        assertEquals(listOf(1 to 35), found.filter { it.name == "items" && it.declaration }.map { it.startLine to it.startColumn })
    }

    @Test
    fun `a name that the compiler adds has no token`() {
        val found = tokensOf(
            """
            @Deprecated @SuppressWarnings("all")
            enum Foo { ONE(1) { int twice() { return 2; } }; Foo(int i) {} abstract int twice(); }
            """
        )
        assertTrue(found.none { it.name == "value" }, "the annotation does not spell `value`")
        assertEquals(1, found.count { it.type == "class" && it.className == "Foo" }, "the constant does not spell its type")
        assertEquals(listOf(2 to 12), found.filter { it.name == "ONE" }.map { it.startLine to it.startColumn })
    }

    @Test
    fun `an error in the source costs the tokens of that place alone`() {
        val found = tokensOf(
            """
            import a.Missing;
            import java.util.List;
            class Foo {
                @Missing int a = nowhere.call(1);
                void broken() { int = ; }
                int size(List<String> items) { return items.size(); }
            }
            """
        )
        assertTrue(found.any { it.name == "size" && it.className == "java/util/List" })
        // A class that no jar has is known by the import.
        assertEquals(2, found.count { it.type == "class" && it.className == "a/Missing" })
        assertTrue(found.none { it.name == "call" })
    }

    private fun tokensOf(source: String) = TokenService.tokensFor("Foo", source.trimIndent(), emptyList())

    @Test
    fun `tokens carry a 1-based range`() {
        val run = find("method", "run", "p/Foo")!!
        assertTrue(run.startLine >= 1 && run.startColumn >= 1)
        assertTrue(run.endColumn > run.startColumn)
    }
}
