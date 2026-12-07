package com.eventconductor.intellij

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ConnectorCatalogueTest {

    @Test
    fun `a project connector replaces the pack one and broken files are skipped`() {
        val read = ConnectorCatalogue.read(listOf(
            "slack.ecconnector" to "id: slack\nversion: 1\ntitle: Pack\n",
            "jira.ecconnector" to "id: jira\n",
            "mine/slack.ecconnector" to "id: slack\nversion: 1\ntitle: Ours\n",
            "broken.ecconnector" to "id: [unclosed\n",
            "list.ecconnector" to "- a\n",
            "tagged.ecconnector" to "id: !!java.io.File /tmp\n",
        ))
        assertEquals(listOf("Ours" to "slack", null to "jira"), read.map { it["title"] to it["id"] })
    }

    @Test
    fun `the json cannot close the script element it is put in`() {
        val json = ConnectorCatalogue.toScriptJson(listOf(mapOf("id" to "x", "description" to "</script><b>")))
        assertFalse(json.contains("</script>"))
    }
}
