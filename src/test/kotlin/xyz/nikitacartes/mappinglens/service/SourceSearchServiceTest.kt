package xyz.nikitacartes.mappinglens.service

import xyz.nikitacartes.mappinglens.db.IndexWriter
import xyz.nikitacartes.mappinglens.Fixtures
import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.config.SearchConfig
import xyz.nikitacartes.mappinglens.config.SourcesConfig
import org.junit.jupiter.api.Assertions.assertTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.ThrowingSupplier
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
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

        val hit = response.results.single()
        assertEquals(listOf("v1", "v$VERSIONS", VERSIONS), listOf(hit.firstVersion, hit.lastVersion, hit.versions))
    }

    @Test
    fun `the total counts the files that the search lists`(@TempDir tmp: Path) {
        val service = service(tmp, 3)
        fun search(version: String?) = service.search("int tick", "mojmap", version, 10, 0).let { r -> r.totalFiles to r.results.map { it.path } }

        // The variant alone holds `OnlyVariant`, and no version holds `Gone`.
        assertEquals(1 to listOf("Same.java"), search(null))
        assertEquals(1 to listOf("OnlyVariant.java"), search("variant"))
    }

    /** `Same.java` has another text in each of [versions] versions. */
    private fun service(tmp: Path, versions: Int): SourceSearchService {
        val dbPath = tmp.resolve("mappinglens.db").toString()
        val db = Fixtures.openDb(dbPath)
        fun text(name: String, comment: Int) = Fixtures.source("$name.java", "int tick = 1; // $comment")
        // A version that is replaced leaves its text behind, and then no version holds `Gone`.
        Fixtures.write(db, Fixtures.version("v1"), emptyList(), mapOf("mojmap" to listOf(text("Gone", 0))))
        IndexWriter(dbPath).use { writer ->
            for (i in 1..versions) writer.writeVersion(Fixtures.version("v$i", sort = i), emptyList(), mapOf("mojmap" to listOf(text("Same", i))))
            writer.writeVersion(
                Fixtures.version("variant", sort = versions + 1, variantOf = "v1"), emptyList(), mapOf("mojmap" to listOf(text("OnlyVariant", 0))),
            )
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
        return SourceSearchService(db, BytecodeService(config, db))
    }

    private companion object {
        const val VERSIONS = 6000
    }
}
