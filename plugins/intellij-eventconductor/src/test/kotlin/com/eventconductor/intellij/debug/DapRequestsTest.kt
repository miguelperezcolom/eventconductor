package com.eventconductor.intellij.debug

import junit.framework.TestCase

/** IDE breakpoints and actions as the DAP requests of the runner's contract. */
class DapRequestsTest : TestCase() {

    fun testLineBreakpointsAreOneBasedWithConditionAndHitCount() {
        val args = DapRequests.setBreakpoints("/w/booking.ec.yaml", listOf(
            DapRequests.LineBreakpoint(0),
            DapRequests.LineBreakpoint(11, condition = " nights > 2 ", hitCondition = "3"),
            DapRequests.LineBreakpoint(20, condition = "  ", hitCondition = ""),
        ))
        assertEquals("/w/booking.ec.yaml", args.path("source").path("path").asText())
        assertEquals("booking.ec.yaml", args.path("source").path("name").asText())
        val breakpoints = args.path("breakpoints")
        assertEquals(listOf(1, 12, 21), breakpoints.map { it.path("line").asInt() })
        assertEquals(listOf(1, 12, 21), args.path("lines").map { it.asInt() })
        assertFalse(breakpoints[0].has("condition"))
        assertEquals("nights > 2", breakpoints[1].path("condition").asText())
        assertEquals("3", breakpoints[1].path("hitCondition").asText())
        assertFalse("blank settings are not sent", breakpoints[2].has("condition") || breakpoints[2].has("hitCondition"))
    }

    fun testNoBreakpointsLeftClearsTheFile() {
        val args = DapRequests.setBreakpoints("C:\\w\\a.ec", emptyList())
        assertEquals("a.ec", args.path("source").path("name").asText())
        assertEquals(0, args.path("breakpoints").size())
    }

    fun testStepFailuresIsTheFailureFilter() {
        assertEquals(listOf("failure"), DapRequests.setExceptionBreakpoints(true).path("filters").map { it.asText() })
        assertEquals(0, DapRequests.setExceptionBreakpoints(false).path("filters").size())
    }

    fun testVerificationIsReadInOrder() {
        val body = DapClient.MAPPER.readTree("""{"breakpoints":[{"verified":true,"line":7},{"verified":false,"message":"no step"},{}]}""")
        assertEquals(listOf(
            DapRequests.Verified(true, 7, null), DapRequests.Verified(false, null, "no step"), DapRequests.Verified(false, null, null)),
            DapRequests.verified(body))
    }

    fun testTheClientSpeaksPathsAndOneBasedLines() {
        val init = DapRequests.initialize()
        assertEquals("path", init.path("pathFormat").asText())
        assertTrue(init.path("linesStartAt1").asBoolean())
        assertEquals("eventconductor", init.path("adapterID").asText())
    }

    fun testVariableEvaluationAndThreadArguments() {
        assertEquals("""{"variablesReference":5,"name":"nights","value":"4"}""",
            DapRequests.setVariable(5, "nights", "4").toString())
        assertEquals("""{"expression":"nights * 2","context":"watch","frameId":3}""", DapRequests.evaluate("nights * 2", 3, "watch").toString())
        assertFalse(DapRequests.evaluate("x", null, "hover").has("frameId"))
        assertEquals(2, DapRequests.thread(2).path("threadId").asInt())
        assertEquals(9, DapRequests.stackTrace(9).path("threadId").asInt())
        assertTrue(DapRequests.disconnect().path("terminateDebuggee").asBoolean())
    }
}
