package com.eventconductor.intellij

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * The OpenAPI / AsyncAPI documents a workflow refers to (`openapi:` / `asyncapi:`), read next to its file:
 * attached to an IDE test run (the engine cannot read the project) and shown to the step panel's pickers.
 * A reference is a relative path that stays under the workflow's folder; URLs are the engine's to fetch.
 */
internal object SpecFiles {
    private const val MAX_SPECS = 20
    private const val MAX_BYTES = 1_048_576L
    private val KEYS = setOf("openapi", "asyncapi")
    private val SCHEME = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:")
    private val MAPPER = ObjectMapper()

    /** Every relative document reference in a definition. */
    fun references(definition: JsonNode): List<String> {
        val found = linkedSetOf<String>()
        fun walk(node: JsonNode) {
            when {
                node.isArray -> node.forEach(::walk)
                node.isObject -> node.fields().forEach { (key, value) ->
                    val text = value.takeIf { it.isTextual }?.asText()?.trim()
                    if (key in KEYS && !text.isNullOrEmpty() && !SCHEME.containsMatchIn(text)) found += text else walk(value)
                }
            }
        }
        walk(definition)
        return found.toList()
    }

    /** [reference] under [base], or null when it is absolute or climbs out of it. */
    fun resolve(base: Path, reference: String): Path? {
        if (reference.startsWith("/") || reference.contains('\\') || reference.contains(':')) return null
        val root = base.toAbsolutePath().normalize()
        val target = root.resolve(reference).normalize()
        return target.takeIf { it.startsWith(root) && it != root }
    }

    /** The documents [definition] refers to, by reference; missing or oversized ones are left to the engine. */
    fun read(base: Path, definition: JsonNode): Map<String, String> =
        references(definition).take(MAX_SPECS).mapNotNull { reference ->
            val path = resolve(base, reference) ?: return@mapNotNull null
            if (!Files.isRegularFile(path) || Files.size(path) > MAX_BYTES) return@mapNotNull null
            reference to Files.readString(path, StandardCharsets.UTF_8)
        }.toMap()

    /** One document for the pickers as JSON, or the reason it could not be read. */
    fun document(base: Path, reference: String): Pair<JsonNode?, String?> {
        if (reference.startsWith("https://", ignoreCase = true))
            return null to "Documents at a URL are read by the engine on import; name a file next to this workflow to pick from it."
        val path = resolve(base, reference) ?: return null to "$reference must be a path relative to this workflow file."
        if (!Files.isRegularFile(path)) return null to "$reference not found next to this workflow."
        if (Files.size(path) > MAX_BYTES) return null to "$reference is larger than 1 MiB."
        return try {
            val loaded = Yaml(SafeConstructor(LoaderOptions())).load<Any>(Files.readString(path, StandardCharsets.UTF_8))
            MAPPER.valueToTree<JsonNode>(loaded) to null
        } catch (e: Exception) {
            null to "Could not read $reference: ${e.message}"
        }
    }
}
