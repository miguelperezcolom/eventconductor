package com.eventconductor.intellij.debug

import com.eventconductor.intellij.EcGraphFileEditor
import com.eventconductor.intellij.LocalRunner
import com.fasterxml.jackson.databind.JsonNode
import com.intellij.execution.ExecutionResult
import com.intellij.execution.process.ProcessAdapter
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.ui.ExecutionConsole
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.ui.MessageType
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.ColoredTextContainer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerUtil
import com.intellij.xdebugger.XExpression
import com.intellij.xdebugger.XSourcePosition
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XBreakpointHandler
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.evaluation.XDebuggerEditorsProvider
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XCompositeNode
import com.intellij.xdebugger.frame.XExecutionStack
import com.intellij.xdebugger.frame.XNamedValue
import com.intellij.xdebugger.frame.XStackFrame
import com.intellij.xdebugger.frame.XSuspendContext
import com.intellij.xdebugger.frame.XValueChildrenList
import com.intellij.xdebugger.frame.XValueGroup
import com.intellij.xdebugger.frame.XValueModifier
import com.intellij.xdebugger.frame.XValueNode
import com.intellij.xdebugger.frame.XValuePlace
import com.intellij.xdebugger.frame.presentation.XRegularValuePresentation
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Debugs one local run over DAP (modules/workflow-runner/DEBUG-PROTOCOL.md). The runner was started with
 * `--debug 0` as the process of [execution]; [port] completes when it prints where it listens. Until then breakpoints
 * are only collected; once connected they are sent, then `configurationDone` starts the run.
 *
 * Every outgoing message goes through one sequential executor, so `setBreakpoints` always reaches the runner before
 * `configurationDone`, and nothing blocks the EDT.
 */
internal class WorkflowDebugProcess(
    session: XDebugSession,
    private val execution: ExecutionResult,
    private val port: CompletableFuture<Int>,
    private val definition: String,
) : XDebugProcess(session) {

    private val queue = AppExecutorUtil.createBoundedApplicationPoolExecutor("EventConductor debugger", 1)
    @Volatile private var client: DapClient? = null
    @Volatile private var configured = false
    @Volatile private var sessionReady = false
    @Volatile private var lastThread = 1
    private val initialized = CompletableFuture<Unit>()
    private val lineBreakpoints = LinkedHashMap<String, MutableList<XLineBreakpoint<WorkflowBreakpointProperties>>>()
    @Volatile private var failures = false
    private val graph = GraphLighting(session.project, definition)

    private val lineHandler = object : XBreakpointHandler<XLineBreakpoint<WorkflowBreakpointProperties>>(WorkflowLineBreakpointType::class.java) {
        override fun registerBreakpoint(breakpoint: XLineBreakpoint<WorkflowBreakpointProperties>) {
            val path = breakpoint.fileUrl.removePrefix("file://")
            synchronized(lineBreakpoints) { lineBreakpoints.getOrPut(path) { mutableListOf() }.apply { remove(breakpoint); add(breakpoint) } }
            if (client != null) queue.execute { sendBreakpoints(path) }
        }
        override fun unregisterBreakpoint(breakpoint: XLineBreakpoint<WorkflowBreakpointProperties>, temporary: Boolean) {
            val path = breakpoint.fileUrl.removePrefix("file://")
            synchronized(lineBreakpoints) { lineBreakpoints[path]?.remove(breakpoint) }
            if (client != null) queue.execute { sendBreakpoints(path) }
        }
    }

    private val failureHandler = object : XBreakpointHandler<XBreakpoint<XBreakpointProperties<*>>>(WorkflowFailureBreakpointType::class.java) {
        override fun registerBreakpoint(breakpoint: XBreakpoint<XBreakpointProperties<*>>) {
            failures = true
            if (client != null) queue.execute { sendFailures() }
        }
        override fun unregisterBreakpoint(breakpoint: XBreakpoint<XBreakpointProperties<*>>, temporary: Boolean) {
            failures = false
            if (client != null) queue.execute { sendFailures() }
        }
    }

    init {
        port.whenComplete { value, error ->
            if (error != null || value == null) return@whenComplete
            queue.execute { connect(value) }
        }
    }

    // ---- connection ----

    private fun connect(port: Int) {
        try {
            val socket = openSocket(port)
            val dap = DapClient(socket.getInputStream(), socket.getOutputStream(), ::onEvent) { failure ->
                failure?.let { console("The debugger connection failed: ${it.message}") }
            }.start()
            client = dap
            dap.request("initialize", DapRequests.initialize()).get(30, TimeUnit.SECONDS)
            dap.request("launch", DapClient.MAPPER.createObjectNode())  // answered once the run starts; not awaited
            initialized.get(30, TimeUnit.SECONDS)
            val paths = synchronized(lineBreakpoints) { lineBreakpoints.keys.toList() }
            paths.forEach { sendBreakpoints(it) }
            sendFailures()
            maybeConfigurationDone()
        } catch (e: Exception) {
            console("Could not attach the debugger to the runner on port $port: ${e.message ?: e}")
            session.reportError("Could not attach the EventConductor debugger: ${e.message ?: e}")
        }
    }

    /** The runner prints its line before it accepts; retry briefly in case the socket lags behind it. */
    private fun openSocket(port: Int): Socket {
        var last: IOException? = null
        repeat(50) {
            try { return Socket(InetAddress.getLoopbackAddress(), port) } catch (e: IOException) { last = e; Thread.sleep(100) }
        }
        throw last ?: IOException("Could not connect")
    }

    private fun maybeConfigurationDone() {
        val dap = client ?: return
        if (!sessionReady || configured || !initialized.isDone) return
        configured = true
        dap.request("configurationDone").whenComplete { _, error -> error?.let { console("configurationDone failed: ${it.message}") } }
    }

    override fun sessionInitialized() {
        sessionReady = true
        queue.execute { maybeConfigurationDone() }
    }

    private fun sendBreakpoints(path: String) {
        val dap = client ?: return
        val breakpoints = synchronized(lineBreakpoints) { lineBreakpoints[path]?.toList() ?: emptyList() }
        val args = DapRequests.setBreakpoints(path, breakpoints.map {
            DapRequests.LineBreakpoint(it.line, it.conditionExpression?.expression, it.properties?.hitCount)
        })
        dap.request("setBreakpoints", args).whenComplete { body, error ->
            if (error != null) { breakpoints.forEach { session.setBreakpointInvalid(it, error.message) }; return@whenComplete }
            DapRequests.verified(body).zip(breakpoints).forEach { (state, breakpoint) ->
                if (state.verified) session.setBreakpointVerified(breakpoint)
                else session.setBreakpointInvalid(breakpoint, state.message ?: "This line is in no step.")
            }
        }
    }

    private fun sendFailures() {
        client?.request("setExceptionBreakpoints", DapRequests.setExceptionBreakpoints(failures))
    }

    // ---- events ----

    private fun onEvent(event: String, body: JsonNode) {
        when (event) {
            "initialized" -> initialized.complete(Unit)
            "stopped" -> {
                val threadId = body.path("threadId").asInt(lastThread)
                lastThread = threadId
                queue.execute { suspendAt(threadId) }
            }
            "eventconductor.step" -> graph.step(body)
            "continued" -> graph.resumed()
            "terminated" -> graph.finish()
            // "output": the process console already shows everything the runner prints; nothing to mirror.
        }
    }

    private fun suspendAt(threadId: Int) {
        val dap = client ?: return
        try {
            val threads = dap.request("threads").get(10, TimeUnit.SECONDS).path("threads")
                .map { it.path("id").asInt() to it.path("name").asText("process ${it.path("id").asInt()}") }
                .ifEmpty { listOf(threadId to "process") }
            val frames = dap.request("stackTrace", DapRequests.stackTrace(threadId)).get(10, TimeUnit.SECONDS)
                .path("stackFrames").map { WorkflowFrame(this, it) }
            val stacks = threads.map { (id, name) -> WorkflowStack(this, id, name, if (id == threadId) frames else null) }
            val active = stacks.firstOrNull { it.threadId == threadId } ?: WorkflowStack(this, threadId, "process", frames)
            session.positionReached(WorkflowSuspendContext(active, stacks))
        } catch (e: Exception) {
            console("The debugger could not read where the run stopped: ${e.message ?: e}")
        }
    }

    internal fun request(command: String, args: JsonNode? = null): CompletableFuture<JsonNode> =
        client?.request(command, args) ?: CompletableFuture.failedFuture(IOException("The debugger is not connected yet."))

    private fun console(text: String) {
        execution.processHandler.notifyTextAvailable("$text\n", ProcessOutputTypes.SYSTEM)
    }

    private fun threadOf(context: XSuspendContext?): Int =
        (context?.activeExecutionStack as? WorkflowStack)?.threadId ?: lastThread

    // ---- commands ----

    override fun resume(context: XSuspendContext?) { graph.resumed(); request("continue", DapRequests.thread(threadOf(context))) }
    override fun startStepOver(context: XSuspendContext?) { graph.resumed(); request("next", DapRequests.thread(threadOf(context))) }
    override fun startStepInto(context: XSuspendContext?) { graph.resumed(); request("stepIn", DapRequests.thread(threadOf(context))) }
    override fun startStepOut(context: XSuspendContext?) { graph.resumed(); request("stepOut", DapRequests.thread(threadOf(context))) }
    override fun startPausing() { request("pause", DapRequests.thread(lastThread)) }

    override fun runToPosition(position: XSourcePosition, context: XSuspendContext?) {
        session.reportMessage("Run to cursor is not supported in workflows: set a breakpoint on the step and resume.", MessageType.INFO)
    }

    override fun stop() {
        graph.finish()
        val dap = client ?: run { queue.shutdown(); return }
        queue.execute {
            runCatching { dap.request("terminate", DapRequests.terminate()).get(3, TimeUnit.SECONDS) }
            dap.close()
        }
        queue.shutdown()
    }

    override fun getEditorsProvider(): XDebuggerEditorsProvider = WorkflowEditorsProvider
    override fun getBreakpointHandlers(): Array<XBreakpointHandler<*>> = arrayOf(lineHandler, failureHandler)
    override fun createConsole(): ExecutionConsole = execution.executionConsole
    override fun doGetProcessHandler(): ProcessHandler = execution.processHandler
}

/** Reads the runner's `EventConductor debugger listening on 127.0.0.1:<port>` line off stdout. */
internal class DebugPortWatcher(private val port: CompletableFuture<Int>) : ProcessAdapter() {
    private val line = StringBuilder()
    override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) {
        if (port.isDone || outputType != ProcessOutputTypes.STDOUT) return
        synchronized(line) {
            line.append(event.text)
            LocalRunner.debugPort(line.toString())?.let { port.complete(it); line.setLength(0); return }
            val lastBreak = line.lastIndexOf("\n")
            if (lastBreak >= 0) line.delete(0, lastBreak + 1)
        }
    }
    override fun processTerminated(event: ProcessEvent) {
        port.completeExceptionally(IOException("The runner ended before its debugger listened (exit code ${event.exitCode})."))
    }
}

private class WorkflowSuspendContext(private val active: WorkflowStack, private val stacks: List<WorkflowStack>) : XSuspendContext() {
    override fun getActiveExecutionStack(): XExecutionStack = active
    override fun getExecutionStacks(): Array<XExecutionStack> = stacks.toTypedArray()
}

/** A DAP thread: one workflow process (the started one is 1, child processes follow). */
private class WorkflowStack(private val process: WorkflowDebugProcess, val threadId: Int, name: String,
                            private val prefetched: List<WorkflowFrame>?) : XExecutionStack(name, AllIcons.Debugger.ThreadSuspended) {
    override fun getTopFrame(): XStackFrame? = prefetched?.firstOrNull()

    override fun computeStackFrames(firstFrameIndex: Int, container: XStackFrameContainer) {
        if (prefetched != null) { container.addStackFrames(prefetched.drop(firstFrameIndex), true); return }
        process.request("stackTrace", DapRequests.stackTrace(threadId)).whenComplete { body, error ->
            if (error != null) container.errorOccurred(error.message ?: "stackTrace failed")
            else container.addStackFrames(body.path("stackFrames").map { WorkflowFrame(process, it) }.drop(firstFrameIndex), true)
        }
    }
}

/** A step: the stopped one on top, then the ones that led to it, newest first. */
private class WorkflowFrame(private val process: WorkflowDebugProcess, json: JsonNode) : XStackFrame() {
    val id = json.path("id").asInt()
    private val name = json.path("name").asText("step")
    private val path = json.path("source").path("path").takeIf { it.isTextual }?.asText()
    private val line = json.path("line").asInt(0)
    private val position: XSourcePosition? by lazy {
        val file: VirtualFile? = path?.let { LocalFileSystem.getInstance().findFileByPath(it) }
        if (file != null && line > 0) XDebuggerUtil.getInstance().createPosition(file, line - 1) else null
    }

    override fun getEqualityObject(): Any = id
    override fun getSourcePosition(): XSourcePosition? = position
    override fun getEvaluator(): XDebuggerEvaluator = WorkflowEvaluator(process, id)

    override fun customizePresentation(component: ColoredTextContainer) {
        component.append(name, SimpleTextAttributes.REGULAR_ATTRIBUTES)
        if (line > 0) component.append("  :$line", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        component.setIcon(AllIcons.Debugger.Frame)
    }

    /** The Variables scope's variables at the top (editable), then Step, Sent and Output as groups. */
    override fun computeChildren(node: XCompositeNode) {
        process.request("scopes", DapRequests.scopes(id)).whenComplete { body, error ->
            if (error != null) { node.setErrorMessage(error.message ?: "scopes failed"); return@whenComplete }
            val scopes = body.path("scopes").toList()
            val variables = scopes.firstOrNull { it.path("name").asText() == VARIABLES }
            val others = scopes.filter { it !== variables }
            fun withGroups(list: XValueChildrenList): XValueChildrenList = list.also {
                others.forEach { scope -> it.addBottomGroup(ScopeGroup(process, scope.path("name").asText(), scope.path("variablesReference").asInt())) }
            }
            val reference = variables?.path("variablesReference")?.asInt() ?: 0
            if (reference <= 0) { node.addChildren(withGroups(XValueChildrenList()), true); return@whenComplete }
            process.request("variables", DapRequests.variables(reference)).whenComplete { vars, failed ->
                val list = XValueChildrenList()
                if (failed == null) vars.path("variables").forEach { list.add(WorkflowValue.of(process, it, editableIn = reference)) }
                node.addChildren(withGroups(list), true)
            }
        }
    }

    companion object { const val VARIABLES = "Variables" }
}

private class ScopeGroup(private val process: WorkflowDebugProcess, name: String, private val reference: Int) : XValueGroup(name) {
    override fun isAutoExpand() = name == "Step"
    override fun computeChildren(node: XCompositeNode) = WorkflowValue.children(process, reference, node, editable = false)
}

/** A value as the runner shows it; objects and lists expand through their `variablesReference`. */
private class WorkflowValue(
    private val process: WorkflowDebugProcess, name: String, private val value: String, private val type: String?,
    private val reference: Int, private val evaluateName: String?, private val editableIn: Int?,
) : XNamedValue(name) {

    override fun computePresentation(node: XValueNode, place: XValuePlace) {
        val icon = if (reference > 0) AllIcons.Debugger.Value else AllIcons.Debugger.Db_primitive
        node.setPresentation(icon, XRegularValuePresentation(value, type), reference > 0)
    }

    override fun computeChildren(node: XCompositeNode) = children(process, reference, node, editable = false)

    override fun getEvaluationExpression(): String? = evaluateName

    override fun getModifier(): XValueModifier? = editableIn?.let { parent ->
        object : XValueModifier() {
            override fun getInitialValueEditorText(): String = value
            override fun setValue(expression: XExpression, callback: XModificationCallback) {
                process.request("setVariable", DapRequests.setVariable(parent, name, expression.expression)).whenComplete { _, error ->
                    if (error != null) callback.errorOccurred(error.message ?: "setVariable failed") else callback.valueModified()
                }
            }
        }
    }

    companion object {
        fun of(process: WorkflowDebugProcess, json: JsonNode, editableIn: Int?) = WorkflowValue(process,
            json.path("name").asText(), json.path("value").asText(""), json.path("type").takeIf { it.isTextual }?.asText(),
            json.path("variablesReference").asInt(0), json.path("evaluateName").takeIf { it.isTextual }?.asText(), editableIn)

        fun children(process: WorkflowDebugProcess, reference: Int, node: XCompositeNode, editable: Boolean) {
            if (reference <= 0) { node.addChildren(XValueChildrenList.EMPTY, true); return }
            process.request("variables", DapRequests.variables(reference)).whenComplete { body, error ->
                if (error != null) { node.setErrorMessage(error.message ?: "variables failed"); return@whenComplete }
                val list = XValueChildrenList()
                body.path("variables").forEach { list.add(of(process, it, if (editable) reference else null)) }
                node.addChildren(list, true)
            }
        }
    }
}

/** Evaluate / watches / hover: an expression over the stopped process's variables, e.g. `nights * 2` or `guest.name`. */
private class WorkflowEvaluator(private val process: WorkflowDebugProcess, private val frameId: Int) : XDebuggerEvaluator() {
    override fun evaluate(expression: String, callback: XEvaluationCallback, expressionPosition: XSourcePosition?) {
        process.request("evaluate", DapRequests.evaluate(expression, frameId, "watch")).whenComplete { body, error ->
            if (error != null) callback.errorOccurred(error.message ?: "evaluate failed")
            else callback.evaluated(WorkflowValue(process, expression, body.path("result").asText(""),
                body.path("type").takeIf { it.isTextual }?.asText(), body.path("variablesReference").asInt(0), expression, null))
        }
    }

    /** Hover: the dotted name under the mouse (`guest.name` in `${guest.name}`). */
    override fun getExpressionRangeAtOffset(project: com.intellij.openapi.project.Project, document: Document, offset: Int,
                                            sideEffectsAllowed: Boolean): TextRange? {
        val text = document.charsSequence
        if (offset < 0 || offset >= text.length) return null
        fun part(c: Char) = c.isLetterOrDigit() || c == '_' || c == '.'
        if (!part(text[offset])) return null
        var start = offset; var end = offset
        while (start > 0 && part(text[start - 1])) start--
        while (end < text.length && part(text[end])) end++
        while (start < end && text[start] == '.') start++
        while (end > start && text[end - 1] == '.') end--
        return if (end > start && !text[start].isDigit()) TextRange(start, end) else null
    }
}

/**
 * The custom `eventconductor.step` event lights the graph editor of the debugged definition, when it is open: the
 * current step active, the others in their state. Only the started process (thread 1) is drawn — its definition is
 * the file being debugged; child processes run other definitions.
 */
internal class GraphLighting(
    private val project: com.intellij.openapi.project.Project,
    private val path: String,
    /** Where the state goes (overlay JSON or null, the stopped step or null); by default the file's open graphs. */
    private val sink: ((overlay: String?, stopped: String?) -> Unit)? = null,
) {
    private val states = LinkedHashMap<String, Pair<String, Boolean>>()
    @Volatile private var scheduled = false
    /** The step the run is stopped at, for the graph's debug marker; null while it runs. */
    @Volatile private var stopped: String? = null

    fun step(body: JsonNode) {
        if (body.path("threadId").asInt(1) != 1) return
        val step = body.path("stepId").takeIf { it.isTextual }?.asText() ?: return
        val isStop = body.path("stopped").asBoolean(false)
        synchronized(states) {
            if (isStop) states.replaceAll { _, v -> v.first to false }
            states[step] = body.path("status").asText("RUNNING") to isStop
        }
        if (isStop) stopped = step
        push()
    }

    /** Resume / step: the debug marker goes until the next stop. */
    fun resumed() {
        if (stopped == null) return
        stopped = null
        synchronized(states) { states.replaceAll { _, v -> v.first to false } }
        push(final = true)
    }

    /** At the end the states stay (the path the run took) and nothing is current. */
    fun finish() {
        stopped = null
        synchronized(states) { states.replaceAll { _, v -> v.first to false } }
        push(final = true)
    }

    private fun overlay(final: Boolean): String = synchronized(states) {
        val node = DapClient.MAPPER.createObjectNode()
        states.forEach { (id, v) ->
            val entry = node.putObject(id).put("state", v.first)
            if (!final && (v.second || (v.first == "RUNNING" && states.values.none { it.second }))) entry.put("active", true)
        }
        DapClient.MAPPER.writeValueAsString(node)
    }

    private fun push(final: Boolean = false) {
        if (scheduled && !final) return
        scheduled = true
        ApplicationManager.getApplication().invokeLater {
            scheduled = false
            if (project.isDisposed) return@invokeLater
            val json = overlay(final).takeIf { it != "{}" }
            val at = stopped
            sink?.let { it(json, at); return@invokeLater }
            val file = LocalFileSystem.getInstance().findFileByPath(path) ?: return@invokeLater
            EcGraphFileEditor.graphsOf(project, file).forEach { it.showDebugOverlay(json); it.showDebugStopped(at) }
        }
    }
}
