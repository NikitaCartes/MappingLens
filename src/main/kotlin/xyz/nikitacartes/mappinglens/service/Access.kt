package xyz.nikitacartes.mappinglens.service

import org.objectweb.asm.Opcodes
import java.lang.reflect.Modifier

/** The access flags of a class file as the modifiers that Java source carries. */
object Access {
    private const val VISIBILITY = Opcodes.ACC_PUBLIC or Opcodes.ACC_PROTECTED or Opcodes.ACC_PRIVATE

    /** The flags that a diff compares. The others are not the choice of the author or do not matter to a caller. */
    const val COMPARED = VISIBILITY or Opcodes.ACC_STATIC or Opcodes.ACC_FINAL or Opcodes.ACC_ABSTRACT

    /**
     * Whether the obfuscation alone explains the difference between the modifiers of the
     * [obfuscated] declaration and the [plain] one. The obfuscation drops `private` from a member
     * that a nested class reads, and makes some `protected` methods public. The two jars of 1.21.11
     * differ in this way in 2,962 members.
     */
    fun widened(obfuscated: Int, plain: Int): Boolean {
        val visibility = (obfuscated and VISIBILITY) to (plain and VISIBILITY)
        return (obfuscated xor plain) and COMPARED and VISIBILITY.inv() == 0 &&
            (visibility == 0 to Opcodes.ACC_PRIVATE || visibility == Opcodes.ACC_PUBLIC to Opcodes.ACC_PROTECTED)
    }

    /** Such as `public static final`. A declaration without a visibility modifier is `package-private`. */
    fun text(access: Int): String {
        val modifiers = Modifier.toString(access and COMPARED)
        return if (access and VISIBILITY != 0) modifiers else "package-private $modifiers".trim()
    }
}
