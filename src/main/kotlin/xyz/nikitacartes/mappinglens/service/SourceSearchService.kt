package xyz.nikitacartes.mappinglens.service

import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.db.SourceSearchStore
import xyz.nikitacartes.mappinglens.model.SourceSearchHit
import xyz.nikitacartes.mappinglens.model.SourceSearchLine
import xyz.nikitacartes.mappinglens.model.SourceSearchResponse
import java.sql.Connection
import java.sql.ResultSet

/**
 * Finds a phrase in the decompiled sources of one version or of all versions.
 *
 * [SourceSearchStore] says which files hold the phrase and in which versions. The lines come from the
 * source text itself, for the files of one page.
 */
class SourceSearchService(private val config: AppConfig, private val sources: BytecodeService) {

    /**
     * The files that hold the words of [query] in this order, best match first, or null when the
     * index has no file. The words are compared without regard to case, and whatever stands between
     * them is ignored. The last word can be the start of a longer one, unless the query closes it
     * with another character, as in `nextInt(`.
     */
    fun search(query: String, namespace: String, version: String?, limit: Int, offset: Int): SourceSearchResponse? {
        val words = words(query)
        val prefix = query.trim().last().isLetterOrDigit()
        val match = "\"${words.joinToString(" ")}\"" + if (prefix) "*" else ""
        val pattern = Regex(
            words.joinToString("$NOT_A_WORD+", prefix = "(?<!$WORD)") { Regex.escape(it) } + if (prefix) "" else "(?!$WORD)",
            RegexOption.IGNORE_CASE,
        )
        return SourceSearchStore.openReadOnly(config.databasePath)?.use { conn ->
            val versions = conn.versions()
            val requested = versions.entries.firstOrNull { it.value.id == version }?.key
            val paths = conn.matchingPaths(namespace, match, requested)
            val page = paths.drop(offset).take(limit)
            val holders = conn.versionsHolding(namespace, match, page)
            SourceSearchResponse(
                query, namespace, version, paths.size,
                page.mapNotNull { path ->
                    val held = holders[path].orEmpty()
                        .mapNotNull { rowId -> versions[rowId]?.takeIf { !it.isVariant || rowId == requested } }
                        .sortedBy { it.order }
                    // An `index` run can replace the rows of a version between the two queries.
                    if (held.isEmpty()) null else hit(path, namespace, version ?: held.last().id, held, pattern)
                },
            )
        }
    }

    private class Version(val id: String, val isVariant: Boolean, val order: Int)

    private fun hit(path: String, namespace: String, readFrom: String, held: List<Version>, pattern: Regex): SourceSearchHit {
        val text = sources.sourceText(readFrom, namespace, path).orEmpty()
        val starts = pattern.findAll(text).map { it.range.first }.toList()
        val lines = starts.map { start -> text.substring(0, start).count { it == '\n' } }.distinct().take(MAX_LINES)
        val textLines = if (lines.isEmpty()) emptyList() else text.lines()
        return SourceSearchHit(
            path = path,
            `class` = path.removeSuffix(".java"),
            firstVersion = held.first().id,
            lastVersion = held.last().id,
            versions = held.size,
            matches = starts.size,
            lines = lines.map { SourceSearchLine(it + 1, textLines[it].trim().take(MAX_LINE_LENGTH)) },
        )
    }

    private fun Connection.versions(): Map<Int, Version> {
        val out = LinkedHashMap<Int, Version>()
        rows("SELECT id, version_id, variant_of FROM main_index.versions ORDER BY sort_index IS NULL, sort_index, version_id") {
            out[it.getInt(1)] = Version(it.getString(2), it.getString(3) != null, out.size)
        }
        return out
    }

    /**
     * Every path with a matching text, best match first. `CROSS JOIN` keeps the order of the tables:
     * without it SQLite starts from the paths and asks the word index about each of them, which took
     * more than a minute.
     *
     * Without a version, a path counts when a version that is not a variant holds one of its matching
     * texts. The `+` is the one of [versionsHolding].
     */
    private fun Connection.matchingPaths(namespace: String, match: String, versionRowId: Int?): List<String> {
        val inVersion = if (versionRowId == null) "" else """
            CROSS JOIN main_index.source_files s ON s.version_id = $versionRowId AND s.mapping_type = '$namespace'
                AND s.relative_path = t.path AND s.content_hash = t.hash"""
        val held = if (versionRowId != null) "" else """
            HAVING EXISTS (
              SELECT 1 FROM main_index.source_files s
              CROSS JOIN ${namespace}_texts h ON h.path = s.relative_path AND h.hash = s.content_hash
              WHERE s.relative_path = t.path AND s.mapping_type = '$namespace'
                AND s.version_id NOT IN (SELECT id FROM main_index.versions WHERE variant_of IS NOT NULL)
                AND +h.id IN (SELECT rowid FROM ${namespace}_words WHERE ${namespace}_words MATCH ?)
            )"""
        val out = ArrayList<String>()
        rows(
            """
            SELECT t.path, MIN(w.rank) AS best
            FROM ${namespace}_words w CROSS JOIN ${namespace}_texts t ON t.id = w.rowid $inVersion
            WHERE ${namespace}_words MATCH ? GROUP BY t.path $held ORDER BY best, t.path
            """,
            *(if (versionRowId != null) arrayOf(match) else arrayOf(match, match)),
        ) { out += it.getString(1) }
        return out
    }

    /**
     * The versions, by row id, whose copy of each of [paths] matches. The `+` keeps `t.id` out of the
     * index on the path and the hash. With the index, SQLite tries every matching text for each file of
     * each version, which took 24 seconds for a common phrase over 555 versions.
     */
    private fun Connection.versionsHolding(namespace: String, match: String, paths: List<String>): Map<String, List<Int>> {
        val out = HashMap<String, MutableList<Int>>()
        rows(
            """
            SELECT s.relative_path, s.version_id
            FROM main_index.source_files s
            CROSS JOIN ${namespace}_texts t ON t.path = s.relative_path AND t.hash = s.content_hash
            WHERE s.relative_path IN (${paths.joinToString { "?" }}) AND s.mapping_type = '$namespace'
              AND +t.id IN (SELECT rowid FROM ${namespace}_words WHERE ${namespace}_words MATCH ?)
            """,
            *paths.toTypedArray(), match,
        ) { out.getOrPut(it.getString(1)) { ArrayList() } += it.getInt(2) }
        return out
    }

    private fun Connection.rows(sql: String, vararg params: String, read: (ResultSet) -> Unit) =
        prepareStatement(sql).use { ps ->
            params.forEachIndexed { i, p -> ps.setString(i + 1, p) }
            ps.executeQuery().use { rs -> while (rs.next()) read(rs) }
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
