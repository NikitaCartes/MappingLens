package xyz.nikitacartes.mappinglens

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.CleanupMode
import org.junit.jupiter.api.io.TempDir
import xyz.nikitacartes.mappinglens.SyntheticStore.Companion.NEW
import xyz.nikitacartes.mappinglens.SyntheticStore.Companion.OLD
import xyz.nikitacartes.mappinglens.SyntheticStore.Companion.SNAPSHOT
import xyz.nikitacartes.mappinglens.SyntheticStore.Companion.SPINS
import xyz.nikitacartes.mappinglens.db.DatabaseFactory
import xyz.nikitacartes.mappinglens.db.DeclarationIndexStore
import xyz.nikitacartes.mappinglens.db.JarStamps
import xyz.nikitacartes.mappinglens.db.ReferenceIndexStore
import xyz.nikitacartes.mappinglens.ingestion.IngestPipeline
import xyz.nikitacartes.mappinglens.ingestion.ResourceIndexer
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The indexer and the server end to end, over the invented store of [SyntheticStore]. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyntheticPipelineTest {

    private lateinit var tmp: Path
    private lateinit var store: SyntheticStore

    @BeforeAll
    // The symbol solver keeps its jars open, and Windows does not delete an open file.
    fun index(@TempDir(cleanup = CleanupMode.NEVER) dir: Path) {
        tmp = dir
        store = SyntheticStore(tmp.resolve("shared")).create()
        assertEquals(emptyList(), ingest(store))
        ResourceIndexer(store.config.resources.repo, store.config.databasePath, fts = "all").run()
    }

    /** Runs the indexer as the `index` command does, and returns the versions that failed. */
    private fun ingest(store: SyntheticStore, references: String = "all", declarations: String = "all"): List<String> {
        DatabaseFactory.init(store.config.databasePath)
        // Each run of the command is a process of its own, so it starts without remembered jar paths.
        val config = store.config.copy(sources = store.config.sources.copy())
        return IngestPipeline(config).run(references = references, declarations = declarations)
    }

    private fun served(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { module(store.config, includeDocs = false) }
        block()
    }

    private suspend fun ApplicationTestBuilder.api(path: String, vararg params: Pair<String, Any>): HttpResponse =
        client.get("/api/v1/$path") { url { params.forEach { (k, v) -> parameters.append(k, v.toString()) } } }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
    private suspend fun HttpResponse.names(namespace: String = "mojmap") =
        json().getValue("results").jsonArray.map { it.jsonObject.text(namespace) }

    @Test
    fun `health reads the index`() = served {
        val health = client.get("/health")
        assertEquals(HttpStatusCode.OK, health.status)
        assertEquals(listOf("ok", "3", NEW), health.json().let { listOf(it.text("status"), it.text("versions"), it.text("latestRelease")) })
    }

    @Test
    fun `an owner and member query finds the member among hundreds of the same name`() = served {
        val hits = api("search", "q" to "Entity#tick", "version" to SNAPSHOT, "namespace" to "mojmap", "limit" to 5).names()
        assertEquals("net/minecraft/world/entity/Entity#tick", hits.first())
        assertEquals(
            "net/minecraft/world/entity/Entity#tick",
            api("search", "q" to "net.minecraft.world.entity.Entity.tick", "version" to SNAPSHOT).names().first(),
        )
    }

    @Test
    fun `a name copied from Java source finds the class`() = served {
        for (q in listOf("net.minecraft.world.entity.Entity", "net/minecraft/world/entity/Entity")) {
            assertEquals("net/minecraft/world/entity/Entity", api("search", "q" to q, "version" to NEW).names().first(), q)
        }
        assertEquals("net/minecraft/world/entity/Entity\$Pose", api("search", "q" to "Entity.Pose", "version" to NEW).names().first())
        assertEquals(emptyList(), api("search", "q" to "Entity#missing", "version" to NEW).names())
    }

    @Test
    fun `pages neither repeat nor drop a method when lambdas are hidden`() = served {
        val pages = (0..SPINS / 5).map { page ->
            api("search", "q" to "spin", "version" to SNAPSHOT, "type" to "method", "limit" to 5, "offset" to page * 5)
                .json().getValue("results").jsonArray.map { it.jsonObject.text("mojmapDescriptor") }
        }
        assertEquals(listOf(5, 5, 2), pages.map { it.size })
        assertEquals(SPINS, pages.flatten().toSet().size, "every overload comes once")
    }

    @Test
    fun `an unknown version is not an empty answer`() = served {
        for (path in listOf("diff", "diff/files", "diff/patch")) {
            assertEquals(HttpStatusCode.NotFound, api(path, "from" to OLD, "to" to "9.9").status, path)
        }
        val search = api("search", "q" to "Entity", "version" to "9.9")
        assertEquals(HttpStatusCode.NotFound, search.status)
        assertEquals("version_not_found", search.json().text("error"))
    }

    @Test
    fun `files are not compared in a namespace one version lacks`() = served {
        val response = api("diff/files", "from" to NEW, "to" to SNAPSHOT, "namespace" to "yarn")
        assertEquals(HttpStatusCode.UnprocessableEntity, response.status)
        assertEquals("namespace_unavailable", response.json().text("error"))
        assertEquals(HttpStatusCode.OK, api("diff/files", "from" to OLD, "to" to NEW, "namespace" to "yarn").status)
    }

    @Test
    fun `a version id never reaches git as an option`() = served {
        val victim = tmp.resolve("victim.txt")
        for (path in listOf("diff", "diff/files", "diff/patch", "history", "resources/diff")) {
            api(path, "from" to "--output=$victim", "to" to OLD, "class" to "net/minecraft/world/entity/Entity")
        }
        api("source/net/minecraft/world/entity/Entity", "version" to "--output=$victim")
        assertTrue(!victim.exists())
    }

    @Test
    fun `the function filter patches the declaration and not a call`() = served {
        val patch = api("diff/patch", "from" to OLD, "to" to NEW, "namespace" to "mojmap", "function" to "tick").bodyAsText()
        assertTrue("-        this.tickCount += 1;" in patch && "+        this.tickCount += 2;" in patch, patch)
        assertTrue("hurt" !in patch, patch)
    }

    @Test
    fun `a call through a subclass is a reference to the member it inherits`() = served {
        suspend fun callers(key: String) = api("references/$NEW", "q" to key).json()
            .getValue("results").jsonArray.single().jsonObject.getValue("references").jsonArray
            .map { "${it.jsonObject.text("ownerSimple")}.${it.jsonObject.text("member")} via ${it.jsonObject.text("via")}" }

        val entity = "net/minecraft/world/entity"
        val inherited = listOf("LivingEntity.tick via $entity/LivingEntity", "Mob.wander via $entity/Mob")
        assertEquals(inherited, callers("$entity/Entity:hurt:(I)Z"))
        assertEquals(inherited, callers("$entity/LivingEntity:hurt:(I)Z"), "the key of a subclass asks for the same member")
        assertEquals(
            listOf("Entity.<init> via null", "LivingEntity.tick via null"),
            callers("$entity/Entity:tick:()V"),
        )
    }

    @Test
    fun `imports, annotations and static scopes are tokens`() = served {
        val tokens = api("tokens/net/minecraft/world/entity/LivingEntity", "version" to NEW, "namespace" to "mojmap")
            .json().getValue("tokens").jsonArray.map { it.jsonObject }
        val itemTags = tokens.filter { it.text("type") == "class" && it.text("className") == "net/minecraft/tags/ItemTags" }
        assertEquals(listOf("3", "6"), itemTags.map { it.text("startLine") }, "the import and the scope of PLANKS")
        assertTrue(tokens.any { it.text("className") == "java/lang/Override" })
    }

    @Test
    fun `one client does not use up the rate limit of another`() = served {
        suspend fun ask(address: String) = client.get("/api/v1/versions/none") { header("X-Real-IP", address) }.status
        repeat(200) { ask("10.0.0.1") }
        assertEquals(HttpStatusCode.TooManyRequests, ask("10.0.0.1"))
        assertEquals(HttpStatusCode.NotFound, ask("10.0.0.2"))
    }

    @Test
    fun `a new yarn build replaces the declarations and the references of its version`() {
        val own = SyntheticStore(tmp.resolve("rebuilt")).create()
        val path = own.config.databasePath
        ingest(own)
        fun declared(name: String) = DeclarationIndexStore.openWritable(path).use { conn ->
            conn.prepareStatement("SELECT 1 FROM decls WHERE version = ? AND ns = 'yarn' AND owner = ?").use { ps ->
                ps.setString(1, NEW); ps.setString(2, "net/minecraft/entity/$name")
                ps.executeQuery().use { it.next() }
            }
        }
        fun callers() = ReferenceIndexStore.openWritable(path).use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("SELECT COUNT(*) FROM refs WHERE version = '$NEW' AND ns = 'yarn'").use { it.next(); it.getInt(1) }
            }
        }
        val before = callers()
        assertTrue(declared("MobEntity") && before > 0)

        // As in a file that an earlier release built: the pairs are marked and carry no stamp.
        fun dropStamps() {
            DeclarationIndexStore.openWritable(path).use { c -> c.createStatement().use { it.execute("UPDATE decls_built SET jar = NULL") }; c.commit() }
            ReferenceIndexStore.openWritable(path).use { c -> c.createStatement().use { it.execute("UPDATE refs_built SET jar = NULL") }; c.commit() }
        }
        dropStamps()
        own.rebuildYarn(NEW, 2, "MobEntity" to "RoamingEntity")
        ingest(own)
        assertTrue(declared("RoamingEntity") && !declared("MobEntity"), "a pair without a stamp is compared with its jar")

        own.rebuildYarn(NEW, 3, "MobEntity" to "WalkerEntity")
        ingest(own, references = "releases", declarations = "releases")
        assertTrue(declared("WalkerEntity") && !declared("RoamingEntity"), "a pair with a stamp is rebuilt when the jar changed")
        assertEquals(before, callers(), "the references were written again and not added")
        val stamps = ReferenceIndexStore.openWritable(path).use { JarStamps.read(it, JarStamps.REFERENCES) }
        assertTrue(stamps.getValue(NEW to "yarn")!!.contains("build3"))
        assertTrue(stamps.values.none { it == null })
    }

    @Test
    fun `a version that fails is reported and does not stop the others`() {
        val own = SyntheticStore(tmp.resolve("broken")).create()
        own.breakVersion("1.19")
        assertEquals(listOf("1.19"), ingest(own, references = "none", declarations = "none"))
        assertTrue(Files.size(Path.of(own.config.databasePath)) > 0)
    }
}
