package com.eventconductor.intellij

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * How the IDE gets an OAuth2 access token for a remote engine:
 *
 * - **client credentials** — a service account (token URI + client id + secret): no person involved;
 * - **authorization code + PKCE** — a person logs in in the browser; the redirect comes back to a one-shot
 *   listener on 127.0.0.1 (RFC 8252), and the refresh token is kept so the next calls need no browser.
 *
 * Tokens are cached in memory until shortly before they expire; secrets and refresh tokens live in the IDE's
 * PasswordSafe, never in settings.
 */
internal object OAuth2 {

    data class Config(val tokenUri: String, val clientId: String, val scope: String? = null, val authorizeUri: String? = null) {
        init {
            for (uri in listOfNotNull(tokenUri, authorizeUri)) {
                val parsed = try { URI(uri) } catch (e: Exception) { throw IllegalArgumentException("Invalid URL: $uri") }
                val loopback = parsed.host in setOf("localhost", "127.0.0.1", "[::1]", "::1")
                require(parsed.scheme == "https" || (parsed.scheme == "http" && loopback)) {
                    "OAuth2 endpoints must use HTTPS (plain HTTP only on localhost): $uri"
                }
            }
            require(clientId.isNotBlank()) { "The OAuth2 client id is empty." }
        }
    }

    /** An access token and when it stops being usable; [refreshToken] when the server issued one. */
    data class Token(val accessToken: String, val expiresAt: Instant, val refreshToken: String? = null)

    class OAuth2Exception(message: String) : RuntimeException(message)

    private val MAPPER = ObjectMapper()
    private val RANDOM = SecureRandom()
    private val cache = ConcurrentHashMap<String, Token>()
    internal var clock: Clock = Clock.systemUTC()
    private val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(10)).build()

    /** A cached token is used until this long before it expires. */
    private val MARGIN: Duration = Duration.ofSeconds(30)

    private fun usable(token: Token?) = token != null && clock.instant().isBefore(token.expiresAt.minus(MARGIN))

    /** Forgets cached tokens (after a 401, or when the configuration changes). */
    fun forget() = cache.clear()

    /** A client-credentials access token, cached until it nearly expires. */
    fun clientCredentials(config: Config, clientSecret: String): String {
        val key = "cc|${config.tokenUri}|${config.clientId}|${config.scope}"
        cache[key]?.takeIf(::usable)?.let { return it.accessToken }
        val form = mutableMapOf("grant_type" to "client_credentials")
        config.scope?.takeIf { it.isNotBlank() }?.let { form["scope"] = it }
        val token = tokenRequest(config, form, clientSecret)
        cache[key] = token
        return token.accessToken
    }

    /**
     * A token for a person: the cached one, else a refresh with [storedRefreshToken], else a browser login.
     * [saveRefreshToken] keeps the newest refresh token (null clears it).
     */
    fun authorizationCode(config: Config, clientSecret: String?, storedRefreshToken: String?,
                          saveRefreshToken: (String?) -> Unit, browse: (URI) -> Unit,
                          timeout: Duration = Duration.ofMinutes(3)): String {
        val key = "ac|${config.tokenUri}|${config.clientId}|${config.scope}"
        cache[key]?.takeIf(::usable)?.let { return it.accessToken }
        if (storedRefreshToken != null) {
            try {
                val refreshed = tokenRequest(config, mapOf("grant_type" to "refresh_token", "refresh_token" to storedRefreshToken),
                    clientSecret)
                saveRefreshToken(refreshed.refreshToken ?: storedRefreshToken)
                cache[key] = refreshed
                return refreshed.accessToken
            } catch (e: OAuth2Exception) {
                saveRefreshToken(null) // expired or revoked: log in again
            }
        }
        val token = browserLogin(config, clientSecret, browse, timeout)
        saveRefreshToken(token.refreshToken)
        cache[key] = token
        return token.accessToken
    }

    /** PKCE (RFC 7636): a random verifier and its S256 challenge. */
    fun pkce(): Pair<String, String> {
        val bytes = ByteArray(32).also(RANDOM::nextBytes)
        val verifier = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        return verifier to challenge(verifier)
    }

    fun challenge(verifier: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    fun authorizeUrl(config: Config, redirectUri: String, state: String, challenge: String): URI {
        val authorize = config.authorizeUri ?: throw IllegalArgumentException("The OAuth2 authorization URL is not set.")
        val query = form(listOfNotNull("response_type" to "code", "client_id" to config.clientId, "redirect_uri" to redirectUri,
            config.scope?.takeIf { it.isNotBlank() }?.let { "scope" to it }, "state" to state,
            "code_challenge" to challenge, "code_challenge_method" to "S256").toMap())
        return URI(authorize + (if (authorize.contains('?')) "&" else "?") + query)
    }

    private fun browserLogin(config: Config, clientSecret: String?, browse: (URI) -> Unit, timeout: Duration): Token {
        val (verifier, challenge) = pkce()
        val state = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also(RANDOM::nextBytes))
        val result = CompletableFuture<Map<String, String>>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/callback") { exchange ->
            val params = parseQuery(exchange.requestURI.rawQuery)
            val ok = params["state"] == state && params["code"] != null
            val page = if (ok) "Logged in to EventConductor. You can close this tab and go back to the IDE."
                else "EventConductor login failed: ${params["error_description"] ?: params["error"] ?: "unexpected answer"}."
            val bytes = "<!DOCTYPE html><meta charset=utf-8><title>EventConductor</title><p>${escape(page)}</p>".toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
            exchange.sendResponseHeaders(if (ok) 200 else 400, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            if (params["state"] == state) result.complete(params) // a request with another state is not ours: keep waiting
        }
        server.start()
        try {
            val redirect = "http://127.0.0.1:${server.address.port}/callback"
            browse(authorizeUrl(config, redirect, state, challenge))
            val params = try { result.get(timeout.toMillis(), TimeUnit.MILLISECONDS) }
                catch (e: TimeoutException) { throw OAuth2Exception("The browser login did not finish in ${timeout.toMinutes()} minutes.") }
            val code = params["code"] ?: throw OAuth2Exception("Login refused: ${params["error_description"] ?: params["error"] ?: "no code"}.")
            return tokenRequest(config, mapOf("grant_type" to "authorization_code", "code" to code, "redirect_uri" to redirect,
                "code_verifier" to verifier), clientSecret)
        } finally {
            server.stop(0)
        }
    }

    /** POSTs a token request; a confidential client authenticates with Basic (client_secret_basic), a public one sends client_id. */
    internal fun tokenRequest(config: Config, params: Map<String, String>, clientSecret: String?): Token {
        val body = params.toMutableMap()
        val builder = HttpRequest.newBuilder(URI(config.tokenUri)).timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json")
        if (clientSecret.isNullOrEmpty()) body["client_id"] = config.clientId
        else builder.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(
            "${enc(config.clientId)}:${enc(clientSecret)}".toByteArray(Charsets.UTF_8)))
        val response = try {
            http.send(builder.POST(HttpRequest.BodyPublishers.ofString(form(body))).build(), HttpResponse.BodyHandlers.ofString())
        } catch (e: java.io.IOException) {
            throw OAuth2Exception("Cannot reach the OAuth2 token endpoint ${config.tokenUri}.")
        }
        return parseToken(response.statusCode(), response.body())
    }

    internal fun parseToken(status: Int, body: String): Token {
        val json = try { MAPPER.readTree(body) } catch (e: Exception) { null }
        if (status !in 200..299) {
            val why = json?.path("error_description")?.asText(null) ?: json?.path("error")?.asText(null) ?: "HTTP $status"
            throw OAuth2Exception("The OAuth2 server refused the token request: $why")
        }
        val access = json?.path("access_token")?.asText(null)?.takeIf { it.isNotBlank() }
            ?: throw OAuth2Exception("The OAuth2 server returned no access_token.")
        if (access.any { it == '\r' || it == '\n' }) throw OAuth2Exception("The OAuth2 server returned an invalid access_token.")
        val expiresIn = json.path("expires_in").asLong(300).coerceAtLeast(1)
        return Token(access, clock.instant().plusSeconds(expiresIn), json.path("refresh_token").asText(null))
    }

    private fun enc(value: String) = URLEncoder.encode(value, Charsets.UTF_8)
    private fun form(values: Map<String, String>) = values.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    internal fun parseQuery(raw: String?): Map<String, String> = raw.orEmpty().split('&').filter { it.isNotEmpty() }
        .associate { part ->
            val i = part.indexOf('=')
            if (i < 0) URLDecoder.decode(part, Charsets.UTF_8) to ""
            else URLDecoder.decode(part.substring(0, i), Charsets.UTF_8) to URLDecoder.decode(part.substring(i + 1), Charsets.UTF_8)
        }
}
