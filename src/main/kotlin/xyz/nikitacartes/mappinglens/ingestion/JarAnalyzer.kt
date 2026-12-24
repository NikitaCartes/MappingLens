package xyz.nikitacartes.mappinglens.ingestion

import org.objectweb.asm.ClassReader
import org.objectweb.asm.commons.ClassRemapper
import org.objectweb.asm.commons.Remapper
import org.objectweb.asm.util.Textifier
import org.objectweb.asm.util.TraceClassVisitor
import xyz.nikitacartes.mappinglens.db.Jar
import java.io.PrintWriter
import java.io.StringWriter

/**
 * ASM-backed helper for reading classes from Minecraft jars and producing javap-like text.
 */
object JarAnalyzer {
    fun disassembleText(jar: Jar, internalClassName: String, remapper: Remapper? = null): String? {
        val reader = ClassReader(jar.read("$internalClassName.class") ?: return null)
        val writer = StringWriter()
        val trace = TraceClassVisitor(null, Textifier(), PrintWriter(writer))
        val visitor = if (remapper == null) trace else ClassRemapper(trace, remapper)
        reader.accept(visitor, ClassReader.SKIP_FRAMES)
        return writer.toString()
    }
}
