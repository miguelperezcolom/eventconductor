package com.eventconductor.intellij

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import junit.framework.TestCase
import java.net.InetAddress
import java.net.InetSocketAddress

/** The IDE half of the graph editor's execution dock: which requests a page's operations become, and what it refuses. */
class ExecutionHostTest : TestCase() {

    private val mapper = ObjectMapper()

    private class FakeEngine(val answers: (String, String, String?) -> JsonNode) : ExecutionHost.Engine {
        val calls = mutableListOf<Triple<String, String, String?>>()
        override val endpoint = "http://127.0.0.1:8080/"
        override fun call(method: String, path: String, body: String?): JsonNode {
            calls += Triple(method, path, body); return answers(method, path, body)
        }
    }

    private class FakeUi : ExecutionHost.Ui {
        val remembered = mutableListOf<ExecutionHost.RecentRun>()
        val notified = mutableListOf<String>()
        var copied: String? = null
        override fun loadVariables() = """{"bookingId":"B-1"}"""
        override fun copy(text: String) { copied = text }
        override fun askExecutionId(recent: List<ExecutionHost.RecentRun>) = recent.firstOrNull()?.id
        override fun notify(message: String) { notified += message }
        override fun recent() = remembered.toList()
        override fun remember(run: ExecutionHost.RecentRun) { remembered.add(0, run) }
    }

    private fun json(text: String): JsonNode = mapper.readTree(text)

    private fun graphOf(id: String, extra: String = "") =
        json("""{"process":{"id":"$id","status":"RUNNING"$extra},"definition":{"steps":[]},"steps":[]}""")

    private fun call(host: ExecutionHost, id: Int, op: String, args: String = "{}"): JsonNode =
        json(host.handle("""{"id":$id,"op":"$op","args":$args}""", "test.ec.yaml"))

    fun testStartAttachesTheDocumentsTheDefinitionRefersTo() {
        val engine = FakeEngine { _, path, _ -> if (path == "test-runs") json("""{"id":"run-1","status":"PENDING"}""") else graphOf("run-1") }
        val host = ExecutionHost({ engine }, FakeUi()) { mapOf("specs/a.yaml" to "openapi: 3.0.3") }
        call(host, 1, "open")
        call(host, 2, "start", """{"runId":"run-1","definition":{"name":"w","steps":[]},"variables":{}}""")
        assertEquals("openapi: 3.0.3", json(engine.calls.single().third!!).path("specs").path("specs/a.yaml").asText())
    }

    fun testStartPostsTheRunAndRemembersIt() {
        val engine = FakeEngine { _, path, _ -> if (path == "test-runs") json("""{"id":"run-1","status":"PENDING"}""") else graphOf("run-1") }
        val ui = FakeUi()
        val host = ExecutionHost({ engine }, ui)
        assertEquals("http://127.0.0.1:8080/", call(host, 1, "open").path("value").path("endpoint").asText())
        val reply = call(host, 2, "start", """{"runId":"run-1","definition":{"name":"w","steps":[]},"variables":{"a":1}}""")
        assertTrue(reply.path("ok").asBoolean())
        assertEquals(2, reply.path("id").asInt())
        val (method, path, body) = engine.calls.single()
        assertEquals("POST", method); assertEquals("test-runs", path)
        assertEquals(json("""{"runId":"run-1","definition":{"name":"w","steps":[]},"variables":{"a":1}}"""), json(body!!))
        assertEquals(ExecutionHost.RecentRun("run-1", "http://127.0.0.1:8080/", "test.ec.yaml"), ui.remembered.single())
    }

    fun testAnotherIdFromTheEngineIsRefused() {
        val host = ExecutionHost({ FakeEngine { _, _, _ -> json("""{"id":"other"}""") } }, FakeUi())
        val reply = call(host, 1, "start", """{"runId":"run-1","definition":{"steps":[]},"variables":{}}""")
        assertFalse(reply.path("ok").asBoolean())
        assertEquals("The engine returned another execution identifier.", reply.path("message").asText())
    }

    fun testReadsBuildTheEnginePathsAndValidateIds() {
        val engine = FakeEngine { _, path, _ ->
            when {
                path.endsWith("/graph") -> graphOf("p 1".replace(" ", "-"))
                path.contains("/children") -> json("""{"content":[{"id":"child-1"}],"page":0,"size":20,"totalElements":1,"totalPages":1}""")
                else -> json("[]")
            }
        }
        val host = ExecutionHost({ engine }, FakeUi())
        assertTrue(call(host, 1, "graph", """{"id":"p-1"}""").path("ok").asBoolean())
        assertTrue(call(host, 2, "children", """{"id":"p-1","page":0,"stepId":"pay all"}""").path("ok").asBoolean())
        assertTrue(call(host, 3, "logs", """{"id":"p-1"}""").path("ok").asBoolean())
        assertEquals(listOf("processes/p-1/graph", "processes/p-1/children?page=0&size=20&stepId=pay%20all", "processes/p-1/logs"),
            engine.calls.map { it.second })
        val bad = call(host, 4, "graph", """{"id":"../admin"}""")
        assertFalse(bad.path("ok").asBoolean())
        assertEquals("Invalid execution identifier.", bad.path("message").asText())
        assertEquals(3, engine.calls.size)
    }

    fun testCancelOnlyWhatThisEditorStartedOrRead() {
        val engine = FakeEngine { _, path, _ ->
            when {
                path.endsWith("/cancel") -> json("""{"processId":"${path.split('/')[1]}","command":"cancel"}""")
                path.contains("/children") -> json("""{"content":[{"id":"child-1"}],"totalPages":1}""")
                else -> graphOf("p-1", ""","continuedAs":"p-2"""")
            }
        }
        val host = ExecutionHost({ engine }, FakeUi())
        val refused = call(host, 1, "cancel", """{"id":"p-1"}""")
        assertFalse(refused.path("ok").asBoolean())
        assertTrue(engine.calls.isEmpty())
        call(host, 2, "graph", """{"id":"p-1"}""")
        call(host, 3, "children", """{"id":"p-1","page":0}""")
        for (id in listOf("p-1", "p-2", "child-1")) assertTrue(id, call(host, 4, "cancel", """{"id":"$id"}""").path("ok").asBoolean())
        assertFalse(call(host, 5, "cancel", """{"id":"p-9"}""").path("ok").asBoolean())
    }

    fun testEngineErrorsKeepTheirStatusAndUnknownOpsAreRefused() {
        val host = ExecutionHost({ FakeEngine { _, _, _ -> throw TryStepClient.EngineException("gone", 404) } }, FakeUi())
        val reply = call(host, 7, "graph", """{"id":"p-1"}""")
        assertEquals(7, reply.path("id").asInt())
        assertEquals(404, reply.path("status").asInt())
        assertEquals("gone", reply.path("message").asText())
        assertEquals("Unknown operation 'delete'.", call(host, 8, "delete").path("message").asText())
        assertEquals("Invalid request.", json(host.handle("not json", "x")).path("message").asText())
    }

    fun testIdeOperations() {
        val ui = FakeUi()
        val host = ExecutionHost({ FakeEngine { _, _, _ -> json("{}") } }, ui)
        assertEquals("""{"bookingId":"B-1"}""", call(host, 1, "loadVariables").path("value").asText())
        call(host, 2, "copy", """{"text":"run-1"}""")
        assertEquals("run-1", ui.copied)
        call(host, 3, "notify", """{"message":"boom"}""")
        assertEquals(listOf("boom"), ui.notified)
        ui.remember(ExecutionHost.RecentRun("run-7", "http://127.0.0.1:8080/", "a"))
        ui.remember(ExecutionHost.RecentRun("run-8", "https://elsewhere/", "b"))
        assertEquals("run-7", call(host, 4, "askExecutionId").path("value").asText())
    }

    fun testApiResultMapsRefusalsLikeVsCode() {
        fun message(path: String, status: Int, body: String = "") = try {
            TryStepClient.apiResult(path, status, body.toByteArray()); null
        } catch (e: TryStepClient.EngineException) { e.message to e.status }
        assertEquals("Test runs are unavailable. Update the engine and enable workflow.test-runs.enabled=true." to 404, message("test-runs", 404))
        assertTrue(message("test-runs", 403)!!.first!!.contains("workflow.test-runs.required-roles"))
        assertEquals("nope" to 409, message("processes/p/cancel", 409, """{"detail":"nope"}"""))
        assertEquals("The engine did not return JSON." to null, message("processes/p/logs", 200, ""))
        assertEquals("[]", TryStepClient.apiResult("processes/p/logs", 200, "[]".toByteArray()).toString())
    }

    fun testApiSendsCredentialsAndNeverFollowsRedirects() {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        var seenKey: String? = null
        server.createContext("/workflow/api/processes/p-1/graph") { exchange ->
            seenKey = exchange.requestHeaders.getFirst("X-Api-Key")
            val bytes = """{"process":{"id":"p-1"}}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/workflow/api/test-runs") { exchange ->
            exchange.responseHeaders.add("Location", "http://example.org/"); exchange.sendResponseHeaders(302, -1); exchange.close()
        }
        server.start()
        try {
            val client = TryStepClient("http://127.0.0.1:${server.address.port}/", null, "secret")
            assertEquals("p-1", client.api("GET", "processes/p-1/graph").path("process").path("id").asText())
            assertEquals("secret", seenKey)
            val redirect = try { client.api("POST", "test-runs", "{}"); null } catch (e: TryStepClient.EngineException) { e.status }
            assertEquals(302, redirect)
        } finally { server.stop(0) }
    }
}
