package xyz.nikitacartes.mappinglens.db

import java.util.Arrays

/**
 * A content as the places where it differs from an older one, the way git stores it: bytes to insert, then
 * a run to copy from the base, and so on to the end. The base can have a base of its own.
 */
internal object Delta {
    /** The longest way from a content to one that is there in full. */
    private const val DEPTH = 16

    /** What to store for [bytes]: the differences to one of [bases], which come with their numbers, or everything. */
    fun shrink(bytes: ByteArray, bases: List<Pair<Int, ByteArray>>): ByteArray {
        val best = bases.map { (id, base) -> deflate(of(bytes, base), id) }.minByOrNull { it.size }
        // To deflate everything takes the most time, and cannot win against a small difference.
        if (best != null && best.size < bytes.size / 16) return best
        val alone = deflate(bytes)
        return if (best != null && best.size < alone.size * 4 / 5) best else alone
    }

    /** The content [id] as a base for [shrink], or null when the way to a full content is long. [stored] reads what the file holds. */
    inline fun base(id: Int, stored: (Int) -> ByteArray): Pair<Int, ByteArray>? {
        val chain = arrayListOf(stored(id))
        while (baseOf(chain.last()) != 0) chain += stored(baseOf(chain.last()))
        if (chain.size > DEPTH) return null
        return id to chain.dropLast(1).foldRight(inflate(chain.last())) { differences, base -> apply(inflate(differences), base) }
    }

    /** The base is searched by blocks of this many bytes, so a shorter run in common is not found. */
    private const val BLOCK = 16

    fun of(bytes: ByteArray, base: ByteArray): ByteArray {
        val out = IntPacker()
        out.add(bytes.size)
        val shift = Integer.numberOfLeadingZeros(maxOf(16, base.size / BLOCK * 2))
        // The first place of each block in the base, plus one.
        val places = IntArray(1 shl (32 - shift))
        for (at in base.size / BLOCK * BLOCK - BLOCK downTo 0 step BLOCK) places[hash(base, at) ushr shift] = at + 1

        var at = 0
        var written = 0
        // Where the base goes on when nothing was inserted or removed since the last copy.
        var expected = 0
        while (at + BLOCK <= bytes.size) {
            var from = expected + at - written
            if (!same(bytes, at, base, from)) from = places[hash(bytes, at) ushr shift] - 1
            if (!same(bytes, at, base, from)) {
                at++
                continue
            }
            while (at > written && from > 0 && bytes[at - 1] == base[from - 1]) {
                at--
                from--
            }
            val length = Arrays.mismatch(bytes, at, bytes.size, base, from, base.size).let { if (it < 0) bytes.size - at else it }
            out.add(at - written)
            out.add(bytes, written, at)
            out.add(length)
            out.add(from - expected)
            at += length
            written = at
            expected = from + length
        }
        out.add(bytes.size - written)
        out.add(bytes, written, bytes.size)
        return out.bytes()
    }

    fun apply(delta: ByteArray, base: ByteArray): ByteArray {
        val ints = IntUnpacker(delta)
        val bytes = ByteArray(ints.next())
        var at = 0
        var from = 0
        while (true) {
            at = ints.copyTo(bytes, at, ints.next())
            if (at == bytes.size) return bytes
            val length = ints.next()
            from += ints.next()
            base.copyInto(bytes, at, from, from + length)
            at += length
            from += length
        }
    }

    private fun same(bytes: ByteArray, at: Int, base: ByteArray, from: Int) =
        from >= 0 && from + BLOCK <= base.size && Arrays.equals(bytes, at, at + BLOCK, base, from, from + BLOCK)

    private fun hash(bytes: ByteArray, at: Int): Int {
        var hash = 0
        for (i in at until at + BLOCK) hash = hash * 31 + bytes[i]
        return hash * -0x61c88647
    }
}
