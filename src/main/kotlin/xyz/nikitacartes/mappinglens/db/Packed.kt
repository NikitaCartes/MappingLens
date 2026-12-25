package xyz.nikitacartes.mappinglens.db

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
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

    fun add(values: ByteArray, from: Int, to: Int) {
        if (size + to - from > bytes.size) bytes = bytes.copyOf(maxOf(bytes.size * 2, size + to - from))
        values.copyInto(bytes, size, from, to)
        size += to - from
    }

    fun bytes(): ByteArray = bytes.copyOf(size)

    fun deflated(): ByteArray = deflate(bytes())
}

/** Reads what [IntPacker] wrote, after [inflate]. */
internal class IntUnpacker(private val bytes: ByteArray) {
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

    /** Copies [count] bytes to the place [at] of [target], and returns the place after them. */
    fun copyTo(target: ByteArray, at: Int, count: Int): Int {
        bytes.copyInto(target, at, this.at, this.at + count)
        this.at += count
        return at + count
    }
}

/** The deflated [bytes]. When the bytes are the differences to another content, [base] is the number of that one. */
internal fun deflate(bytes: ByteArray, base: Int = 0): ByteArray {
    val deflater = Deflater()
    try {
        deflater.setInput(bytes)
        deflater.finish()
        val out = ByteArrayOutputStream(max(64, bytes.size / 4))
        // The size of the text comes first, so a reader fills one array. The sign says that a base follows.
        val header = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(if (base == 0) bytes.size else bytes.size or Int.MIN_VALUE).putInt(base)
        out.write(header.array(), 0, if (base == 0) 4 else 8)
        val buffer = ByteArray(8192)
        while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
        return out.toByteArray()
    } finally {
        deflater.end()
    }
}

/** The number of the content that the differences in [deflated] belong to, or 0 when everything is there. */
internal fun baseOf(deflated: ByteArray): Int = if (header(deflated, 0) < 0) header(deflated, 4) else 0

private fun header(deflated: ByteArray, at: Int): Int = ByteBuffer.wrap(deflated).order(ByteOrder.LITTLE_ENDIAN).getInt(at)

internal fun inflate(bytes: ByteArray): ByteArray = Inflater().let { inflater ->
    try {
        inflate(bytes, inflater)
    } finally {
        inflater.end()
    }
}

/** For a caller that reads many, because a new [Inflater] costs more than a small block. */
internal fun inflate(bytes: ByteArray, inflater: Inflater): ByteArray {
    val size = header(bytes, 0)
    val start = if (size < 0) 8 else 4
    val out = ByteArray(size and Int.MAX_VALUE)
    inflater.reset()
    inflater.setInput(bytes, start, bytes.size - start)
    var done = 0
    while (done < out.size) {
        val read = inflater.inflate(out, done, out.size - done)
        check(read > 0) { "The index holds a damaged block" }
        done += read
    }
    return out
}
