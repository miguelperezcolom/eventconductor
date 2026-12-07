package com.eventconductor.intellij

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import junit.framework.TestCase
import java.net.InetAddress
import java.net.InetSocketAddress

/** The pure half of "try a step" and its transport — no IDE needed. */
class TryStepsTest : TestCase() {

    private val definition = """
        id: guest-care
        name: Look after a guest
        steps:
          - { id: start, type: START, name: Start }
          - id: lookup
            type: HTTP_CALL
            name: Look the booking up
            http: { connection: pms, path: "/bookings/${'$'}{bookingId}" }
          - id: body
            type: PROCESS
            name: Inline
            steps:
              - id: shape
                type: TRANSFORM
                name: Shape
                set: { headline: "Booking ${'$'}{bookingId} for ${'$'}{guest} at ${'$'}{now}" }
          - { id: notify, type: PUBLISH_EVENT, name: Notify, event: { destination: d, type: t } }
          - { id: review, type: USER_TASK, name: Review, formId: review }
    """.trimIndent()

    fun testTryableStepsAreFoundWhereTheirIdKeyIs() {
        val steps = TrySteps.tryableSteps(definition)
        assertEquals(listOf("lookup", "shape", "notify"), steps.map { it.id })
        assertEquals(listOf(4 to 4, 12 to 8, 16 to 6), steps.map { it.line to it.column })
        assertEquals(listOf(true, true, false), steps.map { it.executable })
        assertTrue(TrySteps.tryableSteps("steps: [ {id: x").isEmpty())
        assertEquals("t", TrySteps.tryableSteps("{\"steps\":[{\"id\":\"t\",\"type\":\"RULE\"}]}").single().id)
    }

    fun testTheSidecarAndItsSamples() {
        assertEquals("booking.ec.samples.yaml", TrySteps.samplesName("booking.ec.yaml"))
        assertEquals("booking.ec.samples.yaml", TrySteps.samplesName("booking.ec"))
        assertEquals("booking.ec.samples.yaml", TrySteps.samplesName("booking.workflow.yml"))
        assertTrue(TrySteps.isSamplesFile("booking.ec.samples.yaml"))
        val samples = TrySteps.parseSamples("samples:\n  - name: vip\n    variables: { bookingId: B-42, nights: 3 }\n  - name: empty\n")
        assertEquals(listOf("vip", "empty"), samples.map { it.name })
        assertEquals(mapOf("bookingId" to "B-42", "nights" to 3), samples[0].variables)
        assertTrue(TrySteps.parseSamples("").isEmpty())
        try {
            TrySteps.parseSamples("samples:\n  - variables: {}\n"); fail()
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("no name"))
        }
        val created = TrySteps.parseSamples(TrySteps.newSamplesFile(definition, "shape"))
        assertEquals(setOf("bookingId", "guest"), created.single().variables.keys)
    }

    fun testChainingLaysTheOutputOverTheVariables() {
        val result = ObjectMapper().readTree("""{"outcome":"COMPLETED","variables":{"headline":"Hi","nights":"4"},"removed":["draft"]}""")
        assertEquals(mapOf("bookingId" to "B-42", "nights" to "4", "headline" to "Hi"),
            TrySteps.chainVariables(mapOf("bookingId" to "B-42", "nights" to 3, "draft" to "x"), result))
    }

    fun testTheClientPostsTheTryAndExplainsRefusals() {
        val bodies = mutableListOf<String>()
        var status = 200
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/ctx/workflow/api/try/step") { exchange ->
            bodies += String(exchange.requestBody.readAllBytes())
            assertEquals("synthetic-key", exchange.requestHeaders.getFirst("X-Api-Key"))
            val answer = if (status == 200) """{"stepId":"lookup","outcome":"RENDERED","rendered":{"path":"/b"}}""" else """{"detail":"nope"}"""
            exchange.sendResponseHeaders(status, answer.length.toLong())
            exchange.responseBody.use { it.write(answer.toByteArray()) }
        }
        server.start()
        try {
            val client = TryStepClient("http://127.0.0.1:${server.address.port}/ctx/workflow/api", null, "synthetic-key")
            val result = client.tryStep(TrySteps.requestBody(definition, "lookup", mapOf("bookingId" to "B-42"), "render"))
            assertEquals("RENDERED", result.path("outcome").asText())
            assertTrue(TrySteps.sent(result).contains("/b"))
            assertEquals("lookup", ObjectMapper().readTree(bodies.single()).path("stepId").asText())
            status = 404
            try { client.tryStep("{}"); fail() } catch (e: TryStepClient.EngineException) { assertTrue(e.message!!.contains("workflow.try.enabled")) }
            status = 403
            try { client.tryStep("{}"); fail() } catch (e: TryStepClient.EngineException) { assertEquals("nope", e.message) }
        } finally {
            server.stop(0)
        }
        try {
            TryStepClient("http://engine.example.com", null, "k"); fail()
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("HTTPS"))
        }
    }

    private val polling = """
        id: partner-bookings
        name: Bookings from the partner sheet
        triggers:
          - id: complaints
            destination: guest-relations
            type: complaint
          - id: partner-rows
            poll:
              every: PT5M
              http: { connection: partner-sheet, method: GET, path: /rows, query: { since: "${'$'}{cursor}" } }
              items: body.values
              itemId: "${'$'}{item[0]}"
        steps:
          - { id: start, type: START, name: Start }
          - id: lookup
            type: HTTP_CALL
            name: Look the booking up
            http: { connection: pms, path: "/bookings/${'$'}{bookingId}" }
    """.trimIndent()

    fun testAPollTriggerGetsARunIconAndAnEventTriggerDoesNot() {
        val steps = TrySteps.tryableSteps(polling)
        assertEquals(listOf("partner-rows", "lookup"), steps.map { it.id })
        assertEquals(listOf(TrySteps.POLL_TYPE, "HTTP_CALL"), steps.map { it.type })
        assertEquals(listOf(6 to 4, 14 to 4), steps.map { it.line to it.column })
        assertEquals(listOf(true, false), steps.map { it.poll })
        assertTrue(steps.all { it.executable })
    }

    fun testAPollIsTriedWithACursorOnTryPoll() {
        val mapper = ObjectMapper()
        val (poll, step) = TrySteps.tryableSteps(polling)
        val (target, body) = TrySteps.request(polling, poll, emptyMap(), "2026-12-01", "execute")
        assertEquals("poll", target)
        assertEquals(mapper.readTree("""{"triggerId":"partner-rows","cursor":"2026-12-01","mode":"execute"}"""),
            (mapper.readTree(body) as com.fasterxml.jackson.databind.node.ObjectNode).apply { remove("definition") })
        assertTrue(mapper.readTree(TrySteps.request(polling, poll, emptyMap(), null, "render").second).path("cursor").isNull)
        val (stepTarget, stepBody) = TrySteps.request(polling, step, mapOf("bookingId" to "B-42"), null, "render")
        assertEquals("step", stepTarget)
        assertEquals("lookup", mapper.readTree(stepBody).path("stepId").asText())
    }

    fun testSamplesCarryACursorAndAnExecutedPollLeavesTheNextOne() {
        val samples = TrySteps.parseSamples("samples:\n  - name: since December\n    cursor: 2026-12-01\n  - name: vip\n    variables: { a: 1 }\n")
        assertEquals(listOf("2026-12-01", null), samples.map { it.cursor })
        assertEquals("", TrySteps.parseSamples(TrySteps.newSamplesFile(polling, "partner-rows")).single().cursor)
        assertEquals(setOf("bookingId"), TrySteps.parseSamples(TrySteps.newSamplesFile(polling, "lookup")).single().variables.keys)
        val result = ObjectMapper().readTree("""{"stepId":"partner-rows","stepType":"POLL","mode":"execute","outcome":"COMPLETED",
            "variables":{"__pollResult":{"items":[{"id":"B-1","data":["B-1"]}],"cursor":"2026-12-02","found":1,"truncated":false}}}""")
        assertEquals("2026-12-02", TrySteps.nextCursor(result))
        assertNull(TrySteps.nextCursor(ObjectMapper().readTree("""{"stepType":"POLL","outcome":"FAILED"}""")))
        assertEquals("Executed poll trigger 'partner-rows' with no cursor (a first poll): COMPLETED",
            TrySteps.summary(result, "no cursor (a first poll)"))
    }

    fun testTheClientPostsAPollTryToTryPoll() {
        val bodies = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.createContext("/workflow/api/try/poll") { exchange ->
            bodies += String(exchange.requestBody.readAllBytes())
            val answer = """{"stepId":"partner-rows","stepType":"POLL","outcome":"RENDERED","rendered":{"request":{"path":"/rows"}}}"""
            exchange.sendResponseHeaders(200, answer.length.toLong())
            exchange.responseBody.use { it.write(answer.toByteArray()) }
        }
        server.start()
        try {
            val client = TryStepClient("http://127.0.0.1:${server.address.port}", null, null)
            val (target, body) = TrySteps.request(polling, TrySteps.tryableSteps(polling).first(), emptyMap(), null, "render")
            assertEquals("RENDERED", client.tryStep(body, target).path("outcome").asText())
            assertEquals("partner-rows", ObjectMapper().readTree(bodies.single()).path("triggerId").asText())
            try { client.tryStep("{}", "other"); fail() } catch (e: IllegalArgumentException) { }
        } finally {
            server.stop(0)
        }
    }
}
