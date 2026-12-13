package com.eventconductor.intellij.debug

import com.fasterxml.jackson.databind.JsonNode
import junit.framework.TestCase
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** DAP framing, and the client against an in-memory adapter that answers like the runner's contract says. */
class DapClientTest : TestCase() {

    fun testFramesRoundTripWithMultibyteTextAndExtraHeaders() {
        val out = ByteArrayOutputStream()
        DapFraming.write(out, """{"a":"Ångström ✓"}""")
        DapFraming.write(out, """{"b":2}""")
        val extra = "Content-Type: application/vscode-jsonrpc; charset=utf-8\r\ncontent-length: 7\r\n\r\n{\"c\":3}"
        val input = ByteArrayInputStream(out.toByteArray() + extra.toByteArray())
        assertEquals("""{"a":"Ångström ✓"}""", DapFraming.read(input))
        assertEquals("""{"b":2}""", DapFraming.read(input))
        assertEquals("""{"c":3}""", DapFraming.read(input))
        assertNull("end of stream between messages", DapFraming.read(input))
    }

    fun testTheLengthCountsBytesNotCharacters() {
        val out = ByteArrayOutputStream()
        DapFraming.write(out, "\"✓\"")
        assertTrue(String(out.toByteArray()).startsWith("Content-Length: 5\r\n\r\n"))
    }

    fun testATruncatedMessageIsAnError() {
        try { DapFraming.read(ByteArrayInputStream("Content-Length: 10\r\n\r\n{}".toByteArray())); fail() } catch (expected: IOException) {}
        try { DapFraming.read(ByteArrayInputStream("Content-Length: 2\r\n".toByteArray())); fail() } catch (expected: IOException) {}
        try { DapFraming.read(ByteArrayInputStream("X: 1\r\n\r\n{}".toByteArray())); fail() } catch (expected: IOException) {}
    }

    /** An adapter on the other end of two pipes: [handle] answers each request (null: no answer). */
    private class FakeAdapter(val handle: FakeAdapter.(JsonNode) -> Unit) {
        val toClient = PipedOutputStream()
        val clientIn: InputStream = PipedInputStream(toClient, 1 shl 16)
        val clientOut = PipedOutputStream()
        private val fromClient = PipedInputStream(clientOut, 1 shl 16)
        val received = LinkedBlockingQueue<JsonNode>()
        private var seq = 1000

        val thread = Thread {
            try {
                while (true) {
                    val message = DapClient.MAPPER.readTree(DapFraming.read(fromClient) ?: break)
                    received.add(message)
                    if (message.path("type").asText() == "request") handle(message)
                }
            } catch (_: IOException) {}
        }.apply { isDaemon = true; start() }

        fun send(json: String) = synchronized(this) { DapFraming.write(toClient, json) }

        fun respond(request: JsonNode, body: String = "{}", success: Boolean = true, message: String? = null) = send(
            """{"seq":${seq++},"type":"response","request_seq":${request.path("seq").asInt()},"command":"${request.path("command").asText()}",""" +
                """"success":$success${message?.let { ",\"message\":\"$it\"" } ?: ""},"body":$body}""")

        fun event(name: String, body: String) = send("""{"seq":${seq++},"type":"event","event":"$name","body":$body}""")
    }

    private fun client(adapter: FakeAdapter, events: LinkedBlockingQueue<Pair<String, JsonNode>> = LinkedBlockingQueue(),
                       closed: LinkedBlockingQueue<String> = LinkedBlockingQueue()) =
        DapClient(adapter.clientIn, adapter.clientOut, { e, b -> events.add(e to b) }) { closed.add(it?.message ?: "clean") }.start()

    fun testTheHandshakeOfTheContract() {
        val adapter = FakeAdapter { request ->
            when (request.path("command").asText()) {
                "initialize" -> {
                    respond(request, """{"supportsConfigurationDoneRequest":true,"exceptionBreakpointFilters":[{"filter":"failure","label":"Step failures"}]}""")
                    event("initialized", "{}")
                }
                "setBreakpoints" -> respond(request, """{"breakpoints":[{"verified":true,"line":12},{"verified":false,"message":"This line is in no step."}]}""")
                "configurationDone" -> {
                    respond(request)
                    event("eventconductor.step", """{"threadId":1,"processId":"p","definitionId":"booking","stepId":"charge","status":"RUNNING","stopped":true}""")
                    event("stopped", """{"reason":"breakpoint","threadId":1,"description":"'Charge' (HTTP_CALL)"}""")
                }
                else -> respond(request)
            }
        }
        val events = LinkedBlockingQueue<Pair<String, JsonNode>>()
        val dap = client(adapter, events)
        val capabilities = dap.request("initialize", DapRequests.initialize()).get(5, TimeUnit.SECONDS)
        assertEquals("failure", capabilities.path("exceptionBreakpointFilters")[0].path("filter").asText())
        assertEquals("initialized", events.poll(5, TimeUnit.SECONDS)!!.first)

        val sent = DapRequests.setBreakpoints("/w/booking.ec.yaml", listOf(DapRequests.LineBreakpoint(11), DapRequests.LineBreakpoint(1)))
        val verified = DapRequests.verified(dap.request("setBreakpoints", sent).get(5, TimeUnit.SECONDS))
        assertEquals(listOf(DapRequests.Verified(true, 12, null), DapRequests.Verified(false, null, "This line is in no step.")), verified)

        dap.request("configurationDone").get(5, TimeUnit.SECONDS)
        val step = events.poll(5, TimeUnit.SECONDS)!!
        assertEquals("eventconductor.step", step.first)
        assertEquals("charge", step.second.path("stepId").asText())
        val stopped = events.poll(5, TimeUnit.SECONDS)!!
        assertEquals("stopped" to 1, stopped.first to stopped.second.path("threadId").asInt())

        val requests = generateSequence { adapter.received.poll() }.map { it.path("command").asText() }.toList()
        assertEquals(listOf("initialize", "setBreakpoints", "configurationDone"), requests)
        dap.close()
    }

    fun testAFailedRequestCarriesTheAdaptersMessage() {
        val adapter = FakeAdapter { respond(it, "{}", success = false, message = "Unknown variable nights2") }
        val dap = client(adapter)
        try {
            dap.request("evaluate", DapRequests.evaluate("nights2", 1, "watch")).get(5, TimeUnit.SECONDS); fail()
        } catch (expected: ExecutionException) {
            assertTrue(expected.cause is DapClient.DapException)
            assertEquals("Unknown variable nights2", expected.cause!!.message)
        }
        dap.close()
    }

    fun testReverseRequestsAreDeclined() {
        val adapter = FakeAdapter { }
        val dap = client(adapter)
        adapter.send("""{"seq":7,"type":"request","command":"runInTerminal","arguments":{}}""")
        val answer = adapter.received.poll(5, TimeUnit.SECONDS)!!
        assertEquals("response", answer.path("type").asText())
        assertEquals(7, answer.path("request_seq").asInt())
        assertFalse(answer.path("success").asBoolean(true))
        dap.close()
    }

    fun testWhenTheAdapterGoesAwayPendingRequestsFailAndCloseIsReported() {
        val adapter = FakeAdapter { } // never answers
        val closed = LinkedBlockingQueue<String>()
        val dap = client(adapter, closed = closed)
        val pending = dap.request("threads")
        adapter.received.poll(5, TimeUnit.SECONDS)
        adapter.toClient.close()
        try { pending.get(5, TimeUnit.SECONDS); fail() } catch (expected: ExecutionException) {}
        assertNotNull(closed.poll(5, TimeUnit.SECONDS))
        assertTrue(dap.request("threads").isCompletedExceptionally)
    }

    fun testAWriteFailureFailsTheRequest() {
        val broken = object : OutputStream() { override fun write(b: Int) = throw IOException("broken pipe") }
        val dap = DapClient(PipedInputStream(PipedOutputStream()), broken, { _, _ -> }).start()
        assertTrue(dap.request("threads").isCompletedExceptionally)
    }
}
