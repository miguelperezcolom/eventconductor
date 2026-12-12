package com.eventconductor.intellij

import com.fasterxml.jackson.databind.ObjectMapper
import junit.framework.TestCase
import java.nio.file.Files

class SpecFilesTest : TestCase() {
    private val mapper = ObjectMapper()

    fun testReferencesAreTheRelativeOpenapiAndAsyncapiValues() {
        val definition = mapper.readTree("""{"steps":[{"http":{"openapi":"specs/a.yaml","operationId":"x"}},
            {"event":{"asyncapi":"specs/e.yaml"}},{"http":{"openapi":"https://example.com/a.yaml"}},
            {"steps":[{"http":{"openapi":"specs/a.yaml"}}]}]}""")
        assertEquals(listOf("specs/a.yaml", "specs/e.yaml"), SpecFiles.references(definition))
    }

    fun testReadsUnderTheFolderOnly() {
        val root = Files.createTempDirectory("specs")
        val flows = Files.createDirectories(root.resolve("flows"))
        Files.createDirectories(flows.resolve("specs"))
        Files.writeString(flows.resolve("specs/a.yaml"), "openapi: 3.0.3\ninfo: {title: A}\n")
        Files.writeString(root.resolve("secret.yaml"), "x: 1")
        val definition = mapper.readTree("""{"steps":[{"http":{"openapi":"specs/a.yaml"}},{"http":{"openapi":"../secret.yaml"}}]}""")
        assertEquals(setOf("specs/a.yaml"), SpecFiles.read(flows, definition).keys)
        assertEquals("A", SpecFiles.document(flows, "specs/a.yaml").first!!.path("info").path("title").asText())
        assertNotNull(SpecFiles.document(flows, "../secret.yaml").second)
        assertNotNull(SpecFiles.document(flows, "/etc/passwd").second)
        assertNotNull(SpecFiles.document(flows, "specs/missing.yaml").second)
    }
}
