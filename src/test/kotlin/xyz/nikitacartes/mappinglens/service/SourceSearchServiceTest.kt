package xyz.nikitacartes.mappinglens.service

import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.config.SearchConfig
import xyz.nikitacartes.mappinglens.config.SourcesConfig
import xyz.nikitacartes.mappinglens.db.DatabaseFactory
import xyz.nikitacartes.mappinglens.db.SourceSearchStore
import xyz.nikitacartes.mappinglens.ingestion.SourceFileInfo
import org.junit.jupiter.api.Assertions.assertTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.ThrowingSupplier
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.sql.DriverManager
import java.time.Duration
import kotlin.test.assertEquals

class SourceSearchServiceTest {

    /**
     * One file that changes in each of [VERSIONS] versions. SQLite compared each matching text with
     * each version here, 36 million pairs, and a search over 555 versions stopped the server.
     */
    @Test
    fun `a search does not compare every matching text with every version`(@TempDir tmp: Path) {
        val dbPath = tmp.resolve("mappinglens.db").toString()
        val db = DatabaseFactory.init(dbPath)
        val file = "net/minecraft/Same.java"
        SourceSearchStore.openWritable(dbPath).use { conn ->
            SourceSearchStore.add(conn, "mojmap", (1..VERSIONS).map { SourceFileInfo(file, "hash$it", "net/minecraft/Same", "int tick = $it;") })
        }
        DriverManager.getConnection("jdbc:sqlite:${dbPath.replace('\\', '/')}").use { conn ->
            conn.autoCommit = false
            conn.createStatement().use { st ->
                for (i in 1..VERSIONS) {
                    st.addBatch("INSERT INTO versions(id, version_id, release_type, indexed_at, sort_index) VALUES ($i, 'v$i', 'release', '', $i)")
                    st.addBatch("INSERT INTO source_files(version_id, mapping_type, relative_path, content_hash) VALUES ($i, 'mojmap', '$file', 'hash$i')")
                }
                st.executeBatch()
            }
            conn.commit()
        }
        val config = AppConfig(
            databasePath = dbPath,
            sources = SourcesConfig(
                yarnRepo = tmp.resolve("yarn").toString(),
                mojmapRepo = tmp.resolve("mojmap").toString(),
                intermediaryMappings = tmp.toString(),
                artifactStore = tmp.resolve("store").toString(),
            ),
            initialVersions = emptyList(),
            search = SearchConfig(maxResults = 10, defaultResults = 10),
        )

        val response = assertTimeout(Duration.ofSeconds(1), ThrowingSupplier {
            SourceSearchService(config, BytecodeService(config, db)).search("int tick", "mojmap", null, 10, 0)
        })

        val hit = response!!.results.single()
        assertEquals(listOf("v1", "v$VERSIONS", VERSIONS), listOf(hit.firstVersion, hit.lastVersion, hit.versions))
    }

    private companion object {
        const val VERSIONS = 6000
    }
}
