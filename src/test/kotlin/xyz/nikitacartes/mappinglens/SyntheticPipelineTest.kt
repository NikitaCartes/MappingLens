package xyz.nikitacartes.mappinglens

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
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
import org.slf4j.LoggerFactory
import xyz.nikitacartes.mappinglens.SyntheticStore.Companion.NEW
import xyz.nikitacartes.mappinglens.SyntheticStore.Companion.OLD
import xyz.nikitacartes.mappinglens.SyntheticStore.Companion.PLAIN
import xyz.nikitacartes.mappinglens.SyntheticStore.Companion.SNAPSHOT
import xyz.nikitacartes.mappinglens.SyntheticStore.Companion.SPINS
import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.config.ResourcesConfig
import xyz.nikitacartes.mappinglens.config.SourcesConfig
import xyz.nikitacartes.mappinglens.db.IndexFile
import xyz.nikitacartes.mappinglens.db.IndexWriter
import xyz.nikitacartes.mappinglens.db.JarContents
import xyz.nikitacartes.mappinglens.ingestion.Exporter
import xyz.nikitacartes.mappinglens.ingestion.IngestPipeline
import xyz.nikitacartes.mappinglens.ingestion.ResourceIndexer
import xyz.nikitacartes.mappinglens.ingestion.StorePacker
import xyz.nikitacartes.mappinglens.service.VersionService
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The indexer and the server end to end, over the invented store of [SyntheticStore]. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SyntheticPipelineTest {

    private lateinit var tmp: Path
    private lateinit var store: SyntheticStore

    @BeforeAll
    // The token service keeps its jars open, and Windows does not delete an open file.
    fun index(@TempDir(cleanup = CleanupMode.NEVER) dir: Path) {
        tmp = dir
        store = SyntheticStore(tmp.resolve("shared")).create()
        assertEquals(emptyList(), ingest(store))
        ResourceIndexer(store.config.resources.repo, store.config.databasePath, fts = "all").run()
    }

    /** Runs the indexer as the `index` command does, and returns the versions that failed. */
    private fun ingest(store: SyntheticStore, references: String = "all", declarations: String = "all"): List<String> {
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

    private suspend fun ApplicationTestBuilder.send(path: String, body: String): HttpResponse =
        client.post("/api/v1/$path") { contentType(ContentType.Application.Json); setBody(body) }

    private suspend fun HttpResponse.json(): JsonObject = Json.parseToJsonElement(bodyAsText()).jsonObject
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.items(key: String) = getValue(key).jsonArray.map { it.jsonObject }
    private suspend fun HttpResponse.names(namespace: String = "mojmap") =
        json().getValue("results").jsonArray.map { it.jsonObject.text(namespace) }

    @Test
    fun `health reads the index`() = served {
        val health = client.get("/health")
        assertEquals(HttpStatusCode.OK, health.status)
        assertEquals(listOf("ok", "4", NEW), health.json().let { listOf(it.text("status"), it.text("versions"), it.text("latestRelease")) })
        val version = health.json().text("version")
        assertTrue(version.first().isDigit(), "the build writes the version into the spec: $version")
        assertEquals(version, client.get("/openapi.json").json().getValue("info").jsonObject.text("version"))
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
    fun `a nested class is found by the name that Java source gives it`() = served {
        val pose = "net/minecraft/world/entity/Entity\$Pose"
        assertEquals(listOf(pose), api("search", "q" to "Entity.Pose", "version" to NEW, "type" to "class").names())
        assertEquals(pose, api("search", "q" to "Entity.pose", "version" to NEW, "type" to "all").names().first())
    }

    @Test
    fun `an override has the names of the declaration, and the declaration answers for them`() = served {
        val tick = api("compare/$NEW/net/minecraft/world/entity/LivingEntity", "from" to "mojmap", "to" to "yarn")
            .json().items("members").single { it.text("mojmap") == "tick" }
        assertEquals(listOf("method_1", "tick", "public"), listOf("intermediary", "yarn", "access").map { tick.text(it) })

        val entity = "net/minecraft/world/entity/Entity#tick"
        assertEquals(listOf(entity), api("search", "q" to "method_1", "version" to NEW, "exact" to true).names())
        val translated = api("translate", "name" to "method_1", "from" to "intermediary", "to" to "mojmap", "version" to NEW)
        assertEquals(entity, translated.json().getValue("output").jsonObject.text("name"))
    }

    @Test
    fun `a diff lists the declarations with other modifiers`() = served {
        val entity = "net/minecraft/world/entity/Entity"
        for (scope in listOf(arrayOf(), arrayOf("class" to entity), arrayOf("class" to entity.replace('/', '.')))) {
            val diff = api("diff", "from" to OLD, "to" to NEW, "changeType" to "access", *scope).json()
            val change = diff.getValue("changes").jsonObject.items("accessChanged").single()
            assertEquals(
                listOf(entity, "hurt", "public", "public final"),
                listOf("owner", "name", "oldAccess", "newAccess").map { change.text(it) },
            )
            assertEquals("1", diff.getValue("summary").jsonObject.text("methodsAccessChanged"))
        }
    }

    @Test
    fun `the obfuscated and the plain build of one version have the same declarations`() = served {
        val changes = api("diff", "from" to NEW, "to" to PLAIN).json().getValue("changes").jsonObject
        assertEquals(emptyList(), listOf("removed", "renamed", "accessChanged").flatMap { changes.items(it) })
        val compiled = setOf("<init>", "<clinit>", "values", "valueOf", "\$values", "\$VALUES")
        assertEquals(compiled, changes.items("added").mapTo(HashSet()) { it.text("name") }, "the mapping file does not list these")
    }

    @Test
    fun `a name with dots answers like the internal name`() = served {
        val (slashes, dots) = "net/minecraft/world/entity/Entity" to "net.minecraft.world.entity.Entity"
        suspend fun same(ask: suspend (String) -> HttpResponse) {
            val expected = ask(slashes)
            assertEquals(HttpStatusCode.OK, expected.status)
            // Each answer repeats the query as the caller wrote it, and nothing else can differ.
            assertEquals(expected.bodyAsText().replace(slashes, dots), ask(dots).bodyAsText().replace(slashes, dots))
        }
        same { send("exists/$NEW", """{"namespace":"mojmap","members":["$it:hurt:(I)Z","$it:hurt","$it"]}""") }
        same { api("references/$NEW", "q" to "$it:hurt:(I)Z") }
        same { api("diff/references", "from" to OLD, "to" to NEW, "q" to "$it:hurt:(I)Z") }
        same { api("compare/$NEW/$it", "from" to "mojmap") }
        same { api("translate", "name" to it, "from" to "mojmap", "to" to "yarn", "version" to NEW) }
        same { api("translate", "name" to "$it#hurt", "from" to "mojmap", "to" to "yarn", "version" to NEW) }
        same { api("translate/class/$it", "from" to "mojmap", "to" to "yarn", "version" to NEW) }
        same { api("bodyhash", "q" to "$it:tick", "from" to OLD, "to" to NEW) }
        same { api("diff", "from" to OLD, "to" to NEW, "package" to it.dropLast("/Entity".length)) }
        same {
            val target = """{"id":"t","owner":"$it","method":"<init>","at":{"value":"INVOKE","target":"$it:tick:()V"}}"""
            send("validate?from=$OLD&to=$NEW", """{"namespace":"mojmap","targets":[$target]}""")
        }
        assertEquals(HttpStatusCode.OK, api("compare/$NEW/$dots.Pose", "from" to "mojmap").status, "a nested class")
    }

    @Test
    fun `a version without a jar does not hide the rest of the range`() = served {
        val body = """{"namespace":"mojmap","members":["net/minecraft/world/entity/Mob"]}"""
        val range = Json.parseToJsonElement(send("exists/$OLD?to=$SNAPSHOT", body).bodyAsText()).jsonArray.map { it.jsonObject }
        assertEquals(listOf(OLD, NEW, SNAPSHOT), range.map { it.text("version") })
        assertEquals(listOf("false", "true"), range.take(2).map { it.items("results").single().text("exists") })
        assertEquals("no-jar", range.last().text("reason"))
        assertEquals(HttpStatusCode.NotFound, send("exists/$SNAPSHOT?to=$SNAPSHOT", body).status)
    }

    @Test
    fun `a version reports the numbers of its game`() = served {
        val info = api("versions/$NEW").json()
        assertEquals(
            listOf("763", "3465", "15", "15", "17"),
            listOf("protocolVersion", "dataVersion", "resourcePackVersion", "dataPackVersion", "javaVersion").map { info.text(it) },
        )
    }

    @Test
    fun `the source search names the files, the versions and the lines`() = served {
        val everywhere = api("search/source", "q" to "This.tickCount +=").json()
        val hit = everywhere.items("results").single()
        assertEquals(
            listOf("net/minecraft/world/entity/Entity", OLD, NEW, "2", "1"),
            listOf("class", "firstVersion", "lastVersion", "versions", "matches").map { hit.text(it) },
        )
        assertEquals("this.tickCount += 2;", hit.items("lines").single().text("text"), "the line of the newest version")
        assertEquals("11", hit.items("lines").single().text("line"))

        suspend fun files(q: String, vararg params: Pair<String, Any>) =
            api("search/source", "q" to q, *params).json().items("results").map { it.text("class").substringAfterLast('/') }
        assertEquals(listOf("Entity"), files("tickCount += 1", "version" to OLD))
        assertEquals(emptyList(), files("tickCount += 1", "version" to NEW))
        assertEquals(listOf("MobEntity"), files("void wander", "namespace" to "yarn"))
        assertEquals(listOf("Mob"), files("void wand"), "the last word can be the start of a longer one")
        assertEquals(emptyList(), files("void wand("), "a closed word cannot")

        val page = api("search/source", "q" to "package", "version" to NEW, "limit" to 1, "offset" to 1).json()
        assertEquals(listOf("4", "1"), listOf(page.text("totalFiles"), page.items("results").size.toString()))
        assertEquals(HttpStatusCode.BadRequest, api("search/source", "q" to "()").status)
        assertEquals(HttpStatusCode.NotFound, api("search/source", "q" to "package", "version" to "9.9").status)
        assertEquals(HttpStatusCode.UnprocessableEntity, api("search/source", "q" to "a", "version" to SNAPSHOT, "namespace" to "yarn").status)
    }

    @Test
    fun `a jar that lands while the server runs is found`() {
        val sources = store.config.sources.copy(artifactStore = tmp.resolve("late").toString())
        assertNull(sources.remappedJar("1.0", "mojmap"))
        val dir = Files.createDirectories(tmp.resolve("late/remapped-mc/1.0"))
        val first = Files.createFile(dir.resolve("merged-remapped-map_mojmap-build1.jar"))
        assertEquals(first, sources.remappedJar("1.0", "mojmap"))
        Files.delete(first)
        val second = Files.createFile(dir.resolve("merged-remapped-map_mojmap-build2.jar"))
        assertEquals(second, sources.remappedJar("1.0", "mojmap"))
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
        assertEquals(HttpStatusCode.OK, api("resources/search", "q" to "Oak", "version" to NEW).status)
        assertEquals(HttpStatusCode.NotFound, api("resources/search", "q" to "Oak", "version" to "9.9").status)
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
    fun `the versions with another source file of a class are listed`() = served {
        suspend fun changes(name: String, vararg params: Pair<String, Any>) =
            api("history/source", "q" to name, *params).json().items("changes").map { "${it.text("change")} ${it.text("previous")} ${it.text("version")}" }

        val entity = "net/minecraft/world/entity"
        assertEquals(listOf("added null $OLD", "modified $OLD $NEW"), changes("$entity/Entity"))
        assertEquals(listOf("added null $OLD", "modified $OLD $NEW"), changes("$entity/Entity\$Pose"), "a nested class is in the file of its outer class")
        assertEquals(listOf("added null $OLD"), changes("$entity/LivingEntity"))
        assertEquals(listOf("added $OLD $NEW"), changes("net/minecraft/entity/MobEntity", "namespace" to "yarn"))
        assertEquals(listOf("added null $NEW"), changes("$entity/Entity", "from" to NEW))
        assertEquals(emptyList(), changes("$entity/Nobody"))
        assertEquals(HttpStatusCode.NotFound, api("history/source", "q" to "$entity/Entity", "from" to "0.0").status)
    }

    @Test
    fun `the changed files carry their line counts on request`() = served {
        suspend fun entity(vararg params: Pair<String, Any>) = api("diff/files", "from" to OLD, "to" to NEW, *params).json()
            .getValue("files").jsonObject.items("modified").single { it.text("path").endsWith("/Entity.java") }
        val counted = entity("lines" to true)
        assertEquals("2" to "2", counted.text("linesAdded") to counted.text("linesRemoved"))
        assertEquals(counted - "linesAdded" - "linesRemoved", entity().toMap())
    }

    @Test
    fun `an override leads to its declaration and shares its callers`() = served {
        val entity = "net/minecraft/world/entity"
        val tick = api("overrides/$NEW/$entity/Entity").json().items("methods").single()
        assertEquals("$entity/Entity:tick:()V", tick.text("method"))
        assertEquals("[\"$entity/LivingEntity:tick:()V\"]", tick.getValue("overriddenBy").toString())
        val yarn = api("overrides/$NEW/net/minecraft/entity/LivingEntity", "namespace" to "yarn").json().items("methods").single()
        assertEquals("[\"net/minecraft/entity/Entity:tick:()V\"]", yarn.getValue("overrides").toString())
        assertEquals(HttpStatusCode.NotFound, api("overrides/$NEW/$entity/Nobody").status)

        suspend fun callers(key: String, overrides: Boolean) = api("references/$NEW", "q" to key, "overrides" to overrides).json()
            .items("results").single().items("references").map { "${it.text("ownerSimple")}.${it.text("member")} via ${it.text("via")}" }
        assertEquals(emptyList(), callers("$entity/LivingEntity:tick:()V", overrides = false))
        assertEquals(
            listOf("Entity.<init> via $entity/Entity", "LivingEntity.tick via $entity/Entity"),
            callers("$entity/LivingEntity:tick:()V", overrides = true),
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
    fun `feedback goes to its log, and one client cannot use up the limit of all`() {
        val lines = ListAppender<ILoggingEvent>().apply { start() }
        val logger = LoggerFactory.getLogger("feedback") as Logger
        logger.addAppender(lines)
        val good = """{"feature":"a\nb","reason":"r","explanation":"e","example":{"class":"a/B"}}"""
        served {
            suspend fun send(address: String, body: String) = client.post("/api/v1/feedback") {
                header("X-Real-IP", address); contentType(ContentType.Application.Json); setBody(body)
            }.status
            assertEquals(HttpStatusCode.NoContent, send("10.1.0.1", good))
            for (bad in listOf(
                "text", good.replace("\"r\"", "\" \""), good.replace("{\"class\":\"a/B\"}", "null"), good.replace("a/B", "B".repeat(20_000)),
            )) assertEquals(HttpStatusCode.BadRequest, send("10.1.0.1", bad), bad.take(100))
            repeat(100) { assertEquals(HttpStatusCode.TooManyRequests, send("10.1.0.1", good)) }
            assertEquals(HttpStatusCode.NoContent, send("10.1.0.2", good))
            // Many addresses together reach the limit of all.
            val answers = (3..120).map { send("10.1.0.$it", good) }
            assertEquals(100 - 6, answers.count { it == HttpStatusCode.NoContent })
        }
        logger.detachAppender(lines)
        assertEquals(1 + 1 + 94, lines.list.size)
        val line = lines.list.first().formattedMessage
        assertTrue('\n' !in line, line)
        val entry = Json.parseToJsonElement(line).jsonObject
        assertEquals(listOf("time", "feature", "reason", "explanation", "example"), entry.keys.toList())
        assertEquals("a\nb", entry.text("feature"))
        assertEquals("a/B", entry.getValue("example").jsonObject.text("class"))
    }

    @Test
    fun `the request log holds the endpoint, the parameters and the time`() {
        val lines = ListAppender<ILoggingEvent>().apply { start() }
        val logger = LoggerFactory.getLogger("requests") as Logger
        logger.addAppender(lines)
        served {
            client.get("/health")
            api("references/$NEW", "q" to "a/Logged:b", "depth" to 2)
            send("exists/$NEW", """{"members":["a/Logged\tTab"]}""")
            client.get("/api/v1/versions/logged")
            client.get("/logged")
        }
        logger.detachAppender(lines)
        // Another test can run at the same time, so only the requests of this one count.
        val logged = lines.list.map { it.formattedMessage.split('\t') }.filter { "ogged" in it.toString() }
        assertTrue(logged.all { it.size == 5 && it[0].toLong() >= 0 }, "$logged")
        assertEquals(
            listOf(
                listOf("200", "GET /api/v1/references/{version}", "/api/v1/references/$NEW?q=a%2FLogged%3Ab&depth=2", ""),
                listOf("200", "POST /api/v1/exists/{version}", "/api/v1/exists/$NEW", "29 bytes: ExistsRequest(namespace=mojmap, members=[a/Logged Tab])"),
                listOf("404", "GET /api/v1/versions/{version}", "/api/v1/versions/logged", ""),
                listOf("404", "GET unknown", "/logged", ""),
            ),
            logged.map { it.drop(1) },
        )
        assertTrue(lines.list.none { "/health" in it.formattedMessage })
    }

    @Test
    fun `a new yarn build replaces the declarations and the references of its version`() {
        val own = SyntheticStore(tmp.resolve("rebuilt")).create()
        val path = own.config.databasePath
        ingest(own)
        fun <T> read(block: (IndexFile) -> T): T = IndexFile.open(path).use(block)
        fun declared(name: String) = read { file ->
            JarContents(own.config, file).declarations("yarn").use { it.get(NEW, "net/minecraft/entity/$name") != null }
        }
        fun indexed(name: String) = read { file -> VersionService(file).listClasses(NEW)!!.classes.any { it.yarn == "net/minecraft/entity/$name" } }
        fun callers() = read { file ->
            val index = file.index()
            index.sets.getValue("refs-yarn").indices.count { index.holds(index.version(NEW)!!, "refs-yarn", it) }
        }
        val before = callers()
        assertTrue(declared("MobEntity") && before > 0)

        // As when the indexer could not read the jar of a part: the part carries no stamp.
        fun dropStamps() = IndexFile.open(IndexFile.path(path), writable = true).use { conn ->
            conn.createStatement().use { it.execute("UPDATE parts SET jar = NULL") }
        }
        dropStamps()
        own.rebuildYarn(NEW, 2, "MobEntity" to "RoamingEntity")
        ingest(own)
        assertTrue(declared("RoamingEntity") && !declared("MobEntity"), "a pair without a stamp is compared with its jar")
        assertTrue(indexed("RoamingEntity") && !indexed("MobEntity"), "the names are read again without -force")

        own.rebuildYarn(NEW, 3, "MobEntity" to "WalkerEntity")
        ingest(own, references = "releases", declarations = "releases")
        assertTrue(declared("WalkerEntity") && !declared("RoamingEntity"), "a pair with a stamp is rebuilt when the jar changed")
        assertEquals(before, callers(), "the references were written again and not added")
        val (stamps, version) = IndexWriter(path).use { writer -> writer.stamps("refs-yarn") to writer.versions().single { it.versionId == NEW }.id }
        assertTrue(stamps.getValue(version)!!.contains("build3"))
        assertTrue(stamps.values.none { it == null })
    }

    @Test
    fun `the packs answer like the files that they replace`() {
        val own = SyntheticStore(tmp.resolve("packed")).create()
        val artifacts = Path.of(own.config.sources.artifactStore)
        fun config() = own.config.copy(sources = own.config.sources.copy())
        fun jarsAndMappings() = Files.walk(artifacts).use { all -> all.filter { it.isRegularFile() && !it.name.endsWith(".json") }.toList() }
        fun answers(entity: String = "Mob", config: AppConfig = config()): List<String> {
            val answers = ArrayList<String>()
            testApplication {
                application { module(config, includeDocs = false) }
                for (version in listOf(OLD, NEW, PLAIN)) for (path in listOf("source", "bytecode", "tokens")) {
                    for (namespace in listOf("mojmap", "yarn", "intermediary", "obfuscated")) {
                        val living = if (namespace == "yarn") "net/minecraft/entity/LivingEntity" else "net/minecraft/world/entity/LivingEntity"
                        val name = mapOf("intermediary" to "net/minecraft/class_3", "obfuscated" to "b")[namespace] ?: living
                        answers += api("$path/$version/$name", "namespace" to namespace).bodyAsText()
                    }
                }
                answers += api("bodyhash", "q" to "net/minecraft/world/entity/Entity:tick", "from" to OLD, "to" to PLAIN).bodyAsText()
                answers += api("diff/patch", "from" to OLD, "to" to NEW, "namespace" to "yarn").bodyAsText()
                answers += api("search", "q" to entity, "version" to NEW).bodyAsText()
                val target = """{"id":"t","owner":"net/minecraft/world/entity/Mob","method":"tick"}"""
                answers += send("validate?from=$OLD&to=$PLAIN", """{"namespace":"mojmap","targets":[$target]}""").bodyAsText()
            }
            return answers
        }
        // The token service keeps its jars open, and Windows does not delete an open file.
        fun answersOfCopy(name: String, entity: String): List<String> {
            tmp.resolve("packed").toFile().copyRecursively(tmp.resolve(name).toFile())
            return answers(entity, SyntheticStore(tmp.resolve(name)).config)
        }
        ingest(own)
        val before = answersOfCopy("unpacked", "Mob")
        assertTrue(before.count { "ALOAD" in it } >= 8, "the classes are read in every namespace: " + before.map { it.take(90) })

        val list = tmp.resolve("packed/files.txt")
        assertEquals(emptyList(), StorePacker(config()).run(deleteAfter = null, list = list))
        assertEquals(jarsAndMappings().size, Files.readAllLines(list).size, "every file is in a pack")
        assertEquals(emptyList(), StorePacker(config()).run(deleteAfter = Duration.ZERO, list = null))
        assertEquals(emptyList(), jarsAndMappings())
        assertEquals(before, answers())

        val config = config().copy(databasePath = own.config.databasePath)
        assertEquals(emptyList(), IngestPipeline(config).run(references = "all"))
        assertEquals(before, answers(), "the index knows the files by the names and the sizes in the pack")
        IngestPipeline(config).run(force = true, references = "all")
        assertEquals(before, answers(), "a new index reads the packs")

        own.rebuildYarn(NEW, 2, "MobEntity" to "RoamingEntity")
        ingest(own)
        val rebuilt = answersOfCopy("rebuilt-yarn", "Roaming")
        assertTrue("RoamingEntity" in rebuilt[rebuilt.size - 2])
        StorePacker(config()).run(deleteAfter = Duration.ZERO, list = list)
        assertEquals(rebuilt, answers("Roaming"))
        val names = Files.readAllLines(list).map { it.substringAfterLast('/') }
        assertEquals(1, names.count { it.startsWith("$NEW-yarn-build.") }, "the new build replaces the old one")
    }

    @Test
    fun `the server takes a new resource index without a restart`() = testApplication {
        val own = SyntheticStore(tmp.resolve("late-resources")).create()
        ingest(own, references = "none", declarations = "none")
        application { module(own.config, includeDocs = false) }
        assertEquals(HttpStatusCode.NotFound, api("resources/versions").status)
        ResourceIndexer(own.config.resources.repo, own.config.databasePath, "all").run()
        assertEquals(HttpStatusCode.OK, api("resources/versions").status)
    }

    @Test
    fun `a second server answers from the exported folder alone`() {
        val own = SyntheticStore(tmp.resolve("exported")).create()
        ingest(own)
        ResourceIndexer(own.config.resources.repo, own.config.databasePath, "all").run()
        val target = tmp.resolve("replica")
        val replica = own.config.copy(
            databasePath = target.resolve("index/mappinglens.db").toString(),
            sources = SourcesConfig(
                yarnRepo = target.resolve("repos/yarn").toString(), mojmapRepo = target.resolve("repos/mojmap").toString(),
                intermediaryMappings = "", artifactStore = target.resolve("artifact-store").toString(),
                packs = target.resolve("index/mappinglens.db").toString(),
            ),
            resources = ResourcesConfig(repo = target.resolve("mcmeta").toString()),
        )
        fun answers(config: AppConfig): List<String> {
            val answers = ArrayList<String>()
            testApplication {
                application { module(config, includeDocs = false) }
                for (path in listOf("source", "bytecode", "tokens", "blame", "hierarchy", "compare")) {
                    answers += api("$path/$NEW/net/minecraft/world/entity/LivingEntity", "from" to "mojmap").bodyAsText()
                }
                answers += api("resources/versions").bodyAsText()
                answers += api("diff/patch", "from" to OLD, "to" to NEW, "namespace" to "yarn").bodyAsText()
            }
            return answers
        }
        repeat(2) { run ->
            StorePacker(own.config).run(deleteAfter = null, list = null)
            Exporter(own.config).run(target)
            // nginx serves the repositories as files, and a git client reads the tags from this one.
            assertEquals(run == 1, "refs/tags/later" in Files.readString(target.resolve("repos/yarn/info/refs")))
            val expected = answers(own.config)
            assertEquals(emptyList(), expected.filter { "\"error\"" in it })
            assertEquals(expected, answers(replica))
            // The second export takes over what a later run changed.
            own.rebuildYarn(NEW, 2, "LivingEntity" to "BreathingEntity")
            ingest(own)
            ProcessBuilder("git", "-C", own.config.sources.yarnRepo, "tag", "-f", "later").start().waitFor()
        }
        assertEquals(setOf("index", "repos", "mcmeta"), Files.list(target).use { all -> all.map { it.name }.toList().toSet() })
    }

    @Test
    fun `a version that fails is reported and does not stop the others`() {
        val own = SyntheticStore(tmp.resolve("broken")).create()
        own.breakVersion("1.19")
        assertEquals(listOf("1.19"), ingest(own, references = "none", declarations = "none"))
        assertTrue(Files.size(IndexFile.path(own.config.databasePath)) > 0)
    }
}
