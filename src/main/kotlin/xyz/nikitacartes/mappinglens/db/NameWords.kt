package xyz.nikitacartes.mappinglens.db

import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ln

/**
 * The words of every name, and the ranked search over them. A word is a run of letters and digits, so
 * `net/minecraft/block/Block` has four of them and `getBlock` is one.
 *
 * The answers are those of an FTS5 table with one row for each class and each member of a version, and
 * the columns of [Column]. Such tables took 6 GB for 555 versions. The server has all the names in
 * memory, so a search goes over every row of the version, which takes about a millisecond.
 */
internal class NameWords(private val index: MappingIndex) {
    /** The columns of a row. A member is listed under `Owner#member`, except in the last two. */
    enum class Column { YARN, MOJMAP, INTERMEDIARY, OBFUSCATED, SIMPLE }

    /** A match, where [member] is null for a class. A lower [rank] is a better match. */
    class Match(val position: Int, val member: Int?, val kind: Int, val rank: Double)

    // The words of the string `id` are `words[starts[id] until starts[id + 1]]`. A word is its place in
    // the alphabet, so the words with a common prefix are neighbours.
    private val alphabet: Array<String>
    private val starts = IntArray(index.strings.size + 1)
    private val words: IntArray

    // The strings with the word `w` are `strings[holders[w] until holders[w + 1]]`, one for each time.
    private val holders: IntArray
    private val strings: IntArray

    /** The words of a version in all rows and columns together. */
    private val totals = ConcurrentHashMap<Int, Long>()

    init {
        val split = (0 until index.strings.size).toList().parallelStream().map { id ->
            index.strings[id]?.takeIf { ';' !in it && '(' !in it }?.let(::wordsOf).orEmpty()
        }.toList()
        alphabet = split.flatMapTo(HashSet()) { it }.toTypedArray().apply { sort() }
        val places = HashMap<String, Int>(alphabet.size * 2)
        alphabet.forEachIndexed { at, word -> places[word] = at }
        split.forEachIndexed { id, own -> starts[id + 1] = starts[id] + own.size }
        words = IntArray(starts.last())
        split.forEachIndexed { id, own -> own.forEachIndexed { at, word -> words[starts[id] + at] = places.getValue(word) } }

        holders = IntArray(alphabet.size + 1)
        words.forEach { holders[it + 1]++ }
        for (at in 1 until holders.size) holders[at] += holders[at - 1]
        strings = IntArray(words.size)
        val next = holders.copyOf()
        for (id in split.indices) for (at in starts[id] until starts[id + 1]) strings[next[words[at]]++] = id
    }

    private fun length(string: Int) = starts[string + 1] - starts[string]

    /** The words of a query that stand next to each other. The last one can be the start of a longer word. */
    private inner class Phrase(query: String, prefix: Boolean) {
        private val ranges: List<IntRange> = wordsOf(query).let { all ->
            all.mapIndexed { at, word ->
                val first = placeOf(word)
                if (prefix && at == all.lastIndex) first until placeOf(word + Char.MAX_VALUE)
                else if (alphabet.getOrNull(first) == word) first..first else IntRange.EMPTY
            }
        }
        private val size = ranges.size
        private val lowest = IntArray(size) { ranges[it].first }
        private val highest = IntArray(size) { ranges[it].last }

        /** How often each word of the phrase stands in each string. */
        private val counts = Array(size) { word ->
            ByteArray(index.strings.size).also { count ->
                if (!ranges[word].isEmpty()) for (at in holders[lowest[word]] until holders[highest[word] + 1]) count[strings[at]]++
            }
        }

        private fun placeOf(word: String): Int = alphabet.binarySearch(word).let { if (it < 0) -it - 1 else it }

        /** How often the phrase stands in the words of [owner] followed by those of [name]. */
        fun count(owner: Int, name: Int): Int {
            if (size == 0) return 0
            if (size == 1) return counts[0][owner] + counts[0][name]
            for (count in counts) if (count[owner] + count[name] == 0) return 0
            val split = length(owner)
            var found = 0
            for (first in 0..split + length(name) - size) {
                if (standsAt { if (first + it < split) words[starts[owner] + first + it] else words[starts[name] + first + it - split] }) found++
            }
            return found
        }

        /** How often the phrase stands in the last [length] words of [name]. */
        fun countTail(name: Int, length: Int): Int {
            if (size == 0) return 0
            for (count in counts) if (count[name].toInt() == 0) return 0
            var found = 0
            for (first in starts[name + 1] - length..starts[name + 1] - size) if (standsAt { words[first + it] }) found++
            return found
        }

        private inline fun standsAt(word: (Int) -> Int): Boolean {
            for (at in 0 until size) if (word(at) < lowest[at] || word(at) > highest[at]) return false
            return true
        }
    }

    /**
     * The rows of [names] with every one of [phrases], the best match of each kind first. The last word
     * of the last phrase is a prefix when [prefix] is set. [kind] is 0 for the classes, 1 for the
     * methods, 2 for the fields and null for everything.
     */
    fun search(names: VersionNames, phrases: List<String>, prefix: Boolean, columns: Set<Column>, kind: Int?): List<Match> {
        val wanted = phrases.mapIndexed { at, phrase -> Phrase(phrase, prefix && at == phrases.lastIndex) }.toTypedArray()
        val inYarn = Column.YARN in columns
        val inMojmap = Column.MOJMAP in columns
        val inIntermediary = Column.INTERMEDIARY in columns
        val inObfuscated = Column.OBFUSCATED in columns

        class Found(val position: Int, val member: Int?, val kind: Int, val length: Int, val counts: IntArray)

        val found = ArrayList<Found>()
        val rowsWith = IntArray(wanted.size)
        val counts = IntArray(wanted.size)
        var rows = 0
        fun add(position: Int, member: Int, rowKind: Int, length: Int) {
            rows++
            var all = true
            for (at in counts.indices) if (counts[at] > 0) rowsWith[at]++ else all = false
            if (all && (kind == null || kind == rowKind)) found += Found(position, member.takeIf { it >= 0 }, rowKind, length, counts.copyOf())
        }

        forEachRow(names) { position, member, rowKind, yarnOwner, mojmapOwner, intermediaryOwner, yarn, mojmap, intermediary, obfuscated, simple, tail, length ->
            for (at in wanted.indices) {
                val phrase = wanted[at]
                var count = 0
                if (inYarn && yarn != 0) count += phrase.count(yarnOwner, yarn)
                if (inMojmap && mojmap != 0) count += phrase.count(mojmapOwner, mojmap)
                if (inIntermediary && intermediary != 0) count += phrase.count(intermediaryOwner, intermediary)
                if (inObfuscated) count += phrase.count(0, obfuscated)
                count += if (tail < 0) phrase.count(0, simple) else phrase.countTail(simple, tail)
                counts[at] = count
            }
            add(position, member, rowKind, length)
        }

        // The bm25 function of FTS5.
        val average = totals.computeIfAbsent(names.version.id) {
            var total = 0L
            forEachRow(names) { _, _, _, _, _, _, _, _, _, _, _, _, length -> total += length }
            total
        }.toDouble() / rows
        val weights = rowsWith.map { hits -> ln((rows - hits + 0.5) / (hits + 0.5)).let { if (it <= 0.0) 1e-6 else it } }
        return found.map { row ->
            var score = 0.0
            for (at in weights.indices) {
                val count = row.counts[at].toDouble()
                score += weights[at] * ((count * (K1 + 1.0)) / (count + K1 * (1 - B + B * row.length / average)))
            }
            Match(row.position, row.member, row.kind, -1.0 * score)
        }.sortedWith(compareBy({ it.kind }, { it.rank }))
    }

    /**
     * Calls [row] for every class and then for its members, with the numbers of the names. The owners
     * are 0 for a class, its member is -1, and `tail` is how many of the last words of `simple` count, or -1 for all.
     */
    private inline fun forEachRow(
        names: VersionNames,
        row: (
            position: Int, member: Int, kind: Int, yarnOwner: Int, mojmapOwner: Int, intermediaryOwner: Int,
            yarn: Int, mojmap: Int, intermediary: Int, obfuscated: Int, simple: Int, tail: Int, length: Int,
        ) -> Unit,
    ) {
        val list = names.list
        val classes = index.classes
        for (position in list.contents.indices) {
            val content = list.contents[position]
            val yarnOwner = classes.yarn[content]
            val mojmapOwner = classes.mojmap[content]
            val intermediaryOwner = classes.intermediary[content]
            val full = if (yarnOwner != 0) yarnOwner else if (mojmapOwner != 0) mojmapOwner else intermediaryOwner
            val tail = simpleLength(full)
            val official = list.official[position]
            row(
                position, -1, 0, 0, 0, 0, yarnOwner, mojmapOwner, intermediaryOwner, official, full, tail,
                length(yarnOwner) + length(mojmapOwner) + length(intermediaryOwner) + length(official) + tail,
            )

            val members = classes.members[content]!!
            val officialMembers = index.officialMembers[list.officialMembers[position]]!!
            for (at in officialMembers.indices) {
                val first = at * ClassContents.WIDTH
                val yarn = members[first + ClassContents.YARN]
                val mojmap = members[first + ClassContents.MOJMAP]
                val own = members[first + ClassContents.INTERMEDIARY]
                // An override is not listed under its intermediary name, because a search for
                // `method_5773` asks for the declaration and not for the hundreds of overrides.
                val intermediary = if (members[first + ClassContents.FLAGS] and ClassContents.OVERRIDES != 0) 0 else own
                val simple = if (yarn != 0) yarn else if (mojmap != 0) mojmap else own
                var length = length(officialMembers[at]) + length(simple)
                if (yarn != 0) length += length(yarnOwner) + length(yarn)
                if (mojmap != 0) length += length(mojmapOwner) + length(mojmap)
                if (intermediary != 0) length += length(intermediaryOwner) + length(intermediary)
                row(
                    position, at, if (at < classes.methods[content]) 1 else 2, yarnOwner, mojmapOwner, intermediaryOwner,
                    yarn, mojmap, intermediary, officialMembers[at], simple, -1, length,
                )
            }
        }
    }

    /** How many words of a class name follow the package and the outer class. */
    private fun simpleLength(name: Int): Int {
        val text = index.strings[name] ?: return 0
        var words = 0
        var inWord = false
        for (at in text.lastIndexOfAny(SEPARATORS) + 1 until text.length) {
            val letter = text[at].isLetterOrDigit()
            if (letter && !inWord) words++
            inWord = letter
        }
        return words
    }

    companion object {
        private const val K1 = 1.2
        private const val B = 0.75
        private val SEPARATORS = charArrayOf('/', '$')
        private val MARKS = Regex("\\p{M}+")

        /** The words of [text] in lower case and without diacritics. */
        fun wordsOf(text: String): List<String> {
            val plain = if (text.all { it.code < 128 }) text else MARKS.replace(Normalizer.normalize(text, Normalizer.Form.NFD), "")
            return buildList {
                var start = -1
                for (at in 0..plain.length) {
                    val letter = at < plain.length && plain[at].isLetterOrDigit()
                    if (letter && start < 0) start = at
                    if (!letter && start >= 0) {
                        add(plain.substring(start, at).lowercase())
                        start = -1
                    }
                }
            }
        }
    }
}
