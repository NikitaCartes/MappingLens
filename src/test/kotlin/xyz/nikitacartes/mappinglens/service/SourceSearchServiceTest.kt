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
        val service = service(tmp, VERSIONS)

        val response = assertTimeout(Duration.ofSeconds(1), ThrowingSupplier {
            service.search("int tick", "mojmap", null, 10, 0)
        })

        val hit = response!!.results.single()
        assertEquals(listOf("v1", "v$VERSIONS", VERSIONS), listOf(hit.firstVersion, hit.lastVersion, hit.versions))
    }

    @Test
    fun `the total counts the files that the search lists`(@TempDir tmp: Path) {
        val service = service(tmp, 3)
        fun search(version: String?) = service.search("int tick", "mojmap", version, 10, 0)!!.let { r -> r.totalFiles to r.results.map { it.path } }

        // The variant alone holds `OnlyVariant`, and no version holds `Gone`.
        assertEquals(1 to listOf("Same.java"), search(null))
        assertEquals(1 to listOf("OnlyVariant.java"), search("variant"))
    }

    /** `Same.java` has another text in each of [versions] versions. */
    private fun service(tmp: Path, versions: Int): SourceSearchService {
        val dbPath = tmp.resolve("mappinglens.db").toString()
        val db = DatabaseFactory.init(dbPath)
        SourceSearchStore.openWritable(dbPath).use { conn ->
            val texts = (1..versions).map { "Same" to "hash$it" } + ("OnlyVariant" to "hash") + ("Gone" to "hash")
            SourceSearchStore.add(conn, "mojmap", texts.map { (name, hash) -> SourceFileInfo("$name.java", hash, name, "int tick = 1;") })
        }
        DriverManager.getConnection("jdbc:sqlite:${dbPath.replace('\\', '/')}").use { conn ->
            conn.autoCommit = false
            conn.createStatement().use { st ->
                for (i in 1..versions) {
                    st.addBatch("INSERT INTO versions(id, version_id, release_type, indexed_at, sort_index) VALUES ($i, 'v$i', 'release', '', $i)")
                    st.addBatch("INSERT INTO source_files(version_id, mapping_type, relative_path, content_hash) VALUES ($i, 'mojmap', 'Same.java', 'hash$i')")
                }
                val variant = versions + 1
                st.addBatch("INSERT INTO versions(id, version_id, release_type, indexed_at, sort_index, variant_of) VALUES ($variant, 'variant', 'release', '', $variant, 'v1')")
                st.addBatch("INSERT INTO source_files(version_id, mapping_type, relative_path, content_hash) VALUES ($variant, 'mojmap', 'OnlyVariant.java', 'hash')")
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
        return SourceSearchService(config, BytecodeService(config, db))
    }

    private companion object {
        const val VERSIONS = 6000
    }
}
