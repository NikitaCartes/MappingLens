package xyz.nikitacartes.mappinglens.routes

import xyz.nikitacartes.mappinglens.model.ApiError
import xyz.nikitacartes.mappinglens.service.DiffService
import xyz.nikitacartes.mappinglens.service.VersionService
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

/** Above the number of source files in a version, so a patch without a `limit` holds every changed file. */
private const val MAX_PATCH_FILES = 50000

fun Route.diffRoutes(diffService: DiffService, versionService: VersionService) {
    get("/api/v1/diff") {
        val (from, to) = call.versionPair() ?: return@get
        val namespace = call.request.queryParameters["namespace"] ?: "mojmap"
        val type = call.request.queryParameters["type"] ?: "all"
        val pkg = call.request.queryParameters["package"]?.replace('.', '/')
        val changeType = call.request.queryParameters["changeType"] ?: "all"
        if (!call.ensureOneOf("namespace", namespace, setOf("yarn", "mojmap", "intermediary"))) return@get
        if (!call.ensureOneOf("type", type, setOf("class", "method", "field", "all"))) return@get
        if (!call.ensureOneOf("changeType", changeType, setOf("added", "removed", "renamed", "access", "all"))) return@get
        val limit = call.intQuery("limit", 100, 1, 5000) ?: return@get
        // `includeSynthetic` mirrors `search` with the opposite default: true keeps the current
        // behavior (lambda$ bodies listed), false drops display-name `lambda$` rows from
        // added/removed/renamed.
        val includeSynthetic = call.booleanQuery("includeSynthetic", true) ?: return@get
        // `class=` targets single classes (member-precise, summary matches /diff/files); repeat it
        // to diff several classes at once. `package=` is a package-path prefix over the whole diff.
        // class= wins when both are given.
        val classes = call.request.queryParameters.getAll("class").orEmpty().filter { it.isNotBlank() }.map(::normalizeClassName)
        if (classes.size > 25) {
            call.respond(HttpStatusCode.BadRequest, ApiError("invalid_query", "At most 25 'class' parameters per request", 400)); return@get
        }
        if (!call.versionsKnown(versionService, from, to)) return@get
        if (classes.size == 1) {
            call.respond(diffService.diffClass(from, to, namespace, classes.single(), type, changeType, limit, includeSynthetic)); return@get
        }
        if (classes.size > 1) {
            call.respond(diffService.diffClasses(from, to, namespace, classes, type, changeType, limit, includeSynthetic)); return@get
        }
        call.respond(diffService.diff(from, to, namespace, type, pkg, changeType, limit, includeSynthetic))
    }
    get("/api/v1/diff/files") {
        val (from, to) = call.versionPair() ?: return@get
        val namespace = call.request.queryParameters["namespace"] ?: "mojmap"
        if (!call.ensureOneOf("namespace", namespace, setOf("yarn", "mojmap"))) return@get
        if (!call.sourcesComparable(versionService, from, to, namespace)) return@get
        val path = call.request.queryParameters["file"] ?: call.request.queryParameters["path"]
        val format = call.request.queryParameters["format"] ?: "json"
        if (!call.ensureOneOf("format", format, setOf("json", "patch", "git"))) return@get
        if (format == "patch" || format == "git") {
            val context = call.intQuery("context", 3, 0, 20) ?: return@get
            val limit = call.intQuery("limit", MAX_PATCH_FILES, 1, MAX_PATCH_FILES) ?: return@get
            val function = call.request.queryParameters["function"]
            val ignoreWhitespace = call.booleanQuery("ignoreWhitespace", false) ?: return@get
            val patch = diffService.diffPatch(from, to, namespace, path, function, context, limit, ignoreWhitespace)
            call.respondText(patch.patch, ContentType.parse("text/x-diff"))
            return@get
        }
        val lines = call.booleanQuery("lines", false) ?: return@get
        call.respond(diffService.diffFiles(from, to, namespace, path, lines))
    }
    get("/api/v1/diff/patch") {
        val (from, to) = call.versionPair() ?: return@get
        val namespace = call.request.queryParameters["namespace"] ?: "mojmap"
        if (!call.ensureOneOf("namespace", namespace, setOf("yarn", "mojmap"))) return@get
        if (!call.sourcesComparable(versionService, from, to, namespace)) return@get
        val path = call.request.queryParameters["file"] ?: call.request.queryParameters["path"]
        val function = call.request.queryParameters["function"]
        val context = call.intQuery("context", 3, 0, 20) ?: return@get
        val limit = call.intQuery("limit", MAX_PATCH_FILES, 1, MAX_PATCH_FILES) ?: return@get
        val ignoreWhitespace = call.booleanQuery("ignoreWhitespace", false) ?: return@get
        val format = call.request.queryParameters["format"] ?: "patch"
        if (!call.ensureOneOf("format", format, setOf("json", "patch", "git"))) return@get
        val patch = diffService.diffPatch(from, to, namespace, path, function, context, limit, ignoreWhitespace)
        if (format == "json") {
            call.respond(patch)
        } else {
            call.respondText(patch.patch, ContentType.parse("text/x-diff"))
        }
    }
}

/**
 * False after answering 404 or 422. The source files are compared by path in one namespace, so a
 * version without that namespace would report every file of the other version as added.
 */
internal suspend fun ApplicationCall.sourcesComparable(
    versionService: VersionService,
    from: String,
    to: String,
    namespace: String,
): Boolean {
    if (!versionsKnown(versionService, from, to)) return false
    val without = listOf(from, to).firstOrNull { version ->
        val info = versionService.getVersion(version)
        (if (namespace == "yarn") info?.hasYarn else info?.hasMojmap) != true
    } ?: return true
    respond(HttpStatusCode.UnprocessableEntity, ApiError("namespace_unavailable", "Version $without has no $namespace mappings", 422))
    return false
}
