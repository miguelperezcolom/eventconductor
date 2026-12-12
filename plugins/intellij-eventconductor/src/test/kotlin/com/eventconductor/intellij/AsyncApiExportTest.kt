package com.eventconductor.intellij

import com.fasterxml.jackson.databind.ObjectMapper
import junit.framework.TestCase

class AsyncApiExportTest : TestCase() {
    private val mapper = ObjectMapper()

    fun testTheRequestCarriesTheDefinitionAndItsDocuments() {
        val body = mapper.readTree(AsyncApiExport.request(mapper.readTree("""{"id":"w","steps":[]}"""),
            mapOf("specs/events.yaml" to "asyncapi: 3.0.0")))
        assertEquals("w", body.at("/definition/id").asText())
        assertEquals("asyncapi: 3.0.0", body.at("/specs/specs~1events.yaml").asText())
        try { AsyncApiExport.request(mapper.readTree("[]"), emptyMap()); fail("an array is not a workflow") }
        catch (expected: IllegalArgumentException) { }
    }

    fun testOnlyAnAsyncApi3DocumentIsAccepted() {
        assertEquals("3.0.0", AsyncApiExport.checked(mapper.readTree("""{"asyncapi":"3.0.0"}""")).path("asyncapi").asText())
        try { AsyncApiExport.checked(mapper.readTree("""{"openapi":"3.1.0"}""")); fail("not AsyncAPI") }
        catch (expected: TryStepClient.EngineException) { }
    }
}
