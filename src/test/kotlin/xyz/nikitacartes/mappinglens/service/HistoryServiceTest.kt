package xyz.nikitacartes.mappinglens.service

import xyz.nikitacartes.mappinglens.db.JarContents
import xyz.nikitacartes.mappinglens.db.IndexFile
import xyz.nikitacartes.mappinglens.Fixtures
import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.config.SearchConfig
import xyz.nikitacartes.mappinglens.config.SourcesConfig
import xyz.nikitacartes.mappinglens.model.HistoryResponse
import xyz.nikitacartes.mappinglens.routes.historyRoutes
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation as ServerContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Opcodes.ACC_PUBLIC
import org.objectweb.asm.Opcodes.V1_8
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarOutputStream
import java.util.zip.ZipEntry
import kotlin.test.assertEquals

class HistoryServiceTest {

    // Mirrors the real ZombifiedPiglin case: a class that moved package in mojmap, with an
    // unobfuscated version (no yarn, so no intermediary) sitting between the old and the new name.
    private val oldName = "net/minecraft/world/entity/monster/Piglin"
    private val movedName = "net/minecraft/world/entity/monster/zombie/Piglin"
    private val piglinYarn = "net/minecraft/entity/mob/PiglinEntity"
    private val piglinIntermediary = "net/minecraft/class_5000"
    private val pathNode = "net/minecraft/world/level/pathfinder/Node"
    private val unrelatedNode = "net/minecraft/util/filefix/virtualfilesystem/Node"
    private val bornAs = "net/minecraft/world/waypoints/TrackedWaypoint"
    private val renamedTo = "net/minecraft/world/waypoints/Waypoint"

    private fun piglin(mojmap: String, yarn: Boolean) =
        Fixtures.cls(mojmap, if (yarn) piglinIntermediary else null, if (yarn) piglinYarn else null)

    private fun plain(id: String) = Fixtures.version(id, yarn = false, intermediary = false)

    private fun seedFourVersions(tmp: Path): IndexFile {
        val db = Fixtures.newDb(tmp)
        Fixtures.seed_1_21(db, more = listOf(piglin(oldName, yarn = true)))
        // Two unrelated classes sharing a simple name, both alive in the newest version.
        Fixtures.seed_1_21_1(db, more = listOf(piglin(oldName, yarn = true), Fixtures.cls(pathNode, "net/minecraft/class_9")))
        Fixtures.write(
            db,
            // Newest holder of the old name, and the one with no intermediary to be followed by. A class
            // born after the last mapped version and renamed there has no intermediary on either side,
            // and the simple name changes, so the two rows share nothing.
            plain("1.21.1_unobfuscated") to listOf(piglin(oldName, yarn = false), Fixtures.cls(pathNode), Fixtures.cls(bornAs)),
            // The move happens after the last mapped version, so the moved name exists only where
            // there is no intermediary at all, as in the unobfuscated releases of Mojang.
            plain("1.21.2") to
                listOf(piglin(movedName, yarn = false), Fixtures.cls(pathNode), Fixtures.cls(unrelatedNode), Fixtures.cls(renamedTo)),
        )
        return db
    }

    private val levelName = "net/minecraft/world/level/Level"
    private val serverLevelName = "net/minecraft/server/level/ServerLevel"

    /** Two versions where `Level` declares `getRespawnData` and `ServerLevel` only inherits it. */
    private fun seedInheritance(tmp: Path): HistoryService {
        val config = jarWith(tmp, "1.21.1", header(levelName, "java/lang/Object"), header(serverLevelName, levelName))
        val classes = listOf(
            Fixtures.cls(levelName, methods = listOf(Fixtures.member("getRespawnData", "()V"))), Fixtures.cls(serverLevelName),
        )
        val db = Fixtures.newDb(tmp)
        Fixtures.write(db, plain("1.21") to classes, plain("1.21.1") to classes)
        return HistoryService(db, JarContents(config, db))
    }

    /** For a history that needs no declarations. */
    private fun service(db: IndexFile, tmp: Path) = HistoryService(db, Fixtures.jars(jarWith(tmp, "none")))

    private fun header(name: String, superName: String): ByteArray {
        val cw = ClassWriter(0)
        cw.visit(V1_8, ACC_PUBLIC, name, null, superName, null)
        cw.visitEnd()
        return cw.toByteArray()
    }

    private fun jarWith(tmp: Path, version: String, vararg classes: ByteArray): AppConfig {
        val store = Files.createDirectories(tmp.resolve("artifact-store/remapped-mc/$version"))
        JarOutputStream(Files.newOutputStream(store.resolve("merged-remapped-map_mojmap-test.jar"))).use { jar ->
            for (bytes in classes) {
                jar.putNextEntry(ZipEntry(org.objectweb.asm.ClassReader(bytes).className + ".class"))
                jar.write(bytes)
                jar.closeEntry()
            }
        }
        return AppConfig(
            databasePath = tmp.resolve("db.sqlite").toString(),
            sources = SourcesConfig(
                yarnRepo = tmp.toString(),
                mojmapRepo = tmp.toString(),
                intermediaryMappings = tmp.toString(),
                artifactStore = tmp.resolve("artifact-store").toString(),
            ),
            initialVersions = emptyList(),
            search = SearchConfig(maxResults = 100, defaultResults = 20),
        )
    }

    @Test
    fun `an inherited member names the supertype that declares it`(@TempDir tmp: Path) {
        val entry = seedInheritance(tmp)
            .history(listOf("$serverLevelName:getRespawnData"), "mojmap", null, null)!!.results.single()

        assertEquals("method", entry.type)
        val span = entry.spans.single()
        assertEquals(listOf(false, "inherited", levelName, serverLevelName, 2),
            listOf(span.present, span.reason, span.declaredIn, span.owner, span.versions))
    }

    @Test
    fun `a member nothing declares is absent over the range, not an empty history`(@TempDir tmp: Path) {
        val entry = seedInheritance(tmp)
            .history(listOf("$serverLevelName:noSuchThing"), "mojmap", null, null)!!.results.single()

        assertEquals("unknown", entry.type)
        val span = entry.spans.single()
        assertEquals(listOf(false, serverLevelName, null, 2), listOf(span.present, span.owner, span.reason, span.versions))
    }

    @Test
    fun `class history follows a package move and collapses unchanged runs`(@TempDir tmp: Path) {
        val service = service(seedFourVersions(tmp), tmp)

        val entry = service.history(listOf(oldName), "mojmap", null, null)!!.results.single()
        assertEquals("class", entry.type)
        assertEquals(listOf(true, true, true), entry.spans.map { it.present })
        val (before, unobfuscated, moved) = entry.spans
        assertEquals(listOf("1.21", "1.21.1", 2), listOf(before.from, before.to, before.versions))
        assertEquals(oldName, before.mojmap)
        // The version with no intermediary answers alike but has no yarn name, so it stands alone.
        assertEquals(listOf("1.21.1_unobfuscated", null), listOf(unobfuscated.from, unobfuscated.yarn))
        assertEquals(listOf("1.21.2", movedName, null), listOf(moved.from, moved.mojmap, moved.yarn))

        // The moved name answers the same, although it exists only where there is no intermediary:
        // the class is found again in the newest mapped version before it, which re-anchors the rest.
        val fromNewName = service.history(listOf(movedName), "mojmap", null, null)!!.results.single()
        assertEquals(entry.spans, fromNewName.spans)
        assertEquals(piglinIntermediary, fromNewName.spans.first().intermediary)

        // A class new in the last version is not linked to an older one just because they share a
        // simple name — the older one is still there next to it, so they are different classes.
        val unrelated = service.history(listOf(unrelatedNode), "mojmap", null, null)!!.results.single()
        assertEquals(listOf(false, true), unrelated.spans.map { it.present })
        assertEquals("1.21.2", unrelated.spans.last().from)

        // A rename with no intermediary on either side splits the history in two: each name answers
        // only for the versions that spell it that way.
        val born = service.history(listOf(bornAs), "mojmap", null, null)!!.results.single()
        assertEquals(listOf(false, true, false), born.spans.map { it.present })
        assertEquals(listOf("1.21.1_unobfuscated", "1.21.2"), listOf(born.spans[1].from, born.spans[2].from))
        val renamed = service.history(listOf(renamedTo), "mojmap", null, null)!!.results.single()
        assertEquals(listOf(false, true), renamed.spans.map { it.present })
        assertEquals("1.21.2", renamed.spans.last().from)

        // A class that only exists in one version reads as absent / present / absent.
        val added = service.history(listOf(Fixtures.onlyIn1_21_1.mojmap), "mojmap", null, null)!!.results.single()
        assertEquals(listOf(false, true, false), added.spans.map { it.present })
        assertEquals(listOf("1.21", "1.21.1", "1.21.1_unobfuscated"), added.spans.map { it.from })
    }

    @Test
    fun `intermediary on the unobfuscated versions follows a rename in both namespaces`(@TempDir tmp: Path) {
        // What the separate unobfuscated-intermediary source buys: `Gui` -> `Hud` is a rename, not a
        // move, so the simple name cannot bridge it — only the shared intermediary can.
        val intermediary = "net/minecraft/class_329"
        val gui = "net/minecraft/client/gui/Gui"
        val hud = "net/minecraft/client/gui/Hud"
        val inGameHud = "net/minecraft/client/gui/hud/InGameHud"
        val db = Fixtures.newDb(tmp)
        Fixtures.write(
            db,
            Fixtures.version("1.21.11") to listOf(Fixtures.cls(gui, intermediary, inGameHud)),
            Fixtures.version("26.1", yarn = false) to listOf(Fixtures.cls(gui, intermediary)),
            Fixtures.version("26.2", yarn = false) to listOf(Fixtures.cls(hud, intermediary)),
        )
        val service = service(db, tmp)

        for (query in listOf(gui, hud)) {
            val entry = service.history(listOf(query), "mojmap", null, null)!!.results.single()
            assertEquals(listOf(true, true, true), entry.spans.map { it.present })
            assertEquals(listOf(gui, gui, hud), entry.spans.map { it.mojmap })
        }

        // The yarn name exists only on the mapped version, and still answers for all three.
        val byYarn = service.history(listOf(inGameHud), "yarn", null, null)!!.results.single()
        assertEquals(listOf("1.21.11", "26.1", "26.2"), byYarn.spans.map { it.from })
        assertEquals(listOf(inGameHud, null, null), byYarn.spans.map { it.yarn })
        assertEquals(hud, byYarn.spans.last().mojmap)
    }

    @Test
    fun `member history follows a rename and reports intermediary descriptors`(@TempDir tmp: Path) {
        val db = Fixtures.newDb(tmp)
        Fixtures.seed_1_21(db)
        Fixtures.seed_1_21_1(db)
        val service = service(db, tmp)
        val owner = Fixtures.block_1_21_1.yarn

        val entry = service.history(listOf("$owner:${Fixtures.getDefaultState.yarn}"), "yarn", null, null)!!.results.single()
        assertEquals("method", entry.type)
        assertEquals(listOf("getDefaultStateOld", "getDefaultState"), entry.spans.map { it.members.single().yarn })
        assertEquals(
            Fixtures.getDefaultState.intermediaryDesc,
            entry.spans.last().members.single().intermediaryDescriptor,
        )
        assertEquals(owner, entry.spans.last().owner)

        // Querying the name from the older version anchors the same history.
        val fromOldName = service.history(listOf("$owner:getDefaultStateOld"), "yarn", null, null)!!.results.single()
        assertEquals(entry.spans, fromOldName.spans)

        // A name that is not a method falls through to the field table.
        val field = service.history(
            listOf("${Fixtures.block_1_21_1.mojmap}:${Fixtures.stateIds.mojmap}"), "mojmap", null, null,
        )!!.results.single()
        assertEquals("field", field.type)
        assertEquals(1, field.spans.size)
        assertEquals(Fixtures.stateIds.intermediary, field.spans.single().members.single().intermediary)
    }

    @Test
    fun `unknown class answers absent over the range`(@TempDir tmp: Path) {
        val db = Fixtures.newDb(tmp)
        Fixtures.seed_1_21(db)
        Fixtures.seed_1_21_1(db)
        val service = service(db, tmp)

        val entry = service.history(listOf("net/minecraft/Nope"), "mojmap", null, null)!!.results.single()
        assertEquals("unknown", entry.type)
        val span = entry.spans.single()
        assertEquals(listOf(false, "1.21", "1.21.1", 2), listOf(span.present, span.from, span.to, span.versions))

        val ranged = service.history(listOf("net/minecraft/Nope"), "mojmap", "1.21.1", "1.21.1")!!.results.single()
        assertEquals("unknown", ranged.type)
        assertEquals(listOf("1.21.1", "1.21.1", 1), listOf(ranged.spans.single().from, ranged.spans.single().to, ranged.spans.single().versions))
    }

    @Test
    fun `yarn placeholders do not split a span`(@TempDir tmp: Path) {
        val db = Fixtures.newDb(tmp)
        for ((version, yarn) in listOf("1.21" to "method_1", "1.21.1" to "method_2")) {
            val method = Fixtures.member("doThing", "()V", "method_100", "()V", yarn)
            Fixtures.write(db, Fixtures.version(version) to listOf(Fixtures.cls("net/minecraft/Foo", "net/minecraft/class_1", methods = listOf(method))))
        }
        val entry = service(db, tmp)
            .history(listOf("net/minecraft/Foo:doThing"), "mojmap", null, null)!!.results.single()
        assertEquals("method", entry.type)
        assertEquals(1, entry.spans.size)
        assertEquals(null, entry.spans.single().members.single().yarn)
        assertEquals("method_100", entry.spans.single().members.single().intermediary)
    }

    @Test
    fun `slash-separated inner class falls back to dollar`(@TempDir tmp: Path) {
        val db = Fixtures.newDb(tmp)
        Fixtures.write(db, Fixtures.version("1.21") to listOf(Fixtures.cls("net/minecraft/Outer\$Inner", "net/minecraft/class_2")))
        val service = service(db, tmp)
        for (q in listOf("net/minecraft/Outer/Inner", "net.minecraft.Outer.Inner")) {
            val entry = service.history(listOf(q), "mojmap", null, null)!!.results.single()
            assertEquals("class", entry.type)
            assertEquals(true, entry.spans.single().present)
            assertEquals("net/minecraft/Outer\$Inner", entry.spans.single().mojmap)
        }
    }

    @Test
    fun `signature change breaks span without intermediary descriptor and reports mojmap descriptor`(@TempDir tmp: Path) {
        val db = Fixtures.newDb(tmp)
        for ((version, desc) in listOf("1.21" to "()V", "1.21.1" to "(I)V")) {
            val method = Fixtures.member("doOther", desc, "method_200", yarn = "doOther")
            Fixtures.write(db, Fixtures.version(version) to listOf(Fixtures.cls("net/minecraft/Bar", "net/minecraft/class_3", methods = listOf(method))))
        }
        val entry = service(db, tmp)
            .history(listOf("net/minecraft/Bar:doOther"), "mojmap", null, null)!!.results.single()
        assertEquals("method", entry.type)
        assertEquals(2, entry.spans.size)
        assertEquals(listOf(null, null), entry.spans.map { it.members.single().intermediaryDescriptor })
        assertEquals(listOf("()V", "(I)V"), entry.spans.map { it.members.single().mojmapDescriptor })
    }

    @Test
    fun `history route batches queries, honours a version range and rejects bad input`(@TempDir tmp: Path) = testApplication {
        val service = service(seedFourVersions(tmp), tmp)
        application {
            install(ServerContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            routing { historyRoutes(service) }
        }
        val client = createClient { install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) } }

        // Several keys in one request, answered in the order given and echoed verbatim.
        val dotted = oldName.replace('/', '.')
        val batch = client.get("/api/v1/history?q=$dotted&q=net/minecraft/Nope").body<HistoryResponse>()
        assertEquals(listOf(dotted, "net/minecraft/Nope"), batch.results.map { it.query })
        assertEquals(listOf("class", "unknown"), batch.results.map { it.type })
        assertEquals(movedName, batch.results.first().spans.last().mojmap)

        val ranged = client.get("/api/v1/history?q=$oldName&from=1.21.1&to=1.21.1").body<HistoryResponse>()
        assertEquals(listOf("1.21.1" to "1.21.1"), ranged.results.single().spans.map { it.from to it.to })

        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/history?q=a&from=0.0.1").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/history").status)
        assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/history?q=a&namespace=obfuscated").status)
    }
}
