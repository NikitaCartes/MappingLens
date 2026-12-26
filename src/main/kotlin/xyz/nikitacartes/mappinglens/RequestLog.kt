package xyz.nikitacartes.mappinglens

import io.ktor.server.application.*
import io.ktor.server.plugins.calllogging.*
import io.ktor.server.request.*
import io.ktor.server.routing.*
import io.ktor.util.*
import org.slf4j.LoggerFactory

private val ENDPOINT = AttributeKey<String>("RequestLogEndpoint")
private val BODY = AttributeKey<String>("RequestLogBody")
private const val MAX_BODY = 500

/**
 * Writes one line for each request to the logger `requests`: the milliseconds, the status, the endpoint,
 * the URL with the parameters, and the start of the body, with a tab between them. The health check of the
 * container asks two times a minute, so it is left out. docker/top-requests.sh reads these lines.
 */
fun Application.installRequestLog() {
    monitor.subscribe(RoutingRoot.RoutingCallStarted) { call ->
        // "/(RateLimit default)/api/v1/source/{version}/(method:GET)": the parts in parentheses are no path.
        val path = call.route.toString().split('/').filter { it.isNotEmpty() && !it.startsWith("(") }
        call.attributes.put(ENDPOINT, path.joinToString("/", "/"))
    }
    receivePipeline.intercept(ApplicationReceivePipeline.After) { body ->
        call.attributes.put(BODY, body.toString().take(MAX_BODY).replace(Regex("\\p{Cntrl}"), " "))
    }
    install(CallLogging) {
        logger = LoggerFactory.getLogger("requests")
        filter { it.request.path() != "/health" }
        format { call ->
            val method = call.request.httpMethod.value
            listOf(
                call.processingTimeMillis(),
                call.response.status()?.value ?: "-",
                "$method ${call.attributes.getOrNull(ENDPOINT) ?: "unknown"}",
                call.request.uri,
                call.attributes.getOrNull(BODY)?.let { "${call.request.contentLength() ?: "?"} bytes: $it" } ?: "",
            ).joinToString("\t")
        }
    }
}
