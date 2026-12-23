package xyz.nikitacartes.mappinglens.db

import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.ingestion.SourceFileInfo
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.sql.Connection
import java.sql.DriverManager

/**
 * The full-text index of the decompiled sources, in a file of its own beside the main index.
 *
 * Most files stay the same from one version to the next, so the unit is a distinct text of a path and
 * not a file of a version. The `source_files` table of the main index already records which version
 * holds which text, by path and content hash, and a search reads the versions there.
 *
 * The FTS5 tables are contentless: they keep the words and their positions, and the text itself is
 * read from the decompiled jar that the server shows sources from. There is one table for each
 * namespace, because a search always names one.
 */
object SourceSearchStore {

    /** `mappinglens.db` gives `mappinglens-sources.db`. */
    fun path(databasePath: String): Path {
        val main = Paths.get(databasePath).toAbsolutePath()
        return main.resolveSibling(main.fileName.toString().removeSuffix(".db") + "-sources.db")
    }

    /**
     * Opens the file for reading, with the main index attached as `main_index`, or returns null when
     * there is no file. The caller closes it.
     */
    fun openReadOnly(databasePath: String): Connection? {
        val file = path(databasePath)
        if (!Files.exists(file)) return null
        return DriverManager.getConnection(jdbcUrl(file)).apply {
            prepareStatement("ATTACH DATABASE ? AS main_index").use { ps ->
                ps.setString(1, Paths.get(databasePath).toAbsolutePath().toString())
                ps.execute()
            }
            createStatement().use { st ->
                st.execute("PRAGMA query_only=ON;")
                st.execute("PRAGMA mmap_size=2147483648;")   // 2 GiB
                st.execute("PRAGMA temp_store=MEMORY;")
                st.execute("PRAGMA busy_timeout=3000;")
            }
        }
    }

    /** Opens the file for the indexer, creating it and its tables when they are not there yet. */
    fun openWritable(databasePath: String): Connection {
        val file = path(databasePath)
        file.parent?.let { Files.createDirectories(it) }
        return DriverManager.getConnection(jdbcUrl(file)).apply {
            createStatement().use { st ->
                st.execute("PRAGMA journal_mode=WAL;")
                st.execute("PRAGMA synchronous=NORMAL;")
                st.execute("PRAGMA cache_size=-65536;")       // 64 MiB
                st.execute("PRAGMA temp_store=MEMORY;")
                for (ns in AppConfig.ALL_MAPPINGS) {
                    st.execute("CREATE TABLE IF NOT EXISTS ${ns}_texts(id INTEGER PRIMARY KEY, path TEXT, hash TEXT, UNIQUE(path, hash));")
                    st.execute("CREATE VIRTUAL TABLE IF NOT EXISTS ${ns}_words USING fts5(text, content='');")
                }
            }
            autoCommit = false
        }
    }

    /**
     * Adds the [files] of one version whose text is new, and commits.
     *
     * ponytail: a text that no version holds any more stays in the index. A search joins it with
     * `source_files` and drops it, so the only cost is the space.
     */
    fun add(conn: Connection, namespace: String, files: List<SourceFileInfo>) {
        conn.prepareStatement("INSERT OR IGNORE INTO ${namespace}_texts(path, hash) VALUES (?, ?) RETURNING id").use { insert ->
            conn.prepareStatement("INSERT INTO ${namespace}_words(rowid, text) VALUES (?, ?)").use { words ->
                for (file in files) {
                    insert.setString(1, file.relativePath)
                    insert.setString(2, file.contentHash)
                    val id = insert.executeQuery().use { if (it.next()) it.getLong(1) else null } ?: continue
                    words.setLong(1, id)
                    words.setString(2, file.text)
                    words.executeUpdate()
                }
            }
        }
        conn.commit()
    }

    private fun jdbcUrl(file: Path) = "jdbc:sqlite:${file.toString().replace('\\', '/')}"
}
