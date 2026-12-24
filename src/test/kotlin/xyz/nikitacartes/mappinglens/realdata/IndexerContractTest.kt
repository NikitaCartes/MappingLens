package xyz.nikitacartes.mappinglens.realdata

import xyz.nikitacartes.mappinglens.Fixtures
import xyz.nikitacartes.mappinglens.RealDataTestConfig
import xyz.nikitacartes.mappinglens.ingestion.CorrespondenceResolver
import xyz.nikitacartes.mappinglens.ingestion.IngestPipeline
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class IndexerContractTest {

    @BeforeEach
    fun requireRealData() = RealDataTestConfig.assumeAvailable()

    @Test
    fun `index persists presence sortIndex releaseTime and is idempotent`(@TempDir tmp: Path) {
        val dbPath = tmp.resolve("idx.db")
        val db = Fixtures.openDb(dbPath.toString())
        val config = RealDataTestConfig.appConfig(dbPath, initialVersions = listOf(RealDataTestConfig.V_1_21))

        IngestPipeline(config).run()

        fun names() = db.index().names(RealDataTestConfig.V_1_21)!!
        val version = names().version
        assertNotNull(version.sortIndex, "sortIndex should be assigned from semver order")
        assertEquals("release", version.releaseType, "release type from mc-meta")
        assertNotNull(version.releaseTime, "releaseTime should be populated from mc-meta")

        // Block exists on both the yarn and mojmap side.
        assertEquals(CorrespondenceResolver.PRESENCE_BOTH, names().classNamed("yarn", "net/minecraft/block/Block")?.presence)

        val classCountAfterFirst = names().size
        IngestPipeline(config).run() // re-run
        assertEquals(classCountAfterFirst, names().size, "re-indexing must be idempotent")
    }
}
