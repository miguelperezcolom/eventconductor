package com.eventconductor.intellij

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * The transport of "try a step": `POST {engine}/workflow/api/try/step` (or `try/poll` for a polling trigger) with the configured credentials, never
 * following a redirect (which would carry them elsewhere), refusing credentials over plain HTTP except to
 * localhost, and turning the engine's refusals into what to do about them.
 *
 * @param authorization an `Authorization` header value, or null
 * @param apiKey        an `X-Api-Key` header value, or null
 */
internal class TryStepClient(engineUrl: String, private val authorization: String?, private val apiKey: String?,
                             private val timeout: Duration = Duration.ofSeconds(120)) {

    class EngineException(message: String, val status: Int? = null) : RuntimeException(message)

    val endpoint: URI = endpoint(engineUrl)

    init {
        val loopback = endpoint.host in setOf("localhost", "127.0.0.1", "[::1]", "::1")
        if ((authorization != null || apiKey != null) && endpoint.scheme != "https" && !loopback) {
            throw IllegalArgumentException("Engine authentication requires HTTPS, except on localhost.")
        }
        if (listOfNotNull(authorization, apiKey).any { it.contains('\r') || it.contains('\n') }) {
            throw IllegalArgumentException("Invalid engine credential.")
        }
    }

    private val client: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(10)).build()

    /** @param target `step` (`/workflow/api/try/step`) or `poll` (`/workflow/api/try/poll`) */
    fun tryStep(body: String, target: String = "step"): JsonNode {
        require(target == "step" || target == "poll") { "Unknown try target '$target'." }
        val request = HttpRequest.newBuilder(endpoint.resolve("workflow/api/try/$target")).timeout(timeout)
            .header("Content-Type", "application/json").header("Accept", "application/json")
            .apply { authorization?.let { header("Authorization", it) } }
            .apply { apiKey?.let { header("X-Api-Key", it) } }
            .POST(HttpRequest.BodyPublishers.ofString(body)).build()
        val response = try {
            client.send(request, HttpResponse.BodyHandlers.ofString())
        } catch (e: java.net.http.HttpTimeoutException) {
            throw EngineException("The engine did not answer in ${timeout.seconds} s.")
        } catch (e: java.io.IOException) {
            throw EngineException("Cannot reach the test engine at $endpoint. Check its address and availability.")
        }
        val status = response.statusCode()
        val parsed = try { MAPPER.readTree(response.body()) } catch (e: Exception) { null }
        val detail = parsed?.path("detail")?.takeIf { it.isTextual }?.asText()
        when {
            status in 300..399 -> throw EngineException("Engine redirects are not followed. Configure the final engine URL.", status)
            status == 404 -> throw EngineException("Trying a step is unavailable. Update the engine and enable" +
                " workflow.try.enabled=true on a development engine.", status)
            status == 401 -> throw EngineException("Engine access denied. Check the test engine's credentials" +
                " (EventConductor: Configure Test Engine).", status)
            status == 403 -> throw EngineException(detail ?: "The engine refused the try: the connection's identity" +
                " needs a role in workflow.try.required-roles.", status)
            status !in 200..299 -> throw EngineException(detail ?: "Engine request failed (HTTP $status).", status)
            parsed == null || !parsed.path("outcome").isTextual -> throw EngineException("The engine returned an invalid try result.")
        }
        return parsed!!
    }

    companion object {
        private val MAPPER = ObjectMapper()

        /** The engine's base URL, without `/workflow/api`, credentials, query or fragment. */
        fun endpoint(value: String): URI {
            val uri = try { URI(value.trim()) } catch (e: Exception) { throw IllegalArgumentException("Enter a full HTTP(S) engine URL.") }
            if (uri.scheme !in setOf("http", "https") || uri.host == null || uri.userInfo != null || uri.query != null || uri.fragment != null) {
                throw IllegalArgumentException("Use an HTTP(S) engine URL without credentials, query parameters or a fragment.")
            }
            val path = (uri.path ?: "").replace(Regex("/workflow/api/?$"), "").trimEnd('/') + "/"
            return URI(uri.scheme, null, uri.host, uri.port, path, null, null)
        }
    }
}
