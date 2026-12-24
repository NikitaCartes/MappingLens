package xyz.nikitacartes.mappinglens.service

import xyz.nikitacartes.mappinglens.db.IndexFile
import xyz.nikitacartes.mappinglens.db.MappingIndex
import xyz.nikitacartes.mappinglens.db.VersionRow
import xyz.nikitacartes.mappinglens.db.holds
import xyz.nikitacartes.mappinglens.db.holdsAny
import xyz.nikitacartes.mappinglens.db.versionSet
import xyz.nikitacartes.mappinglens.model.SourceSearchHit
import xyz.nikitacartes.mappinglens.model.SourceSearchLine
import xyz.nikitacartes.mappinglens.model.SourceSearchResponse

/**
 * Finds a phrase in the decompiled sources of one version or of all versions.
 *
 * Most files stay the same from one version to the next, so the full-text tables hold each distinct
 * text of a path one time, and the index knows which versions have it. The tables keep the words and
 * their positions alone. The lines come from the source text itself, for the files of one page.
 */
class SourceSearchService(private val file: IndexFile, private val sources: BytecodeService) {

    /**
     * The files that hold the words of [query] in this order, best match first. The words are
     * compared without regard to case, and whatever stands between them is ignored. The last word can be the start of a longer one, unless the query closes it
     * with another character, as in `nextInt(`.
     */
    fun search(query: String, namespace: String, version: String?, limit: Int, offset: Int): SourceSearchResponse {
        val words = words(query)
        val prefix = query.trim().last().isLetterOrDigit()
        val match = "\"${words.joinToString(" ")}\"" + if (prefix) "*" else ""
        val pattern = Regex(
            words.joinToString("$NOT_A_WORD+", prefix = "(?<!$WORD)") { Regex.escape(it) } + if (prefix) "" else "(?!$WORD)",
            RegexOption.IGNORE_CASE,
        )
        val index = file.index()
        val requested = version?.let { index.version(it) }
        // The variant of a version repeats its sources, so it counts only when it is asked for.
        val alone = index.versions.filter { it.variantOf == null }
        val asked = versionSet(if (version == null) alone else listOfNotNull(requested))
        val paths = matches(index, namespace, match)
            .groupBy { index.textPaths[it.id] }.values
            // Without a version a path has the rank of its best text, whichever version holds that one.
            .mapNotNull { texts ->
                val held = texts.filter { it.holders.holdsAny(asked) }.ifEmpty { return@mapNotNull null }
                PathMatch(index.strings[index.textPaths[texts[0].id]]!!, (if (version == null) texts else held).minOf { it.rank }, texts)
            }
            .sortedWith(compareBy({ it.rank }, { it.path }))
        return SourceSearchResponse(
            query, namespace, version, paths.size,
            paths.drop(offset).take(limit).parallelStream().map { match ->
                val held = index.versions.filter { row ->
                    (row.variantOf == null || row == requested) && match.texts.any { it.holders.holds(row.id) }
                }
                hit(match.path, namespace, version ?: held.last().versionId, held, pattern)
            }.toList(),
        )
    }

    /** A text that holds the words. A lower rank is a better match. */
    private class TextMatch(val id: Int, val rank: Double, val holders: LongArray?)

    private class PathMatch(val path: String, val rank: Double, val texts: List<TextMatch>)

    private fun matches(index: MappingIndex, namespace: String, match: String): List<TextMatch> = file.read { conn ->
        conn.prepareStatement("SELECT rowid, rank FROM ${namespace}_words WHERE ${namespace}_words MATCH ?").use { ps ->
            ps.setString(1, match)
            ps.executeQuery().use { rs ->
                buildList {
                    // A run of the indexer can add texts that this index does not know yet.
                    while (rs.next()) if (rs.getInt(1) < index.textPaths.size) {
                        add(TextMatch(rs.getInt(1), rs.getDouble(2), index.holders("sources-$namespace", rs.getInt(1))))
                    }
                }
            }
        }
    }

    private fun hit(path: String, namespace: String, readFrom: String, held: List<VersionRow>, pattern: Regex): SourceSearchHit {
        val text = sources.sourceText(readFrom, namespace, path).orEmpty()
        val starts = pattern.findAll(text).map { it.range.first }.toList()
        val lines = starts.asSequence().map { start -> (0 until start).count { text[it] == '\n' } }.distinct().take(MAX_LINES).toList()
        val textLines = if (lines.isEmpty()) emptyList() else text.lines()
        return SourceSearchHit(
            path = path,
            `class` = path.removeSuffix(".java"),
            firstVersion = held.first().versionId,
            lastVersion = held.last().versionId,
            versions = held.size,
            matches = starts.size,
            lines = lines.map { SourceSearchLine(it + 1, textLines[it].trim().take(MAX_LINE_LENGTH)) },
        )
    }

    companion object {
        /** What the FTS5 tokenizer keeps in a word, and what it splits on. */
        private const val WORD = "[\\p{L}\\p{N}]"
        private const val NOT_A_WORD = "[^\\p{L}\\p{N}]"
        private const val MAX_LINES = 5
        private const val MAX_LINE_LENGTH = 300

        /** The words of [query]. Empty when it holds no letter and no digit, and then there is nothing to search. */
        fun words(query: String): List<String> = query.split(Regex("$NOT_A_WORD+")).filter { it.isNotEmpty() }
    }
}
