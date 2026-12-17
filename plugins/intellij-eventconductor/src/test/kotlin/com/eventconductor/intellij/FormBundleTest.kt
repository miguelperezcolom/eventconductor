package com.eventconductor.intellij

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The plugin ships copies of the engine's form schema (`schema/form.schema.json`) and visual form editor
 * (`webview/form-editor.js`), synced from the repository before resources are processed. These pin what a
 * `.ecform` may use, so a plugin release that ships the copies also ships the engine's display elements,
 * rows and answering components.
 */
class FormBundleTest {

    private fun resource(path: String): String =
        javaClass.classLoader.getResource(path)?.readText() ?: error("not bundled: $path")

    @Test
    fun `the bundled form schema knows every display element, rows and answering components`() {
        val schema = resource("schema/form.schema.json")
        for (kind in listOf("header", "paragraph", "markdown", "quote", "notice", "badge", "card", "divider", "image", "component")) {
            assertTrue(kind, schema.contains("\"$kind\""))
        }
        assertTrue("row", schema.contains("\"row\": {"))
        assertTrue("answer", schema.contains("\"answer\": {"))
    }

    @Test
    fun `the bundled visual editor offers the new elements and the row`() {
        val editor = resource("webview/form-editor.js")
        for (label in listOf("\"Badge\"", "\"Card\"", "Answers (its value is submitted", "Row")) {
            assertTrue(label, editor.contains(label))
        }
    }
}
