package xyz.nikitacartes.mappinglens

import xyz.nikitacartes.mappinglens.config.AppConfig
import xyz.nikitacartes.mappinglens.config.RuntimeBootstrap
import xyz.nikitacartes.mappinglens.db.IndexFile
import xyz.nikitacartes.mappinglens.db.JarContents
import xyz.nikitacartes.mappinglens.ingestion.Exporter
import xyz.nikitacartes.mappinglens.ingestion.IngestPipeline
import xyz.nikitacartes.mappinglens.ingestion.ResourceIndexer
import xyz.nikitacartes.mappinglens.ingestion.StorePacker
import xyz.nikitacartes.mappinglens.model.ApiError
import xyz.nikitacartes.mappinglens.routes.*
import xyz.nikitacartes.mappinglens.service.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.plugins.swagger.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import org.yaml.snakeyaml.Yaml
import java.net.InetAddress
import java.nio.file.Paths
import java.time.Duration
import kotlin.concurrent.thread
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

private val FEEDBACK = RateLimitName("feedback")
private val FEEDBACK_OF_ALL = RateLimitName("feedback-of-all")

fun main(args: Array<String>) {
    // First non-flag token is the subcommand; default to "serve" so bare invocation still serves.
    val (command, rest) = if (args.isNotEmpty() && !args[0].startsWith("-")) {
        args[0] to args.copyOfRange(1, args.size)
    } else {
        "serve" to args
    }
    // logback reads this property when the program asks for the first logger.
    if (command == "serve" && !System.getenv("MAPPINGLENS_REQUEST_LOG").isNullOrBlank()) {
        System.setProperty("logback.configurationFile", "logback-requests.xml")
    }
    val log = LoggerFactory.getLogger("xyz.nikitacartes.mappinglens.Application")
    when (command) {
        "index" -> runIndex(rest, log)
        "index-resources" -> runIndexResources(rest, log)
        "pack" -> runPack(rest, log)
        "export" -> runExport(rest, log)
        "serve" -> runServe(rest, log)
        else -> {
            System.err.println("Unknown command '$command'. Usage: mappinglens [serve|index|index-resources|pack|export] [options]")
            exitProcess(2)
        }
    }
}

/** Offline: build the read-only index. The only writer of the database. */
private fun runIndex(args: Array<String>, log: Logger) {
    val startup = RuntimeBootstrap.load(args)
    log.info("Building index at {} (config {})", startup.appConfig.databasePath, startup.configPath)
    val force = args.any { it == "-force" || it == "--force" }
    // -versions=1.21.4,26.2 rebuilds a subset without editing the config file. A version that GitCraft
    // refreshed is already indexed, so a rebuild of it needs -force as well.
    val only = args.firstOrNull { it.startsWith("-versions=") || it.startsWith("--versions=") }
        ?.substringAfter('=')?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
    // -refs=releases (default), all, or none: how many versions get prebuilt references.
    val references = args.firstOrNull { it.startsWith("-refs=") || it.startsWith("--refs=") }
        ?.substringAfter('=') ?: "releases"
    if (references !in setOf("releases", "all", "none")) {
        System.err.println("Unknown -refs=$references. Use releases, all or none.")
        exitProcess(2)
    }
    // -decl=all (default), releases or none: how many versions get prebuilt declarations.
    val declarations = args.firstOrNull { it.startsWith("-decl=") || it.startsWith("--decl=") }
        ?.substringAfter('=') ?: "all"
    if (declarations !in setOf("releases", "all", "none")) {
        System.err.println("Unknown -decl=$declarations. Use releases, all or none.")
        exitProcess(2)
    }
    val failed = IngestPipeline(startup.appConfig).run(force, only, references, declarations)
    if (failed.isNotEmpty()) {
        // The exit code is what the container reads to keep the versions pending for its next cycle.
        log.error("Index build finished, but {} versions failed: {}", failed.size, failed.joinToString())
        exitProcess(1)
    }
    log.info("Index build complete.")
}

/**
 * Offline: build the resource index from the configured mcmeta clone.
 *
 * A command of its own because the resource explorer is optional and its index is a file of its own.
 * `-fts=none` skips both full-text tables, `-fts=content` skips the translations alone.
 */
private fun runIndexResources(args: Array<String>, log: Logger) {
    val startup = RuntimeBootstrap.load(args)
    val repo = startup.appConfig.resources.repo
    if (repo.isBlank()) {
        System.err.println("mappinglens.resources.repo is empty. Point it at a clone of misode/mcmeta.")
        exitProcess(2)
    }
    val fts = args.firstOrNull { it.startsWith("-fts=") || it.startsWith("--fts=") }
        ?.substringAfter('=') ?: "all"
    if (fts !in setOf("none", "content", "all")) {
        System.err.println("Unknown -fts=$fts. Use none, content or all.")
        exitProcess(2)
    }
    log.info("Building resource index from {} (config {})", repo, startup.configPath)
    ResourceIndexer(repo, startup.appConfig.databasePath, fts).run()
}

/**
 * Offline: copy the GitCraft store into the packs beside the index, each content one time.
 *
 * `-delete-after=30` deletes the files that did not change for 30 days. Without it nothing is deleted.
 * `-list=<file>` writes the names and the sizes of the packed files.
 */
private fun runPack(args: Array<String>, log: Logger) {
    val startup = RuntimeBootstrap.load(args)
    fun option(name: String) = args.firstOrNull { it.trimStart('-').startsWith("$name=") }?.substringAfter('=')
    val days = option("delete-after")
    if (days != null && (days.toLongOrNull() ?: -1) < 0) {
        System.err.println("-delete-after needs a number of days, but was: $days")
        exitProcess(2)
    }
    val failed = StorePacker(startup.appConfig).run(days?.let { Duration.ofDays(it.toLong()) }, option("list")?.let { Paths.get(it) })
    if (failed.isNotEmpty()) {
        log.error("{} files are not in the packs, and they stay where they are: {}", failed.size, failed.joinToString())
        exitProcess(1)
    }
}

/**
 * Offline: copy what `serve` reads into the folder `-to=<folder>`, for a server that builds nothing.
 *
 * The packs hold the classes and the sources there, so this fills them first.
 */
private fun runExport(args: Array<String>, log: Logger) {
    val startup = RuntimeBootstrap.load(args)
    val target = args.firstOrNull { it.trimStart('-').startsWith("to=") }?.substringAfter('=')
    if (target.isNullOrBlank()) {
        System.err.println("export needs a folder: -to=<folder>")
        exitProcess(2)
    }
    val failed = StorePacker(startup.appConfig).run(deleteAfter = null, list = null)
    if (failed.isNotEmpty()) {
        log.error("{} files are not in the packs, so nothing is exported: {}", failed.size, failed.joinToString())
        exitProcess(1)
    }
    Exporter(startup.appConfig).run(Paths.get(target).toAbsolutePath())
}

/** Online: start the stateless HTTP server over the prebuilt read-only index. */
private fun runServe(args: Array<String>, log: Logger) {
    val startup = RuntimeBootstrap.load(args)
    if (startup.templateCreated) {
        log.info("Created configuration template at {}", startup.configPath)
    }
    log.info("Starting MappingLens (stateless) on {}:{} using {}", startup.host, startup.port, startup.configPath)
    embeddedServer(Netty, host = startup.host, port = startup.port) {
        module(startup.appConfig)
    }.start(wait = true)
}

fun Application.module() = module(AppConfig.load(environment.config))

fun Application.module(appConfig: AppConfig, includeDocs: Boolean = true) {
    val log = LoggerFactory.getLogger("xyz.nikitacartes.mappinglens.Application")

    // Every handler reads files and SQLite, which blocks its thread. Netty gives a connection to one of
    // a few threads, so a slow answer would hold back the other connections of the same thread.
    intercept(ApplicationCallPipeline.Setup) { withContext(Dispatchers.IO) { proceed() } }

    install(ContentNegotiation) {
        json(Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
        })
    }

    installRequestLog()
    install(CORS) {
        anyHost()
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod("QUERY"))
        allowHeader(HttpHeaders.ContentType)
    }

    install(RateLimit) {
        register {
            rateLimiter(limit = 200, refillPeriod = 60.seconds)
            // Without a key, all clients share one bucket and one busy client locks the others out.
            requestKey { call -> clientAddress(call) }
        }
        // Each call writes to the disk of the server.
        register(FEEDBACK) {
            rateLimiter(limit = 5, refillPeriod = 1.hours)
            requestKey { call -> clientAddress(call) }
        }
        // All clients together, because one client can have many addresses.
        register(FEEDBACK_OF_ALL) { rateLimiter(limit = 100, refillPeriod = 1.days) }
    }

    // Clients and CDNs cache successful /api/v1 responses for an hour. Only 2xx (or default-200, where
    // status() is still null at respond time) are cached: errors keep an explicit non-2xx status, so a
    // 404 for a class that is not indexed yet is not frozen.
    // An indexer run changes every kind of answer. It adds versions, which moves the default version
    // and the ranges, and a new yarn build renames classes in a version that is already indexed.
    // The bytes of a resource file are the exception: a version keeps the files it was released with.
    install(createApplicationPlugin("ApiCacheHeaders") {
        onCallRespond { call, body ->
            // GET only: POST /exists is keyed on its request body, which a URL-keyed shared cache
            // ignores — freezing one batch's answers for a different batch. Never cache it.
            val path = call.request.path()
            if (call.request.httpMethod == HttpMethod.Get && path.startsWith("/api/v1")) {
                // Ktor answers an unknown path with the bare status, which is not set yet.
                val status = call.response.status() ?: body as? HttpStatusCode
                if (status == null || status.isSuccess()) {
                    val cache = if (path == "/api/v1/resources/file") "public, max-age=2592000, immutable"
                    else "public, max-age=3600"
                    call.response.headers.append(HttpHeaders.CacheControl, cache)
                }
            }
        }
    })

    install(StatusPages) {
        exception<IllegalArgumentException> { call, e ->
            call.respond(HttpStatusCode.BadRequest, ApiError("invalid_query", e.message ?: "Bad request", 400))
        }
        exception<Throwable> { call, e ->
            log.error("Unhandled error", e)
            call.respond(HttpStatusCode.InternalServerError, ApiError("internal_error", e.message ?: "Internal error", 500))
        }
    }

    val index = IndexFile.open(appConfig.databasePath)
    monitor.subscribe(ApplicationStopped) {
        index.close()
        appConfig.sources.files.close()
    }
    val jars = JarContents(appConfig, index)
    val versionService = VersionService(index)
    val searchService = SearchService(index, jars)
    val diffService = DiffService(index, appConfig)
    val translationService = TranslationService(index)
    val bytecodeService = BytecodeService(appConfig, index)
    val sourceSearchService = SourceSearchService(index, bytecodeService)
    val compareService = CompareService(index)
    val hierarchyService = HierarchyService(jars)
    val referenceService = ReferenceService(jars)
    val existsService = ExistsService(jars)
    val tokenService = TokenService(appConfig, bytecodeService)
    val historyService = HistoryService(index, jars)
    val bodyHashService = BodyHashService(appConfig, index)
    val validateService = ValidateService(appConfig, referenceService)
    val resourceService = ResourceService(appConfig)
    if (resourceService.available) log.info("Resource explorer enabled from {}", appConfig.resources.repo)

    // The first requests build the words of the names, read the resource index and load the compiler.
    // Without the warm-up, the first users after each restart wait for that work.
    monitor.subscribe(ServerReady) {
        thread(isDaemon = true, name = "warm-up") {
            val started = System.nanoTime()
            runCatching {
                resourceService.versions()
                val version = versionService.latestRelease() ?: return@runCatching
                for (namespace in AppConfig.ALL_MAPPINGS) {
                    searchService.search("entity", version, "all", namespace, 20, 0, false)
                    val classes = versionService.listClasses(version)!!.classes.mapNotNull { if (namespace == "yarn") it.yarn else it.mojmap }
                    classes.filter { '$' !in it }.take(30).forEach { tokenService.tokens(version, it, namespace) }
                }
            }.onFailure { log.warn("The warm-up failed", it) }
            log.info("Warm-up took {} ms", (System.nanoTime() - started) / 1_000_000)
        }
    }

    routing {
        rateLimit {
            versionRoutes(versionService)
            searchRoutes(searchService, versionService, appConfig)
            sourceSearchRoutes(sourceSearchService, versionService)
            diffRoutes(diffService, versionService)
            translationRoutes(translationService)
            bytecodeRoutes(bytecodeService)
            compareRoutes(compareService)
            hierarchyRoutes(hierarchyService)
            referenceRoutes(referenceService, versionService)
            existsRoutes(existsService, versionService)
            tokenRoutes(tokenService)
            historyRoutes(historyService)
            bodyHashRoutes(bodyHashService, versionService)
            validateRoutes(validateService, versionService)
            resourceRoutes(resourceService)
            rateLimit(FEEDBACK) { rateLimit(FEEDBACK_OF_ALL) { feedbackRoutes() } }
        }

        get("/") {
            call.respondText("MappingLens API. See /docs for Swagger UI, /openapi.json for spec.")
        }
        get("/health") {
            val health = runCatching { versionService.health(programVersion) }
            health.fold(
                { call.respond(it) },
                { call.respond(HttpStatusCode.ServiceUnavailable, ApiError("unhealthy", it.message ?: "Index not readable", 503)) },
            )
        }
        get("/openapi.json") {
            call.respondText(openApiJson(), ContentType.Application.Json)
        }
        get("/openapi.yaml") {
            call.respondText(openApiSpec(), ContentType.parse("application/yaml"))
        }
        if (includeDocs) {
            // Swagger UI backed by the static bundled spec.
            swaggerUI(path = "docs", swaggerFile = "openapi/mappinglens-api.yaml")
        }
    }
}

/**
 * The address the rate limit counts a request under. A proxy in front of the server passes the
 * client on in `X-Real-IP`, as docker/nginx.conf does. The header is read from a private peer alone,
 * because a client on the internet could otherwise name a new address with every request.
 */
private fun clientAddress(call: ApplicationCall): String {
    val peer = call.request.origin.remoteAddress
    val proxied = call.request.header("X-Real-IP") ?: return peer
    // The engine reports the address of the socket, so this looks no name up.
    val address = InetAddress.getByName(peer)
    return if (address.isLoopbackAddress || address.isSiteLocalAddress) proxied else peer
}

private fun resourceText(path: String): String = checkNotNull(
    Thread.currentThread().contextClassLoader.getResource(path),
) { "Resource not found: $path" }.readText()

private fun openApiSpec(): String = resourceText("openapi/mappinglens-api.yaml")

// The spec is authored in YAML; /openapi.json serves the same document as real JSON. Converted once.
private val openApiJsonCache: String by lazy {
    Json.encodeToString(JsonElement.serializer(), yamlToJsonElement(Yaml().load(openApiSpec())))
}

private fun openApiJson(): String = openApiJsonCache

/** The build writes the version into the spec, so the spec and /health cannot differ. */
private val programVersion: String by lazy {
    Json.parseToJsonElement(openApiJson()).jsonObject.getValue("info").jsonObject.getValue("version").jsonPrimitive.content
}

private fun yamlToJsonElement(node: Any?): JsonElement = when (node) {
    null -> JsonNull
    is Map<*, *> -> JsonObject(node.entries.associate { (k, v) -> k.toString() to yamlToJsonElement(v) })
    is List<*> -> JsonArray(node.map { yamlToJsonElement(it) })
    is Boolean -> JsonPrimitive(node)
    is Number -> JsonPrimitive(node)
    else -> JsonPrimitive(node.toString())
}
