package xyz.nikitacartes.mappinglens.db

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PackFileTest {
    /** Class files of the JDK, which hold every kind of constant. */
    private val classes = listOf(String::class, Long::class, Map::class, StringBuilder::class, java.util.stream.Collectors::class)
        .map { it.javaObjectType }.associate { type ->
            "${type.name.replace('.', '/')}.class" to type.getResourceAsStream("/${type.name.replace('.', '/')}.class")!!.use { it.readBytes() }
        }

    @Test
    fun `a class is the same after a split`() {
        for ((name, bytes) in classes) {
            val (strings, rest) = PackFile.split(bytes)
            assertTrue(strings.size > rest.size / 10, name)
            assertContentEquals(bytes, PackFile.join(strings, rest), name)
        }
        val text = "no class".encodeToByteArray()
        assertContentEquals(text, PackFile.split(text).let { (strings, rest) -> PackFile.join(strings, rest) })
    }

    @Test
    fun `a reader sees what the writer adds and replaces`(@TempDir tmp: Path) {
        val file = tmp.resolve("pack.db")
        val many = classes + (1..300).associate { "a$it.class" to "content ${it % 7}".encodeToByteArray() } + ("version.json" to "{}".encodeToByteArray())
        PackFile.create(file).use { writer ->
            writer.add("mc-versions/1/merged-1.jar", 10, 0, many, splitNames = true)
            PackFile.open(file).use { reader ->
                val jar = reader.open("mc-versions/1/merged-1.jar")!!
                assertEquals(many.keys, jar.names.toSet())
                for ((name, bytes) in many) assertContentEquals(bytes, jar.read(name), name)
                assertNull(jar.read("missing.class"))
                assertNull(reader.open("mc-versions/2/merged-2.jar"))

                writer.sync()
                val size = Files.size(file)
                writer.add("mc-versions/2/merged-2.jar", 20, 0, many, splitNames = true, replaced = listOf("mc-versions/1/merged-1.jar"))
                writer.add("mappings/2.tiny", 5, 0, mapOf("" to "tiny".encodeToByteArray()))
                writer.sync()
                assertTrue(Files.size(file) - size < 40_000, "the same content is not stored again")
                assertEquals(listOf("2"), reader.folders("mc-versions"))
                assertEquals(mapOf("mc-versions/2/merged-2.jar" to 20L, "mappings/2.tiny" to 5L), reader.files())
                assertContentEquals("tiny".encodeToByteArray(), reader.open("mappings/2.tiny")!!.read(""))
                assertContentEquals(many.getValue("a7.class"), reader.open("mc-versions/2/merged-2.jar")!!.read("a7.class"))
            }
        }
    }
}
