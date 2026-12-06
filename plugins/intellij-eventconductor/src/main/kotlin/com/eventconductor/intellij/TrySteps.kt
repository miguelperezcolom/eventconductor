package com.eventconductor.intellij

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.databind.node.ObjectNode
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.Constructor
import org.yaml.snakeyaml.nodes.NodeId
import org.yaml.snakeyaml.nodes.Tag
import org.yaml.snakeyaml.representer.Representer
import org.yaml.snakeyaml.resolver.Resolver
import org.yaml.snakeyaml.nodes.MappingNode
import org.yaml.snakeyaml.nodes.Node
import org.yaml.snakeyaml.nodes.ScalarNode
import org.yaml.snakeyaml.nodes.SequenceNode
import java.io.StringReader

/**
 * "Try a step" — the pure half, kept free of the platform so plain unit tests run it: where the tryable
 * steps of a definition are, the samples sidecar `<name>.ec.samples.yaml`, chaining a step's output into the
 * next try, the request body and how a result reads. Mirrors the VS Code extension's `trySteps.ts`.
 *
 * A trigger with `poll:` is tried the same way (`POST /workflow/api/try/poll`): it is a tryable "step" of type
 * [POLL_TYPE], a sample gives it a `cursor` instead of variables, and an executed poll's next cursor can be
 * carried into the next try of the same trigger.
 */
internal object TrySteps {

    /** Step types the engine can render; the first four it can also execute. */
    val EXECUTABLE_TYPES = listOf("HTTP_CALL", "LLM_CALL", "TRANSFORM", "RULE")
    val TRYABLE_TYPES = EXECUTABLE_TYPES + "PUBLISH_EVENT"

    /** The type a polling trigger has among the tryable things, as the engine's answer names it. */
    const val POLL_TYPE = "POLL"

    private val json = ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT)

    /** YAML 1.2 reading of plain scalars, as the VS Code side has it: `2026-12-01` is text (a cursor, say), not a date. */
    private class DatesAsText : Resolver() {
        override fun resolve(kind: NodeId, value: String?, implicit: Boolean): Tag =
            super.resolve(kind, value, implicit).let { if (it == Tag.TIMESTAMP) Tag.STR else it }
    }

    /** A step (or poll trigger) a ▶ can sit on: its id, type and where its `id` key starts (0-based line and column). */
    data class TryableStep(val id: String, val type: String, val name: String?, val line: Int, val column: Int) {
        val poll: Boolean get() = type == POLL_TYPE
        val executable: Boolean get() = poll || type in EXECUTABLE_TYPES
    }

    data class Sample(val name: String, val description: String?, val variables: Map<String, Any?>, val cursor: String? = null)

    /**
     * Every tryable step, inline PROCESS bodies included, and every trigger with `poll:` (type [POLL_TYPE]), in
     * document order. A document that does not parse has none.
     */
    fun tryableSteps(text: String): List<TryableStep> {
        val root = try {
            Yaml(LoaderOptions()).compose(StringReader(text))
        } catch (e: Exception) {
            return emptyList()
        } ?: return emptyList()
        val found = mutableListOf<TryableStep>()
        fun visit(steps: Node?) {
            if (steps !is SequenceNode) return
            for (item in steps.value) {
                if (item !is MappingNode) continue
                var idKey: ScalarNode? = null
                var id: String? = null
                var type: String? = null
                var name: String? = null
                var inner: Node? = null
                for (tuple in item.value) {
                    val key = (tuple.keyNode as? ScalarNode)?.value ?: continue
                    val value = tuple.valueNode
                    when (key) {
                        "id" -> { idKey = tuple.keyNode as ScalarNode; id = (value as? ScalarNode)?.value }
                        "type" -> type = (value as? ScalarNode)?.value
                        "name" -> name = (value as? ScalarNode)?.value
                        "steps" -> inner = value
                    }
                }
                val keyNode = idKey
                if (id != null && type in TRYABLE_TYPES && keyNode != null) {
                    // A JSON document quotes its keys: point at the quote, where the key's token starts.
                    found += TryableStep(id, type!!, name, keyNode.startMark.line, keyNode.startMark.column)
                }
                visit(inner)
            }
        }
        if (root is MappingNode) {
            val triggers = root.value.firstOrNull { (it.keyNode as? ScalarNode)?.value == "triggers" }?.valueNode
            (triggers as? SequenceNode)?.value?.filterIsInstance<MappingNode>()?.forEach { trigger ->
                val keys = trigger.value.associateBy { (it.keyNode as? ScalarNode)?.value }
                val idTuple = keys["id"] ?: return@forEach
                val id = (idTuple.valueNode as? ScalarNode)?.value ?: return@forEach
                if ("poll" !in keys) return@forEach
                val keyNode = idTuple.keyNode
                found += TryableStep(id, POLL_TYPE, (keys["name"]?.valueNode as? ScalarNode)?.value,
                    keyNode.startMark.line, keyNode.startMark.column)
            }
            visit(root.value.firstOrNull { (it.keyNode as? ScalarNode)?.value == "steps" }?.valueNode)
        }
        return found.sortedWith(compareBy({ it.line }, { it.column }))
    }

    fun isSamplesFile(name: String): Boolean = Regex("""\.ec\.samples\.ya?ml$""", RegexOption.IGNORE_CASE).containsMatchIn(name)

    /** The sidecar of a definition: `booking.ec.yaml`, `booking.ec`, `booking.workflow.yaml` → `booking.ec.samples.yaml`. */
    fun samplesName(definitionName: String): String =
        definitionName.replace(Regex("""(\.ec\.ya?ml|\.workflow\.ya?ml|\.ec|\.json|\.ya?ml)$""", RegexOption.IGNORE_CASE), "") +
            ".ec.samples.yaml"

    /** The samples a sidecar holds (`samples: [{name, description?, variables}]`). */
    fun parseSamples(text: String): List<Sample> {
        val root = try {
            Yaml(Constructor(LoaderOptions()), Representer(DumperOptions()), DumperOptions(), LoaderOptions(), DatesAsText())
                .load<Any?>(text)
        } catch (e: Exception) {
            throw IllegalArgumentException("The samples file is not valid YAML: ${e.message}")
        } ?: return emptyList()
        val list = (root as? Map<*, *>)?.get("samples") as? List<*>
            ?: throw IllegalArgumentException("The samples file needs a `samples:` list.")
        return list.mapIndexed { index, entry ->
            val map = entry as? Map<*, *> ?: throw IllegalArgumentException("Sample ${index + 1} is not a mapping.")
            val name = (map["name"] as? String)?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("Sample ${index + 1} has no name.")
            val variables = when (val value = map["variables"]) {
                null -> emptyMap()
                is Map<*, *> -> value.entries.associate { it.key.toString() to it.value }
                else -> throw IllegalArgumentException("Sample '$name': variables must be a mapping.")
            }
            val cursor = when (val value = map["cursor"]) {
                null -> null
                is Map<*, *>, is List<*> -> throw IllegalArgumentException("Sample '$name': cursor must be text.")
                else -> value.toString()
            }
            Sample(name, map["description"] as? String, variables, cursor)
        }
    }

    /** A first sidecar: one sample with the variables the step's templates read, blank — or a blank `cursor` for a poll trigger. */
    fun newSamplesFile(definitionText: String, stepId: String): String {
        val header = "# Sample variables for trying this definition's steps, and cursors for its poll triggers (EventConductor: Try Step).\n"
        val names = linkedSetOf<String>()
        val definition = try { Yaml(LoaderOptions()).load<Any?>(definitionText) } catch (e: Exception) { null }
        val triggers = (definition as? Map<*, *>)?.get("triggers") as? List<*> ?: emptyList<Any?>()
        if (triggers.any { (it as? Map<*, *>)?.let { t -> t["id"] == stepId && "poll" in t } == true }) {
            return header + "samples:\n  - name: example\n    description: A cursor for poll trigger '$stepId'\n    cursor: \"\"\n"
        }
        fun scan(value: Any?) {
            when (value) {
                is String -> Regex("""\$\{\s*([A-Za-z_][A-Za-z0-9_]*)""").findAll(value)
                    .map { it.groupValues[1] }
                    .filter { it !in setOf("secret", "process", "step", "now", "businessKey") }
                    .forEach { names += it }
                is Map<*, *> -> value.values.forEach(::scan)
                is List<*> -> value.forEach(::scan)
            }
        }
        scan(findStep(definition, stepId))
        val variables = names.joinToString("") { "\n      $it: \"\"" }
        return header +
            "samples:\n  - name: example\n    description: Variables step '$stepId' reads\n    variables:" +
            (if (names.isEmpty()) " {}" else variables) + "\n"
    }

    private fun findStep(definition: Any?, stepId: String): Any? {
        val steps = (definition as? Map<*, *>)?.get("steps") as? List<*> ?: return null
        for (step in steps) {
            if ((step as? Map<*, *>)?.get("id") == stepId) return step
            findStep(step, stepId)?.let { return it }
        }
        return null
    }

    /** The body of `POST /workflow/api/try/step`. */
    fun requestBody(definition: String, stepId: String, variables: Map<String, Any?>, mode: String): String =
        json.writeValueAsString(mapOf("definition" to definition, "stepId" to stepId, "variables" to variables, "mode" to mode))

    /** The body of `POST /workflow/api/try/poll`: a cursor (null: a first poll) instead of variables. */
    fun pollRequestBody(definition: String, triggerId: String, cursor: String?, mode: String): String =
        json.writeValueAsString(mapOf("definition" to definition, "triggerId" to triggerId, "cursor" to cursor, "mode" to mode))

    /** The body of a try of [step], and the endpoint it goes to (`step` or `poll`, under `/workflow/api/try/`). */
    fun request(definition: String, step: TryableStep, variables: Map<String, Any?>, cursor: String?, mode: String): Pair<String, String> =
        if (step.poll) "poll" to pollRequestBody(definition, step.id, cursor, mode)
        else "step" to requestBody(definition, step.id, variables, mode)

    /** The cursor an executed poll left for the next one, or null (rendered, failed, or none). */
    fun nextCursor(result: JsonNode): String? {
        if (result.path("outcome").asText() != "COMPLETED" || result.path("stepType").asText() != POLL_TYPE) return null
        return result.path("variables").path("__pollResult").path("cursor").takeIf { it.isTextual && it.asText().isNotEmpty() }?.asText()
    }

    /**
     * Chain mode: the next try's variables are the previous ones with what the step wrote laid over them and
     * what it removed taken out — as the process would hold them after it.
     */
    fun chainVariables(previous: Map<String, Any?>, result: JsonNode): Map<String, Any?> {
        val next = LinkedHashMap(previous)
        result.path("removed").forEach { next.remove(it.asText()) }
        if (result.path("outcome").asText() != "FAILED") {
            result.path("variables").fields().forEach { (name, value) ->
                next[name] = json.convertValue(value, Any::class.java)
            }
        }
        return next
    }

    /** One line about how the try went. */
    fun summary(result: JsonNode, sample: String): String {
        val verb = if (result.path("mode").asText() == "execute") "Executed" else "Rendered"
        val duration = result.path("durationMs").takeIf { it.isNumber }?.let { " in ${it.asLong()} ms" } ?: ""
        if (result.path("stepType").asText() == POLL_TYPE) {
            return "$verb poll trigger '${result.path("stepId").asText()}' with $sample: " + result.path("outcome").asText() + duration
        }
        return "$verb '${result.path("stepId").asText()}' (${result.path("stepType").asText()}) with '$sample': " +
            result.path("outcome").asText() + duration
    }

    /** What was sent: the request as the worker sent it when executed, else what the step would send. */
    fun sent(result: JsonNode): String {
        val sent = result.path("request").takeIf { it.isObject } ?: result.path("rendered")
        return if (sent.isMissingNode || sent.isNull) "" else json.writeValueAsString(sent)
    }

    /** What came back: the error, the response and the variables the step would write. */
    fun received(result: JsonNode): String {
        val node: ObjectNode = json.createObjectNode()
        result.path("error").takeIf { it.isTextual }?.let { node.set<JsonNode>("error", it) }
        result.path("response").takeIf { it.isObject }?.let { node.set<JsonNode>("response", it) }
        result.path("variables").takeIf { it.isObject && it.size() > 0 }?.let { node.set<JsonNode>("variables", it) }
        result.path("removed").takeIf { it.isArray && it.size() > 0 }?.let { node.set<JsonNode>("removed", it) }
        return json.writeValueAsString(node)
    }
}
