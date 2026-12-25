package xyz.nikitacartes.mappinglens.db

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Class files of an obfuscated jar with other names for the classes. The obfuscation gives new names to every
 * version, and with the intermediary names most classes are the same as in the version before.
 *
 * [encode] writes the mark 0 before each name that it puts in, because no text constant of a class file
 * holds that byte. [decode] thus finds every one of them, and gives the first bytes back.
 */
internal object ClassNames {
    private const val HEADER = 10
    private const val TEXT: Byte = 1
    private const val CLASS: Byte = 7
    private const val MARK = '\u0000'

    /** The class file [bytes] with the names that [rename] has. A file that is not a class stays as it is. */
    fun encode(bytes: ByteArray, rename: (String) -> String?): ByteArray {
        if (!isClass(bytes)) return bytes
        val input = ByteBuffer.wrap(bytes)
        val classes = HashSet<Int>()
        walkConstants(input) { _, at, _ -> if (bytes[at] == CLASS) classes += input.getShort(at + 1).toInt() and 0xFFFF }
        return mapTexts(bytes) { number, text ->
            if (number in classes) rename(text)?.let { return@mapTexts MARK + it }
            if (';' !in text) return@mapTexts text
            // The types of a descriptor or a signature.
            var end = 0
            buildString {
                while (true) {
                    val start = text.indexOf('L', end) + 1
                    if (start == 0) break
                    append(text, end, start)
                    end = start
                    val stop = text.indexOfAny(ENDS, start)
                    if (stop < 0) break
                    rename(text.substring(start, stop))?.let { append(MARK).append(it); end = stop }
                }
                append(text, end, text.length)
            }
        }
    }

    /** What [encode] got, where [rename] gives the name of each one that it put in. */
    fun decode(bytes: ByteArray, rename: (String) -> String): ByteArray {
        if (!isClass(bytes)) return bytes
        return mapTexts(bytes) { _, text ->
            var mark = text.indexOf(MARK)
            if (mark < 0) return@mapTexts text
            var end = 0
            buildString {
                while (mark >= 0) {
                    append(text, end, mark)
                    end = text.indexOfAny(ENDS, mark).let { if (it < 0) text.length else it }
                    append(rename(text.substring(mark + 1, end)))
                    mark = text.indexOf(MARK, end)
                }
                append(text, end, text.length)
            }
        }
    }

    private val ENDS = charArrayOf(';', '<')

    private fun isClass(bytes: ByteArray) = bytes.size > HEADER && ByteBuffer.wrap(bytes).getInt() == 0xCAFEBABE.toInt()

    /** The class file with [map] of each text constant and its number. Each character of a text stands for one byte. */
    private inline fun mapTexts(bytes: ByteArray, map: (Int, String) -> String): ByteArray {
        val out = ByteArrayOutputStream(bytes.size + bytes.size / 4)
        var copied = 0
        val end = walkConstants(ByteBuffer.wrap(bytes)) { number, at, size ->
            if (bytes[at] == TEXT) {
                val text = String(bytes, at + 3, size - 3, Charsets.ISO_8859_1)
                val new = map(number, text)
                if (new !== text && new != text) {
                    out.write(bytes, copied, at + 1 - copied)
                    out.write(new.length ushr 8)
                    out.write(new.length)
                    out.writeBytes(new.toByteArray(Charsets.ISO_8859_1))
                    copied = at + size
                }
            }
        }
        check(end <= bytes.size)
        out.write(bytes, copied, bytes.size - copied)
        return out.toByteArray()
    }

    /** Gives the number, the position and the size of each constant to [visit], and returns the position after the last one. */
    private inline fun walkConstants(bytes: ByteBuffer, visit: (Int, Int, Int) -> Unit): Int {
        val count = bytes.getShort(HEADER - 2).toInt() and 0xFFFF
        var at = HEADER
        var number = 1
        while (number < count) {
            val tag = bytes.get(at).toInt()
            val size = 1 + when (tag) {
                1 -> 2 + (bytes.getShort(at + 1).toInt() and 0xFFFF)
                3, 4, 9, 10, 11, 12, 17, 18 -> 4
                5, 6 -> 8
                7, 8, 16, 19, 20 -> 2
                15 -> 3
                else -> error("Unknown constant $tag in a class file")
            }
            visit(number, at, size)
            at += size
            // A long or a double takes two numbers of the constant pool.
            number += if (tag == 5 || tag == 6) 2 else 1
        }
        return at
    }
}
