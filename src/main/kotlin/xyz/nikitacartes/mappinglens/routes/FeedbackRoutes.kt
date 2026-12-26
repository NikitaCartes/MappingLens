package xyz.nikitacartes.mappinglens.routes

import xyz.nikitacartes.mappinglens.model.ApiError
import xyz.nikitacartes.mappinglens.model.Feedback
import io.ktor.http.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.slf4j.LoggerFactory
import java.time.Instant

private const val MAX_CHARS = 20_000

/** logback-requests.xml writes the lines of this logger to a file. */
private val feedbackLog = LoggerFactory.getLogger("feedback")

fun Route.feedbackRoutes() {
    post("/api/v1/feedback") {
        val body = runCatching { call.receive<Feedback>() }.getOrNull()
        val example = body?.example
        if (body == null || body.feature.isBlank() || body.reason.isBlank() || body.explanation.isBlank() ||
            example is JsonPrimitive && example.contentOrNull.isNullOrBlank()
        ) {
            call.respond(HttpStatusCode.BadRequest, ApiError("invalid_body", "Expected {feature, reason, explanation, example}, and none of them empty", 400)); return@post
        }
        val time = mapOf("time" to JsonPrimitive(Instant.now().toString()))
        val line = JsonObject(time + Json.encodeToJsonElement(body).jsonObject).toString()
        if (line.length > MAX_CHARS) {
            call.respond(HttpStatusCode.BadRequest, ApiError("invalid_body", "At most $MAX_CHARS characters per request", 400)); return@post
        }
        feedbackLog.info(line)
        call.respond(HttpStatusCode.NoContent)
    }
}
