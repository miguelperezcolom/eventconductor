package com.eventconductor.intellij.debug

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode

/** The arguments of the DAP requests the plugin sends, built from plain values: tested without an IDE. */
internal object DapRequests {
    private val mapper get() = DapClient.MAPPER

    fun initialize(): ObjectNode = mapper.createObjectNode()
        .put("clientID", "intellij-eventconductor").put("clientName", "IntelliJ EventConductor")
        .put("adapterID", "eventconductor").put("pathFormat", "path")
        .put("linesStartAt1", true).put("columnsStartAt1", true)
        .put("supportsVariableType", true).put("supportsRunInTerminalRequest", false)

    /** A line breakpoint as the IDE holds it: a 0-based line, and the condition / hit count typed in. */
    data class LineBreakpoint(val line0: Int, val condition: String? = null, val hitCondition: String? = null)

    /** `setBreakpoints` for one definition file: every breakpoint in it, 1-based lines, in the order given. */
    fun setBreakpoints(path: String, breakpoints: List<LineBreakpoint>): ObjectNode {
        val args = mapper.createObjectNode()
        args.putObject("source").put("path", path).put("name", path.substringAfterLast('/').substringAfterLast('\\'))
        val list = args.putArray("breakpoints")
        val lines = args.putArray("lines")
        for (bp in breakpoints) {
            val node = list.addObject().put("line", bp.line0 + 1)
            bp.condition?.trim()?.takeIf { it.isNotEmpty() }?.let { node.put("condition", it) }
            bp.hitCondition?.trim()?.takeIf { it.isNotEmpty() }?.let { node.put("hitCondition", it) }
            lines.add(bp.line0 + 1)
        }
        args.put("sourceModified", false)
        return args
    }

    fun setExceptionBreakpoints(failures: Boolean): ObjectNode = mapper.createObjectNode().also {
        val filters = it.putArray("filters")
        if (failures) filters.add(FAILURE_FILTER)
    }

    /** What a `setBreakpoints` answer says about each breakpoint sent, in the same order. */
    data class Verified(val verified: Boolean, val line: Int?, val message: String?)

    fun verified(body: JsonNode): List<Verified> = body.path("breakpoints").map {
        Verified(it.path("verified").asBoolean(false), it.path("line").takeIf { l -> l.isInt }?.asInt(),
            it.path("message").takeIf { m -> m.isTextual }?.asText())
    }

    fun thread(threadId: Int): ObjectNode = mapper.createObjectNode().put("threadId", threadId)

    fun stackTrace(threadId: Int): ObjectNode = thread(threadId).put("startFrame", 0).put("levels", 200)

    fun scopes(frameId: Int): ObjectNode = mapper.createObjectNode().put("frameId", frameId)

    fun variables(reference: Int): ObjectNode = mapper.createObjectNode().put("variablesReference", reference)

    fun setVariable(reference: Int, name: String, value: String): ObjectNode =
        variables(reference).put("name", name).put("value", value)

    fun evaluate(expression: String, frameId: Int?, context: String): ObjectNode =
        mapper.createObjectNode().put("expression", expression).put("context", context).also { node -> frameId?.let { node.put("frameId", it) } }

    fun terminate(): ObjectNode = mapper.createObjectNode().put("restart", false)

    fun disconnect(): ObjectNode = mapper.createObjectNode().put("terminateDebuggee", true)

    const val FAILURE_FILTER = "failure"
}
