package com.eventconductor.intellij.debug

import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/** What the graph is told during a debug run: step states, the current step, and the step it is stopped at. */
class GraphLightingTest : BasePlatformTestCase() {

    private fun event(json: String) = DapClient.MAPPER.readTree(json)

    fun testTheStopMarkerFollowsStopsAndResumesAndOnlyTheStartedProcessIsDrawn() {
        val seen = mutableListOf<Pair<String?, String?>>()
        val graph = GraphLighting(project, "/w/approval.ec.yaml") { overlay, stopped -> seen += overlay to stopped }
        fun last(): Pair<String?, String?> { PlatformTestUtil.dispatchAllEventsInIdeEventQueue(); return seen.last() }

        graph.step(event("""{"threadId":1,"stepId":"start","status":"COMPLETED","stopped":false}"""))
        graph.step(event("""{"threadId":1,"stepId":"approve","status":"CREATED","stopped":true}"""))
        val (overlay, stopped) = last()
        assertEquals("approve", stopped)
        val states = DapClient.MAPPER.readTree(overlay)
        assertEquals("COMPLETED", states.path("start").path("state").asText())
        assertTrue(states.path("approve").path("active").asBoolean())
        assertFalse(states.path("start").has("active"))

        graph.step(event("""{"threadId":2,"stepId":"child-step","status":"RUNNING","stopped":true}"""))
        assertFalse("a child process runs another definition", last().first!!.contains("child-step"))
        assertEquals("approve", last().second)

        graph.resumed()
        assertNull("resumed: no stop marker", last().second)
        assertFalse(DapClient.MAPPER.readTree(last().first).path("approve").has("active"))

        graph.step(event("""{"threadId":1,"stepId":"notify","status":"CREATED","stopped":true}"""))
        assertEquals("notify", last().second)
        graph.finish()
        val (end, endStopped) = last()
        assertNull(endStopped)
        assertEquals("the path stays after the end", "COMPLETED", DapClient.MAPPER.readTree(end).path("start").path("state").asText())
        assertFalse(end!!.contains("\"active\""))
    }
}
