package xyz.nikitacartes.mappinglens.service

import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.db.ResourceFiles
import xyz.nikitacartes.mappinglens.db.ResourceIndex
import xyz.nikitacartes.mappinglens.ingestion.ResourceRepository
import xyz.nikitacartes.mappinglens.model.*
import java.nio.file.Files
import java.nio.file.Paths
import java.nio.file.attribute.FileTime
import java.sql.Connection
import java.sql.ResultSet

/**
 * Reads the resource index and the mcmeta clone.
 *
 * The versions and the files are in memory. A search opens a connection of its own, because a server
 * that keeps the file open stops the indexer from replacing it on Windows. The index holds no file
 * content, so every byte the caller asks for comes from `git cat-file`.
 */
class ResourceService(private val appConfig: AppConfig) {

    private val repo = ResourceRepository(Paths.get(appConfig.resources.repo.ifBlank { "." }))

    /** False when no mcmeta clone is configured or the resource index was never built. */
    val available: Boolean
        get() = appConfig.resources.repo.isNotBlank() && ResourceIndex.exists(appConfig.databasePath)

    private var loaded: Pair<FileTime, ResourceFiles>? = null

    /** The files of the index, read again when the indexer has replaced it. Null when it is gone. */
    @Synchronized
    private fun files(): ResourceFiles? {
        val index = ResourceIndex.path(appConfig.databasePath)
        if (!Files.exists(index)) return null
        val time = Files.getLastModifiedTime(index)
        loaded?.let { (at, files) -> if (at == time) return files }
        return ResourceIndex.openReadOnly(appConfig.databasePath)?.use { ResourceFiles(it) }?.also { loaded = time to it }
    }

    fun versions(): ResourceVersionListResponse? = files()?.let { ResourceVersionListResponse(it.versions) }

    /** One directory level of [branch] at [version], or null when the version is unknown. */
    fun tree(version: String, branch: String, path: String): ResourceTreeResponse? {
        val index = files() ?: return null
        val ord = index.ordOf(version) ?: return null
        val prefix = normalizeDir(path)
        val dirs = sortedSetOf<String>()
        val files = mutableListOf<ResourceEntry>()
        for (file in index.under(branch, prefix)) {
            val blob = file.at(ord) ?: continue
            val rest = file.path.removePrefix(prefix)
            val slash = rest.indexOf('/')
            if (slash >= 0) {
                dirs += rest.substring(0, slash)
            } else {
                files += ResourceEntry(rest, file.path, false, blob.size, blob.sha)
            }
        }
        return ResourceTreeResponse(
            version = version,
            branch = branch,
            path = prefix.removeSuffix("/"),
            entries = dirs.map { ResourceEntry(it, prefix + it, true) } + files.sortedBy { it.name },
        )
    }

    /** The blob id and bytes of one file, or null when it is absent at that version. */
    fun file(version: String, branch: String, path: String): Pair<String, ByteArray>? {
        val index = files() ?: return null
        val sha = index.file(branch, path)?.at(index.ordOf(version) ?: return null)?.sha ?: return null
        return repo.read(sha)?.let { sha to it }
    }

    /** Every path of [branch] that differs between the two versions, under [path]. */
    fun diff(from: String, to: String, branch: String, path: String): ResourceDiffResponse? {
        val index = files() ?: return null
        val fromOrd = index.ordOf(from) ?: return null
        val toOrd = index.ordOf(to) ?: return null
        val changes = index.under(branch, normalizeDir(path)).mapNotNull { file ->
            val a = file.at(fromOrd)?.sha
            val b = file.at(toOrd)?.sha
            when {
                a == b -> null
                a == null -> ResourceChange(file.path, "added", null, b)
                b == null -> ResourceChange(file.path, "removed", a, null)
                else -> ResourceChange(file.path, "modified", a, b)
            }
        }.toList()
        return ResourceDiffResponse(from, to, branch, changes)
    }

    /** The version ranges over which one path held each of its contents, oldest first. */
    fun history(branch: String, path: String): ResourceHistoryResponse? {
        val index = files() ?: return null
        val file = index.file(branch, path) ?: return null
        val entries = file.runs.map {
            ResourceHistoryEntry(index.names[it.from].orEmpty(), index.names[it.to].orEmpty(), it.blob.sha, it.blob.size)
        }
        return ResourceHistoryResponse(branch, path, entries)
    }

    /**
     * Full-text search over the file contents or over the translations.
     *
     * A content hit names the blob that matched, so one row is reported for each path and version
     * range that held it. A translation hit names the key, the language file and the range.
     * Returns null for a [version] without resource data.
     */
    fun search(query: String, type: String, version: String?, limit: Int): ResourceSearchResponse? {
        val index = files() ?: return null
        val ord = version?.let { index.ordOf(it) ?: return null }
        val match = ftsQuery(query)
        val results = ResourceIndex.openReadOnly(appConfig.databasePath)?.use { conn ->
            if (type == "translation") {
                searchTranslations(conn, match, ord, limit, index.names)
            } else {
                searchContent(conn, match, ord, limit, index.names)
            }
        } ?: return null
        return ResourceSearchResponse(query, type, results.size, results)
    }

    /**
     * The version filter belongs inside the ranked subquery, and not after it.
     *
     * A term that a version holds in 145 files is held by many more blobs over the whole version
     * line, and the newest blob of a file is not the highest ranked one. A `LIMIT` taken before the
     * filter therefore reports what is left of the top 50 matches, which for `copper_golem` at the
     * newest version was 31 rows of 145, and 0 rows at a limit of 3. `EXISTS` costs nothing here,
     * because `ORDER BY rank` already reads every match.
     */
    private fun searchContent(
        conn: Connection,
        query: String,
        ord: Int?,
        limit: Int,
        names: Map<Int, String>,
    ): List<ResourceHit> {
        val hits = mutableListOf<ResourceHit>()
        val at = ord ?: -1
        conn.query(
            """
            SELECT p.branch, p.path, r.from_ord, r.to_ord, b.sha
            FROM (
                SELECT rowid FROM content_fts f
                WHERE content_fts MATCH ?
                  AND (? < 0 OR EXISTS (
                      SELECT 1 FROM runs v
                      WHERE v.blob_id = f.rowid AND v.from_ord <= ? AND v.to_ord >= ?))
                ORDER BY rank LIMIT ?
            ) m
            JOIN runs r ON r.blob_id = m.rowid
            JOIN paths p ON p.path_id = r.path_id
            JOIN blobs b ON b.blob_id = m.rowid
            WHERE (? < 0 OR (r.from_ord <= ? AND r.to_ord >= ?))
            LIMIT ?
            """.trimIndent(),
            query, at, at, at, limit, at, at, at, limit,
        ) { rs ->
            hits += ResourceHit(
                branch = rs.getString(1),
                path = rs.getString(2),
                fromVersion = names[rs.getInt(3)].orEmpty(),
                toVersion = names[rs.getInt(4)].orEmpty(),
                sha = rs.getString(5),
            )
        }
        return hits
    }

    /** The version filter sits inside the ranked subquery, for the reason [searchContent] gives. */
    private fun searchTranslations(
        conn: Connection,
        query: String,
        ord: Int?,
        limit: Int,
        names: Map<Int, String>,
    ): List<ResourceHit> {
        val hits = mutableListOf<ResourceHit>()
        val at = ord ?: -1
        conn.query(
            """
            SELECT p.branch, p.path, t.from_ord, t.to_ord, k.key, t.value
            FROM (
                SELECT rowid FROM translations_fts f
                WHERE translations_fts MATCH ?
                  AND (? < 0 OR EXISTS (
                      SELECT 1 FROM translations v
                      WHERE v.tr_id = f.rowid AND v.from_ord <= ? AND v.to_ord >= ?))
                ORDER BY rank LIMIT ?
            ) m
            JOIN translations t ON t.tr_id = m.rowid
            JOIN tr_keys k ON k.key_id = t.key_id
            JOIN paths p ON p.path_id = t.path_id
            WHERE (? < 0 OR (t.from_ord <= ? AND t.to_ord >= ?))
            LIMIT ?
            """.trimIndent(),
            query, at, at, at, limit, at, at, at, limit,
        ) { rs ->
            hits += ResourceHit(
                branch = rs.getString(1),
                path = rs.getString(2),
                fromVersion = names[rs.getInt(3)].orEmpty(),
                toVersion = names[rs.getInt(4)].orEmpty(),
                key = rs.getString(5),
                value = rs.getString(6),
            )
        }
        return hits
    }

    /** Runs [statement] with [params] bound in order and hands every row to [row]. */
    private fun Connection.query(statement: String, vararg params: Any?, row: (ResultSet) -> Unit) {
        prepareStatement(statement).use { ps ->
            params.forEachIndexed { i, value ->
                when (value) {
                    is Int -> ps.setInt(i + 1, value)
                    else -> ps.setString(i + 1, value?.toString())
                }
            }
            ps.executeQuery().use { rs -> while (rs.next()) row(rs) }
        }
    }

    companion object {
        /** `""` and `"assets"` both mean a directory, and the paths under it start with the trailing slash. */
        fun normalizeDir(path: String): String {
            val clean = path.trim().trim('/')
            return if (clean.isEmpty()) "" else "$clean/"
        }

        /**
         * Turns what the reader typed into an FTS5 expression.
         *
         * FTS5 reads `:` as a column filter and `-` as a negation, and a resource query is full of
         * both: `minecraft:copper_golem` is a query, not a syntax error. Each term is therefore
         * quoted as a phrase. Several terms still mean "every one of them", which is the FTS5 default.
         */
        fun ftsQuery(raw: String): String = raw.split(' ', '\t', '\n')
            .filter { it.isNotBlank() }
            .joinToString(" ") { "\"" + it.replace("\"", "\"\"") + "\"" }

        /** Content type for a resource file, so the browser can put it in an img or audio element. */
        fun contentType(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "ogg" -> "audio/ogg"
            "json", "mcmeta" -> "application/json"
            "txt", "snbt", "fsh", "vsh", "glsl" -> "text/plain; charset=utf-8"
            else -> "application/octet-stream"
        }
    }
}
