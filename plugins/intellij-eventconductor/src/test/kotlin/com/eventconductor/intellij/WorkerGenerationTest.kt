package com.eventconductor.intellij

import junit.framework.TestCase

class WorkerGenerationTest : TestCase() {

    private val workflow = """
        id: booking
        steps:
          - id: start
            type: START
          - id: charge
            type: ACTION
            input:
              amount: "${'$'}{total}"
          - id: done
            type: END
    """.trimIndent()

    fun testTheStepUnderTheCaretIsFoundOnlyForAnActionStep() {
        assertEquals("charge", WorkerGeneration.stepAt(workflow, 6)?.path("id")?.asText())
        assertEquals("charge", WorkerGeneration.stepAt(workflow, 4)?.path("id")?.asText())
        assertNull(WorkerGeneration.stepAt(workflow, 3))
        assertNull(WorkerGeneration.stepAt(workflow, 9))
    }

    fun testTheTopicIsAddedToTheDevPropertiesOnce() {
        assertEquals("workflow.workers.http.enabled=true\nworkflow.workers.http.topics=rooms\n", WorkerGeneration.withTopic("", "rooms"))
        val other = "a=b\nworkflow.workers.http.enabled=true\nworkflow.workers.http.topics=payments\n"
        assertEquals("a=b\nworkflow.workers.http.enabled=true\nworkflow.workers.http.topics=payments,rooms\n", WorkerGeneration.withTopic(other, "rooms"))
        val done = WorkerGeneration.withTopic(other, "rooms")
        assertEquals(done, WorkerGeneration.withTopic(done, "rooms"))
    }
}
