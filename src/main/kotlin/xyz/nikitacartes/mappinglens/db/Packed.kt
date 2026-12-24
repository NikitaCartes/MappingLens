package xyz.nikitacartes.mappinglens.db

import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.Inflater
import kotlin.math.max

/** Writes integers with one byte for a small number and up to five for a large one. */
internal class IntPacker {
    private var bytes = ByteArray(4096)
    private var size = 0

    /** [value] can be negative, but a small absolute value takes less space. */
    fun add(value: Int) {
        if (size + 5 > bytes.size) bytes = bytes.copyOf(bytes.size * 2)
        var rest = (value shl 1) xor (value shr 31)
        while (rest and 0x7F.inv() != 0) {
            bytes[size++] = (rest or 0x80).toByte()
            rest = rest ushr 7
        }
        bytes[size++] = rest.toByte()
    }

    /** The count of [values], and the step from each one to the next. */
    fun addAll(values: IntArray) {
        add(values.size)
        var last = 0
        for (value in values) {
            add(value - last)
            last = value
        }
    }

    fun deflated(): ByteArray = deflate(bytes.copyOf(size))
}

/** Reads what [IntPacker] wrote. */
internal class IntUnpacker(deflated: ByteArray) {
    private val bytes = inflate(deflated)
    private var at = 0

    val hasNext: Boolean get() = at < bytes.size

    fun next(): Int {
        var value = 0
        var shift = 0
        while (true) {
            val byte = bytes[at++].toInt()
            value = value or ((byte and 0x7F) shl shift)
            if (byte >= 0) break
            shift += 7
        }
        return (value ushr 1) xor -(value and 1)
    }

    fun nextArray(): IntArray {
        var last = 0
        return IntArray(next()) { last += next(); last }
    }
}

internal fun deflate(bytes: ByteArray): ByteArray {
    val deflater = Deflater()
    try {
        deflater.setInput(bytes)
        deflater.finish()
        val out = ByteArrayOutputStream(max(64, bytes.size / 4))
        // The size of the text comes first, so a reader fills one array.
        repeat(4) { out.write(bytes.size ushr (it * 8)) }
        val buffer = ByteArray(8192)
        while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
        return out.toByteArray()
    } finally {
        deflater.end()
    }
}

internal fun inflate(bytes: ByteArray): ByteArray {
    val out = ByteArray((0..3).sumOf { (bytes[it].toInt() and 0xFF) shl (it * 8) })
    val inflater = Inflater()
    try {
        inflater.setInput(bytes, 4, bytes.size - 4)
        var size = 0
        while (size < out.size) {
            val read = inflater.inflate(out, size, out.size - size)
            check(read > 0) { "The index holds a damaged block" }
            size += read
        }
        return out
    } finally {
        inflater.end()
    }
}
