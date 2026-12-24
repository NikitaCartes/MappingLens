package xyz.nikitacartes.mappinglens.config

import java.util.Collections

/**
 * Entry limits for everything the server holds in memory between requests.
 *
 * Every one of these caches is keyed on a version, so it grows with the number of versions a client
 * walks over rather than with the request rate. Left unbounded they fill the heap: sixteen reference
 * indexes alone reached 1557 MB.
 *
 * Each cache gets a count of its own rather than sharing one byte budget, because the entries differ
 * in size by four orders of magnitude, from a resolved jar path to a 61 MB reference index, and a
 * byte budget would need a size estimate for every value. The defaults follow the heap of the server,
 * see [perGigabyte]. Raise a count to trade heap for the work of rebuilding an entry.
 *
 * The sizes below are the retained heap of one entry, measured over 1.16.5, 1.21.4 and 1.21.11 in
 * the yarn namespace. Mojmap costs the same.
 */
data class CacheConfig(
    /**
     * Reverse-reference indexes scanned out of a jar, 34 to 61 MB each. Only versions that the index
     * does not cover reach this cache, so a complete index leaves it empty.
     */
    val referenceIndexes: Int = perGigabyte(2),
    /**
     * Declaration graphs scanned out of a jar, 10 to 19 MB each. Only versions that the index
     * does not cover reach this cache, so a complete index leaves it empty.
     */
    val declarations: Int = perGigabyte(1),
    /** Obfuscated-to-named maps built from the index, 17 to 32 MB per (version, namespace). */
    val nameMaps: Int = perGigabyte(1),
    /**
     * Class lists of jars, which the compiler reads to resolve tokens, 120 KB each on average. Each one
     * holds its jar open. A version has 110 to 130 jars and shares most of them with its neighbors.
     * The bytes of the classes come on top, and the garbage collector drops them when the heap is short.
     */
    val classJars: Int = perGigabyte(250),
    /**
     * Lists of the entries of jars, about 1 MB each. A version has four jars that a request can read: the
     * sources and the classes in both namespaces.
     */
    val openJars: Int = perGigabyte(16),
    /**
     * Resolved token lists, one per (version, class, namespace), each holding the class source.
     *
     * The entry size spans two orders of magnitude, because the source dominates it: 40 KB on
     * average over classes taken across the whole size range, 970 KB over the 20 largest classes of
     * a version. The default therefore takes 0.5% of the heap for ordinary browsing and 12% in the worst
     * case a client can reach.
     */
    val tokens: Int = perGigabyte(125),
    /** Resolved jar paths and library jar lists, one per version. Kilobytes in total. */
    val paths: Int = 2000,
) {
    init {
        require(
            listOf(referenceIndexes, declarations, nameMaps, classJars, openJars, tokens, paths).all { it > 0 }
        ) { "every cache limit must be at least 1, but was: $this" }
    }

    private companion object {
        /** [count] entries for each gigabyte of the heap, which has at least one. */
        fun perGigabyte(count: Int): Int = maxOf(count, (count * Runtime.getRuntime().maxMemory() / (1L shl 30)).toInt())
    }
}

/**
 * An access-ordered map that evicts its eldest entry once it holds more than [maxEntries].
 *
 * ponytail: LinkedHashMap in access order is the JDK's LRU, so no cache library is needed. Callers
 * read and write it with `get` and `put` rather than `computeIfAbsent`, so a miss does not hold the
 * monitor for the seconds an entry takes to build. Two requests that miss at once both build and the
 * second write wins; every value here is derived from an immutable index, so a double build wastes
 * work but cannot give a wrong answer.
 */
fun <K, V> lruCache(maxEntries: Int): MutableMap<K, V> =
    Collections.synchronizedMap(
        object : LinkedHashMap<K, V>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<K, V>): Boolean = size > maxEntries
        }
    )
