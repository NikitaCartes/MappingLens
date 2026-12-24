package xyz.nikitacartes.mappinglens.db

/**
 * Every name and descriptor of the index, each one time and each with a number.
 *
 * The rows of the index hold the numbers, so two rows carry the same name exactly when they carry the
 * same number, and a comparison of two versions compares integers. The number 0 stands for a missing
 * name. Numbers are given in the order the strings arrive and they never change.
 */
class StringTable private constructor(private var values: Array<String?>, private var slots: IntArray, size: Int) {
    constructor() : this(arrayOfNulls(1024), IntArray(2048), 1)

    /** One more than the last number. */
    var size = size
        private set

    operator fun get(id: Int): String? = values[id]

    /** The number of [value], 0 for null, or -1 when the index does not hold it. */
    fun find(value: String?): Int {
        if (value == null) return 0
        val slot = slots[slotOf(value)]
        return if (slot == 0) -1 else slot
    }

    /** The number of [value], which is added when it is new. */
    fun add(value: String?): Int {
        if (value == null) return 0
        val at = slotOf(value)
        if (slots[at] != 0) return slots[at]
        if (size == values.size) values = values.copyOf(size * 2)
        values[size] = value
        slots[at] = size++
        if (size * 2 > slots.size) {
            slots = IntArray(slots.size * 2)
            for (id in 1 until size) slots[slotOf(values[id]!!)] = id
        }
        return size - 1
    }

    /** A table that can grow while the readers of this one keep what they have. */
    fun copy() = StringTable(values.copyOf(), slots.copyOf(), size)

    /** The slot that holds [value], or the empty slot where it belongs. */
    private fun slotOf(value: String): Int {
        val hash = value.hashCode() * -0x61c88647
        var at = (hash xor (hash ushr 16)) and (slots.size - 1)
        while (slots[at] != 0 && values[slots[at]] != value) at = (at + 1) and (slots.size - 1)
        return at
    }
}

/** A hash map from positive integers to integers. A key that is absent gives -1. */
class IntMap(capacity: Int) {
    private val keys = IntArray(Integer.highestOneBit(capacity.coerceAtLeast(4) * 2) * 2)
    private val values = IntArray(keys.size)

    operator fun get(key: Int): Int {
        val at = slotOf(key)
        return if (keys[at] == 0) -1 else values[at]
    }

    operator fun set(key: Int, value: Int) {
        val at = slotOf(key)
        keys[at] = key
        values[at] = value
    }

    private fun slotOf(key: Int): Int {
        val hash = key * -0x61c88647
        var at = (hash xor (hash ushr 16)) and (keys.size - 1)
        while (keys[at] != 0 && keys[at] != key) at = (at + 1) and (keys.size - 1)
        return at
    }
}
