package com.eventconductor.intellij

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Collections

/**
 * The IDE half of the graph editor's execution dock (ec-execution.js, built from the VS Code extension's
 * src/intellijExecution.ts). The page asks for named operations — `{id, op, args}` — and this class
 * decides the URL, method and credentials of each, so a page can never send a request of its own
 * choosing. It also keeps the processes this editor has started or read: Stop execution cancels only
 * one of those, never an id the page made up.
 *
 * The answer is `{id, ok: true, value}` or `{id, ok: false, message, status}`; [handle] never throws.
 */
internal class ExecutionHost(
    private val engine: () -> Engine,
    private val ui: Ui,
    /** The openapi:/asyncapi: documents a definition refers to, read next to its file, by reference. */
    private val specs: (JsonNode) -> Map<String, String> = { emptyMap() },
) {

    /** The configured test engine: its base URL and the transport [TryStepClient.api] gives. */
    interface Engine {
        val endpoint: String
        fun call(method: String, path: String, body: String? = null): JsonNode
    }

    /** What needs the IDE rather than the engine. Each may block (a dialog); none runs on the EDT here. */
    interface Ui {
        fun loadVariables(): String?
        fun copy(text: String)
        fun askExecutionId(recent: List<RecentRun>): String?
        fun notify(message: String)
        fun recent(): List<RecentRun>
        fun remember(run: RecentRun)
    }

    data class RecentRun(val id: String, val endpoint: String, val name: String)

    private var current: Engine? = null
    private val known: MutableSet<String> = Collections.synchronizedSet(LinkedHashSet())

    fun handle(payload: String, runName: String): String {
        val request = try { MAPPER.readTree(payload) } catch (e: Exception) { null }
        val id = request?.path("id")?.takeIf { it.isIntegralNumber }?.asLong() ?: return reply(0, error = "Invalid request.")
        val args = request.path("args")
        return try {
            reply(id, value = operation(request.path("op").asText(""), args, runName))
        } catch (e: TryStepClient.EngineException) {
            reply(id, error = e.message ?: "Execution request failed.", status = e.status)
        } catch (e: Exception) {
            reply(id, error = e.message ?: "Execution request failed.")
        }
    }

    private fun operation(op: String, args: JsonNode, runName: String): Any? = when (op) {
        "open" -> {
            val opened = engine()
            current = opened
            mapOf("endpoint" to opened.endpoint)
        }
        "start" -> {
            val runId = processId(args.path("runId").asText(null))
            val definition = args.path("definition")
            val variables = args.path("variables")
            if (!definition.isObject || !definition.path("steps").isArray) throw IllegalArgumentException("The workflow must have a steps array.")
            if (!variables.isObject) throw IllegalArgumentException("Input variables must be a JSON object.")
            val body = MAPPER.createObjectNode().put("runId", runId).set<ObjectNode>("definition", definition).set<ObjectNode>("variables", variables)
            val attached = specs(definition)
            if (attached.isNotEmpty()) body.set<ObjectNode>("specs", MAPPER.valueToTree(attached))
            val client = client()
            known += runId // before sending: a lost reply may still have started it, and Check/Stop must reach it
            ui.remember(RecentRun(runId, client.endpoint, runName))
            val result = client.call("POST", "test-runs", MAPPER.writeValueAsString(body))
            if (result.path("id").asText() != runId) throw TryStepClient.EngineException("The engine returned another execution identifier.")
            result
        }
        "graph" -> {
            val id = processId(args.path("id").asText(null))
            val graph = client().call("GET", "processes/${enc(id)}/graph")
            if (graph.path("process").path("id").asText() != id || !graph.path("definition").path("steps").isArray || !graph.path("steps").isArray) {
                throw TryStepClient.EngineException("The engine returned an invalid execution graph.")
            }
            known += id
            for (link in listOf(graph.path("process").path("continuedAs"), graph.path("process").path("continuedFrom"), graph.path("parentProcessId"))) {
                if (link.isTextual) known += processId(link.asText())
            }
            graph
        }
        "children" -> {
            val id = processId(args.path("id").asText(null))
            val page = args.path("page").takeIf { it.isInt && it.asInt() >= 0 }?.asInt() ?: throw IllegalArgumentException("Invalid child page.")
            val step = args.path("stepId").takeIf { it.isTextual }?.asText()
            val query = "?page=$page&size=20" + (step?.let { "&stepId=${enc(it)}" } ?: "")
            val result = client().call("GET", "processes/${enc(id)}/children$query")
            val content = result.path("content")
            if (!content.isArray || !result.path("totalPages").isInt || result.path("totalPages").asInt() < 0 || content.size() > 100) {
                throw TryStepClient.EngineException("The engine returned an invalid child-process page.")
            }
            for (child in content) known += processId(child.path("id").asText(null))
            result
        }
        "logs" -> {
            val result = client().call("GET", "processes/${enc(processId(args.path("id").asText(null)))}/logs")
            if (!result.isArray) throw TryStepClient.EngineException("The engine returned invalid execution logs.")
            result
        }
        "cancel" -> {
            val id = processId(args.path("id").asText(null))
            if (id !in known) throw IllegalArgumentException("This editor did not start or open execution $id; it will not cancel it.")
            val result = client().call("POST", "processes/${enc(id)}/cancel")
            if (result.path("processId").asText() != id || result.path("command").asText() != "cancel") {
                throw TryStepClient.EngineException("The engine returned an invalid cancellation acknowledgement.")
            }
            result
        }
        "loadVariables" -> ui.loadVariables()
        "copy" -> { ui.copy(args.path("text").asText("")); null }
        "askExecutionId" -> {
            val endpoint = client().endpoint
            ui.askExecutionId(ui.recent().filter { it.endpoint == endpoint })?.trim()?.takeIf { it.isNotEmpty() }?.let {
                processId(it).also { opened -> known += opened }
            }
        }
        "notify" -> { ui.notify(args.path("message").asText("Execution request failed.")); null }
        else -> throw IllegalArgumentException("Unknown operation '$op'.")
    }

    private fun client(): Engine = current ?: engine().also { current = it }

    private fun reply(id: Long, value: Any? = null, error: String? = null, status: Int? = null): String {
        val node = MAPPER.createObjectNode().put("id", id)
        if (error == null) node.put("ok", true).set<ObjectNode>("value", MAPPER.valueToTree(value))
        else node.put("ok", false).put("message", error).apply { status?.let { put("status", it) } }
        return MAPPER.writeValueAsString(node)
    }

    companion object {
        private val MAPPER = ObjectMapper()
        private val PROCESS_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,254}$")

        fun processId(value: String?): String =
            value?.takeIf { PROCESS_ID.matches(it) } ?: throw IllegalArgumentException("Invalid execution identifier.")

        private fun enc(value: String) = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

        /** The configured test engine, as [ExecutionHost] needs it. */
        fun configuredEngine(): Engine = engineOf(TestEngineSettings.client())

        /** Any engine client (remote test engine or the local one), as [ExecutionHost] needs it. */
        fun engineOf(client: TryStepClient): Engine {
            return object : Engine {
                override val endpoint = client.endpoint.toString()
                override fun call(method: String, path: String, body: String?) = client.api(method, path, body)
            }
        }
    }
}
