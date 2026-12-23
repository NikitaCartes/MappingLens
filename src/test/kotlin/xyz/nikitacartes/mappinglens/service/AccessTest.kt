package xyz.nikitacartes.mappinglens.service

import org.junit.jupiter.api.Test
import org.objectweb.asm.Opcodes.ACC_FINAL
import org.objectweb.asm.Opcodes.ACC_PRIVATE
import org.objectweb.asm.Opcodes.ACC_PROTECTED
import org.objectweb.asm.Opcodes.ACC_PUBLIC
import org.objectweb.asm.Opcodes.ACC_STATIC
import org.objectweb.asm.Opcodes.ACC_SYNCHRONIZED
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AccessTest {
    @Test
    fun `flags read as the modifiers of the source`() {
        assertEquals("public static final", Access.text(ACC_PUBLIC or ACC_STATIC or ACC_FINAL or ACC_SYNCHRONIZED))
        assertEquals("package-private", Access.text(0))
        assertEquals("package-private static", Access.text(ACC_STATIC))
    }

    @Test
    fun `the obfuscation only widens the visibility`() {
        assertTrue(Access.widened(obfuscated = ACC_STATIC, plain = ACC_PRIVATE or ACC_STATIC))
        assertTrue(Access.widened(obfuscated = ACC_PUBLIC, plain = ACC_PROTECTED))
        assertFalse(Access.widened(obfuscated = ACC_PRIVATE, plain = 0), "a real change")
        assertFalse(Access.widened(obfuscated = ACC_PUBLIC, plain = ACC_PRIVATE))
        assertFalse(Access.widened(obfuscated = 0, plain = ACC_PRIVATE or ACC_FINAL), "final changed as well")
    }
}
