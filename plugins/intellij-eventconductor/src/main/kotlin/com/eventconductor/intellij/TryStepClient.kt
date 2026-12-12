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
 * @param authorizationSupplier an `Authorization` value computed for each request (an OAuth2 token that is
 *                      refreshed when it expires); takes the place of [authorization] when set
 */
internal class TryStepClient(engineUrl: String, private val authorization: String?, private val apiKey: String?,
                             private val timeout: Duration = Duration.ofSeconds(120),
                             private val authorizationSupplier: (() -> String?)? = null) {

    class EngineException(message: String, val status: Int? = null) : RuntimeException(message)

    val endpoint: URI = endpoint(engineUrl)

    init {
        val loopback = endpoint.host in setOf("localhost", "127.0.0.1", "[::1]", "::1")
        if ((authorization != null || apiKey != null || authorizationSupplier != null) && endpoint.scheme != "https" && !loopback) {
            throw IllegalArgumentException("Engine authentication requires HTTPS, except on localhost.")
        }
        if (listOfNotNull(authorization, apiKey).any { it.contains('\r') || it.contains('\n') }) {
            throw IllegalArgumentException("Invalid engine credential.")
        }
    }

    private fun authorizationHeader(): String? {
        val value = authorizationSupplier?.invoke() ?: authorization
        if (value != null && (value.contains('\r') || value.contains('\n'))) throw IllegalArgumentException("Invalid engine credential.")
        return value
    }

    private val client: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(10)).build()

    /** @param target `step` (`/workflow/api/try/step`) or `poll` (`/workflow/api/try/poll`) */
    fun tryStep(body: String, target: String = "step"): JsonNode {
        require(target == "step" || target == "poll") { "Unknown try target '$target'." }
        val request = HttpRequest.newBuilder(endpoint.resolve("workflow/api/try/$target")).timeout(timeout)
            .header("Content-Type", "application/json").header("Accept", "application/json")
            .apply { authorizationHeader()?.let { header("Authorization", it) } }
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

    /**
     * The REST API the graph editor's execution dock reads and commands: `{engine}/workflow/api/<path>`,
     * with the same credentials, redirect and HTTPS rules as a try. A 2xx without a JSON body is an
     * error, as are responses over [maxBytes].
     */
    fun api(method: String, path: String, body: String? = null, timeout: Duration = Duration.ofSeconds(15),
            maxBytes: Int = 4_194_304): JsonNode {
        require(method == "GET" || method == "POST") { "Unsupported method $method." }
        if (body != null && body.toByteArray(Charsets.UTF_8).size > maxBytes) throw EngineException("Test input is too large.")
        val builder = HttpRequest.newBuilder(endpoint.resolve("workflow/api/$path")).timeout(timeout)
            .header("Accept", "application/json")
            .apply { authorizationHeader()?.let { header("Authorization", it) } }
            .apply { apiKey?.let { header("X-Api-Key", it) } }
        val request = if (method == "POST") builder.header("Content-Type", "application/json")
            .POST(body?.let { HttpRequest.BodyPublishers.ofString(it) } ?: HttpRequest.BodyPublishers.noBody()).build()
            else builder.GET().build()
        val response = try {
            client.send(request, HttpResponse.BodyHandlers.ofInputStream())
        } catch (e: java.net.http.HttpTimeoutException) {
            throw EngineException("Engine request timed out. The execution may still be running.")
        } catch (e: java.io.IOException) {
            throw EngineException("Cannot reach the test engine at $endpoint. Check its address and availability.")
        }
        val status = response.statusCode()
        val bytes = response.body().use { input ->
            val data = input.readNBytes(maxBytes + 1)
            if (data.size > maxBytes) throw EngineException("Engine response is too large. Open the engine console for the complete history.")
            data
        }
        return apiResult(path, status, bytes)
    }

    /**
     * Deploys a workflow definition: `PUT {engine}/workflow/api/definitions/{id}` with the document's text as
     * written. The engine validates and versions it as an import would; see [deployResult].
     */
    fun deploy(id: String, document: String): Deployments.Result {
        require(Deployments.ID.matches(id)) { "Invalid definition id '$id'." }
        val request = HttpRequest.newBuilder(endpoint.resolve("workflow/api/definitions/$id")).timeout(Duration.ofSeconds(60))
            .header("Content-Type", "application/yaml; charset=utf-8").header("Accept", "application/json")
            .apply { authorizationHeader()?.let { header("Authorization", it) } }
            .apply { apiKey?.let { header("X-Api-Key", it) } }
            .PUT(HttpRequest.BodyPublishers.ofString(document)).build()
        val response = try {
            client.send(request, HttpResponse.BodyHandlers.ofString())
        } catch (e: java.net.http.HttpTimeoutException) {
            throw EngineException("The engine did not answer the deployment in 60 s.")
        } catch (e: java.io.IOException) {
            throw EngineException("Cannot reach the engine at $endpoint. Check its address and availability.")
        }
        return deployResult(response.statusCode(), response.body())
    }

    companion object {
        private val MAPPER = ObjectMapper()

        /** A deployment response: the version deployed, the validation problems (400), or what to do about a refusal. */
        fun deployResult(status: Int, body: String): Deployments.Result {
            val parsed = try { if (body.isBlank()) null else MAPPER.readTree(body) } catch (e: Exception) { null }
            val detail = parsed?.path("detail")?.takeIf { it.isTextual }?.asText()
            return when {
                status in 200..299 && parsed != null && parsed.path("version").isInt -> Deployments.Result.Deployed(
                    parsed.path("id").asText(), parsed.path("name").asText(), parsed.path("version").asInt(),
                    parsed.path("previousVersion").takeIf { it.isInt }?.asInt(), parsed.path("created").asBoolean(),
                    parsed.path("changed").asBoolean(true), parsed.path("status").asText("ACTIVE"))
                status == 400 -> Deployments.Result.Invalid(detail ?: "The engine refused the definition.",
                    parsed?.path("problems")?.takeIf { it.isArray }?.map { it.asText() } ?: listOfNotNull(detail))
                status in 300..399 -> throw EngineException("Engine redirects are not followed. Configure the final engine URL.", status)
                status == 404 -> throw EngineException(detail ?: "The engine has no deployment API: update it and set" +
                    " workflow.deployment.enabled=true.", status)
                status == 401 -> throw EngineException("The engine refused the credentials. Check them in" +
                    " EventConductor: Configure Test Engine (an API key, HTTP Basic or OAuth2).", status)
                status == 403 -> throw EngineException(detail ?: "Not allowed to deploy: the connection's identity needs" +
                    " workflow.deployment.required-roles / required-scopes.", status)
                status == 409 -> throw EngineException(detail ?: "The definition is managed by another source.", status)
                status in 200..299 -> throw EngineException("The engine returned an invalid deployment result.")
                else -> throw EngineException(detail ?: "Deployment failed (HTTP $status).", status)
            }
        }

        /** An engine API response turned into its JSON, or into an [EngineException] that says what to do (as VS Code does). */
        fun apiResult(path: String, status: Int, body: ByteArray): JsonNode {
            val parsed = try { if (body.isEmpty()) null else MAPPER.readTree(body) } catch (e: Exception) { null }
            val detail = parsed?.path("detail")?.takeIf { it.isTextual }?.asText()
            when {
                status in 300..399 -> throw EngineException("Engine redirects are not followed. Configure the final engine URL.", status)
                status == 403 && path == "test-runs" -> throw EngineException("The engine refused the test run. The connection's" +
                    " identity needs a role listed in workflow.test-runs.required-roles.", status)
                status == 429 -> throw EngineException(detail ?: "Too many requests: wait a minute and try again.", status)
                status == 401 || status == 403 -> throw EngineException("Engine access denied. Check the connection credentials" +
                    " and workflow permissions (EventConductor: Configure Test Engine).", status)
                status == 404 && path == "test-runs" -> throw EngineException("Test runs are unavailable. Update the engine and" +
                    " enable workflow.test-runs.enabled=true.", status)
                status !in 200..299 -> throw EngineException(detail ?: "Engine request failed (HTTP $status).", status)
                parsed == null || parsed.isMissingNode -> throw EngineException("The engine did not return JSON.")
            }
            return parsed!!
        }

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
