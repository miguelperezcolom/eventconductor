package com.eventconductor.intellij

import com.intellij.notification.NotificationType
import com.sun.net.httpserver.HttpServer
import junit.framework.TestCase
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

/** Deploy to engine: the id a file deploys as, the engine's answers, and the OAuth2 flows behind a remote engine. */
class DeploymentsTest : TestCase() {

    override fun tearDown() { OAuth2.forget(); OAuth2.clock = Clock.systemUTC(); super.tearDown() }

    fun testTheIdIsTheDeclaredOneElseTheFileName() {
        assertEquals("hotel-booking", Deployments.idFor("reserva.ec.yaml", "id: hotel-booking\nname: Reserva\nsteps: []\n"))
        assertEquals("quoted", Deployments.idFor("x.ec", "name: X\nid: \"quoted\"  # comment\nsteps: []\n"))
        assertEquals("from-json", Deployments.idFor("x.ec", """{"name":"X","id":"from-json","steps":[]}"""))
        assertEquals("reserva", Deployments.idFor("reserva.ec.yaml", "name: Reserva\nsteps:\n  - id: start\n"))
        assertEquals("hola-mundo", Deployments.idFor("hola mundo.workflow.yaml", "name: X\n"))
        assertEquals("test", Deployments.idFor("test.ec", "name: X\n"))
    }

    fun testANestedIdIsNotTheDefinitionsId() {
        // Step ids are indented: only a top-level id names the definition.
        assertEquals("flow", Deployments.idFor("flow.ec.yaml", "name: X\nsteps:\n  - id: start\n    type: START\n"))
    }

    fun testADeploymentAnswerIsReadIntoAResult() {
        val created = TryStepClient.deployResult(201,
            """{"id":"hola","name":"Hola","version":1,"previousVersion":null,"created":true,"changed":true,"status":"ACTIVE"}""")
        assertEquals(Deployments.Result.Deployed("hola", "Hola", 1, null, true, true, "ACTIVE"), created)
        val (message, type) = Deployments.describe(created, "https://engine.example.com/")
        assertTrue(message, message.contains("version 1 (new)"))
        assertEquals(NotificationType.INFORMATION, type)
        val unchanged = TryStepClient.deployResult(200,
            """{"id":"hola","name":"Hola","version":3,"previousVersion":3,"created":false,"changed":false,"status":"ACTIVE"}""")
        assertTrue(Deployments.describe(unchanged, "e").first.contains("unchanged"))
    }

    fun testValidationProblemsAreListed() {
        val invalid = TryStepClient.deployResult(400,
            """{"detail":"Workflow definition file 'x' is invalid:\n/steps/1/type: bad","problems":["/steps/1/type: bad","/retires: unknown"]}""")
        invalid as Deployments.Result.Invalid
        assertEquals(listOf("/steps/1/type: bad", "/retires: unknown"), invalid.problems)
        val (message, type) = Deployments.describe(invalid, "e")
        assertTrue(message.contains("• /retires: unknown"))
        assertEquals(NotificationType.ERROR, type)
    }

    fun testRefusalsSayWhatToDo() {
        fun refusal(status: Int, body: String = "") = try { TryStepClient.deployResult(status, body); null }
            catch (e: TryStepClient.EngineException) { e.message }
        assertTrue(refusal(404)!!.contains("workflow.deployment.enabled"))
        assertTrue(refusal(401)!!.contains("Configure Test Engine"))
        assertTrue(refusal(403)!!.contains("required-roles"))
        assertEquals("managed by git", refusal(409, """{"detail":"managed by git"}"""))
        assertTrue(refusal(302)!!.contains("redirects"))
    }

    fun testCredentialsNeedHttpsExceptOnLoopback() {
        try { TryStepClient("http://engine.example.com", null, null, authorizationSupplier = { "Bearer x" }); fail() }
        catch (expected: IllegalArgumentException) {}
        TryStepClient("http://127.0.0.1:8080", null, null, authorizationSupplier = { "Bearer x" })
    }

    fun testDeployPutsTheTextWithTheSuppliedToken() {
        val seen = mutableMapOf<String, String>()
        val server = server { exchange ->
            seen["method"] = exchange.requestMethod
            seen["path"] = exchange.requestURI.path
            seen["auth"] = exchange.requestHeaders.getFirst("Authorization") ?: ""
            seen["body"] = exchange.requestBody.readAllBytes().decodeToString()
            reply(exchange, 201, """{"id":"hola","name":"Hola","version":1,"created":true,"changed":true,"status":"ACTIVE"}""")
        }
        try {
            val calls = AtomicInteger()
            val client = TryStepClient("http://127.0.0.1:${server.address.port}/", null, null,
                authorizationSupplier = { "Bearer t" + calls.incrementAndGet() })
            val result = client.deploy("hola", "name: Hola\nsteps: []\n")
            assertTrue(result is Deployments.Result.Deployed)
            assertEquals("PUT", seen["method"]); assertEquals("/workflow/api/definitions/hola", seen["path"])
            assertEquals("Bearer t1", seen["auth"]); assertEquals("name: Hola\nsteps: []\n", seen["body"])
        } finally { server.stop(0) }
    }

    // --- OAuth2 ---------------------------------------------------------------------------------

    fun testPkceMatchesTheRfcExample() {
        // RFC 7636, appendix B.
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", OAuth2.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
        val (verifier, challenge) = OAuth2.pkce()
        assertEquals(OAuth2.challenge(verifier), challenge)
    }

    fun testEndpointsMustBeHttps() {
        try { OAuth2.Config("http://idp.example.com/token", "c"); fail() } catch (expected: IllegalArgumentException) {}
        OAuth2.Config("https://idp.example.com/token", "c")
        OAuth2.Config("http://127.0.0.1:9000/token", "c")
    }

    fun testClientCredentialsAreCachedUntilTheyNearlyExpire() {
        val requests = mutableListOf<Map<String, String>>()
        val server = server { exchange ->
            val form = OAuth2.parseQuery(exchange.requestBody.readAllBytes().decodeToString())
            requests += form + ("auth" to (exchange.requestHeaders.getFirst("Authorization") ?: ""))
            reply(exchange, 200, """{"access_token":"tok-${requests.size}","expires_in":120,"token_type":"Bearer"}""")
        }
        try {
            var now = Instant.parse("2026-12-12T10:00:00Z")
            OAuth2.clock = object : Clock() {
                override fun instant() = now
                override fun getZone() = ZoneOffset.UTC
                override fun withZone(zone: java.time.ZoneId?) = this
            }
            val config = OAuth2.Config("http://127.0.0.1:${server.address.port}/token", "ci", "eventconductor.deploy")
            assertEquals("tok-1", OAuth2.clientCredentials(config, "s3cret"))
            assertEquals("tok-1", OAuth2.clientCredentials(config, "s3cret"))
            now = now.plusSeconds(100) // within the 30 s margin of expiry
            assertEquals("tok-2", OAuth2.clientCredentials(config, "s3cret"))
            assertEquals("client_credentials", requests[0]["grant_type"])
            assertEquals("eventconductor.deploy", requests[0]["scope"])
            assertEquals("Basic " + Base64.getEncoder().encodeToString("ci:s3cret".toByteArray()), requests[0]["auth"])
        } finally { server.stop(0) }
    }

    fun testARefusedTokenRequestSaysWhy() {
        try { OAuth2.parseToken(401, """{"error":"invalid_client","error_description":"Bad secret"}"""); fail() }
        catch (e: OAuth2.OAuth2Exception) { assertTrue(e.message!!.contains("Bad secret")) }
        try { OAuth2.parseToken(200, """{"token_type":"Bearer"}"""); fail() } catch (expected: OAuth2.OAuth2Exception) {}
    }

    fun testBrowserLoginWithPkceAndThenTheRefreshToken() {
        val issued = mutableListOf<Map<String, String>>()
        val server = server { exchange ->
            val form = OAuth2.parseQuery(exchange.requestBody.readAllBytes().decodeToString())
            issued += form
            when (form["grant_type"]) {
                "authorization_code" -> {
                    val ok = form["code"] == "the-code" && form["code_verifier"]?.let { OAuth2.challenge(it) } == lastChallenge
                    if (ok) reply(exchange, 200, """{"access_token":"user-token","expires_in":1,"refresh_token":"r1"}""")
                    else reply(exchange, 400, """{"error":"invalid_grant"}""")
                }
                "refresh_token" -> reply(exchange, 200, """{"access_token":"refreshed","expires_in":300,"refresh_token":"r2"}""")
                else -> reply(exchange, 400, """{"error":"unsupported_grant_type"}""")
            }
        }
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val config = OAuth2.Config("$base/token", "ide", "openid", "$base/auth")
            var refresh: String? = null
            val browser = HttpClient.newHttpClient()
            val token = OAuth2.authorizationCode(config, null, null, { refresh = it }, { uri ->
                // The "browser": the IdP redirects straight back with a code and the state it was given.
                val query = OAuth2.parseQuery(uri.rawQuery)
                assertEquals("S256", query["code_challenge_method"])
                assertEquals("ide", query["client_id"])
                lastChallenge = query["code_challenge"]
                val back = URI(query["redirect_uri"] + "?code=the-code&state=" + query["state"])
                Thread { browser.send(HttpRequest.newBuilder(back).GET().build(), HttpResponse.BodyHandlers.discarding()) }.start()
            })
            assertEquals("user-token", token)
            assertEquals("r1", refresh)
            assertEquals("ide", issued[0]["client_id"]) // a public client: no secret, client_id in the form
            // The token expired at once (1 s, inside the margin): the refresh token is used, no browser.
            val again = OAuth2.authorizationCode(config, null, refresh, { refresh = it }, { fail("no browser expected") })
            assertEquals("refreshed", again)
            assertEquals("r2", refresh)
        } finally { server.stop(0) }
    }

    private var lastChallenge: String? = null

    private fun server(handler: (com.sun.net.httpserver.HttpExchange) -> Unit): HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/") { exchange -> handler(exchange) }
            start()
        }

    private fun reply(exchange: com.sun.net.httpserver.HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}
