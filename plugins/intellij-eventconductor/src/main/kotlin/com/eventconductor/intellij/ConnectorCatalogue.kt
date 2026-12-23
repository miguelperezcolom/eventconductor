package com.eventconductor.intellij

import com.fasterxml.jackson.databind.ObjectMapper
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

/**
 * The connectors the graph editor maps a step's inputs and outputs against: the pack the plugin ships, then
 * the project's own `.ecconnector` files, a project file replacing a pack file with the same id and version.
 * Read as data (SnakeYAML's safe constructor: no tags that build objects). A file that does not parse is
 * skipped: one broken connector must not hide the others.
 */
object ConnectorCatalogue {

    /** The pack's files, listed by the syncConnectors task (a jar cannot list a resource folder). */
    private const val PACK_INDEX = "/connectors/index.txt"

    fun packSources(): List<Pair<String, String>> {
        val index = javaClass.getResourceAsStream(PACK_INDEX)?.use { String(it.readBytes(), Charsets.UTF_8) } ?: return emptyList()
        return index.lines().map { it.trim() }.filter { EcFiles.isConnectorName(it) }.mapNotNull { name ->
            javaClass.getResourceAsStream("/connectors/$name")?.use { name to String(it.readBytes(), Charsets.UTF_8) }
        }
    }

    fun read(sources: List<Pair<String, String>>): List<Map<*, *>> {
        val byKey = LinkedHashMap<String, Map<*, *>>()
        for ((_, text) in sources) {
            val parsed = try {
                Yaml(SafeConstructor(LoaderOptions())).load<Any?>(text)
            } catch (e: Exception) {
                null
            }
            val connector = parsed as? Map<*, *> ?: continue
            val id = connector["id"] as? String ?: continue
            val version = (connector["version"] as? Number)?.toInt() ?: 1
            byKey["$id@$version"] = connector
        }
        return byKey.values.toList()
    }

    /** The catalogue as JSON, safe to put inside a script element. */
    fun toScriptJson(connectors: List<Map<*, *>>): String =
        ObjectMapper().writeValueAsString(connectors).replace("<", "\\u003c")
}
