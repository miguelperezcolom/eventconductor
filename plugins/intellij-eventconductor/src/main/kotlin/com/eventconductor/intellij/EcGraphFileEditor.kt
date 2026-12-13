package com.eventconductor.intellij

import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CustomShortcutSet
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.actionSystem.Shortcut
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.FileSaverDescriptor
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.fileEditor.FileEditorLocation
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.UserDataHolderBase
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import com.intellij.util.ui.UIUtil
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XBreakpointListener
import com.eventconductor.intellij.debug.NodeBreakpoints
import com.eventconductor.intellij.implementation.CreateImplementation
import com.eventconductor.intellij.implementation.ProjectImplementations
import com.intellij.psi.util.PsiModificationTracker
import com.intellij.util.Alarm
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLoadHandlerAdapter
import java.beans.PropertyChangeListener
import java.nio.charset.StandardCharsets
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.util.Base64
import javax.swing.JComponent
import javax.swing.KeyStroke

/**
 * The graph half of the split editor: a JCEF browser hosting the shared workflow-graph web
 * component, kept in sync with the file's document. The web page owns the JSON<->YAML conversion
 * (ec-yaml-edit.js, which writes an edit back as the smallest text change), so this class only shuttles the raw file text in and out.
 */
class EcGraphFileEditor(
    private val project: Project,
    private val file: VirtualFile,
) : UserDataHolderBase(), FileEditor {

    private val browser = JBCefBrowser()
    private val document: Document? = FileDocumentManager.getInstance().getDocument(file)
    private val onEdit = JBCefJSQuery.create(browser as JBCefBrowserBase)
    private val onExport = JBCefJSQuery.create(browser as JBCefBrowserBase)
    private val onHost = JBCefJSQuery.create(browser as JBCefBrowserBase)
    private val onDebug = JBCefJSQuery.create(browser as JBCefBrowserBase)
    private val nodeBreakpoints = NodeBreakpoints(project, file)
    // Go to / create the code behind an ACTION: the page asks through onImpl; the list is searched off the EDT.
    private val onImpl = JBCefJSQuery.create(browser as JBCefBrowserBase)
    private val implementationsAlarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)
    /** The refs last sent to the page: the only ones it may ask to open. */
    @Volatile private var implementationRefs: Set<String> = emptySet()
    @Volatile private var breakpointsQueued = false
    private val execution = ExecutionHost({ RunTargets.engineForRun(project, file) }, ExecutionUi(project))
    @Volatile private var runOnLoad = false
    @Volatile private var disposed = false

    @Volatile private var applyingFromGraph = false
    @Volatile private var pageReady = false

    private val documentListener = object : DocumentListener {
        override fun documentChanged(event: DocumentEvent) {
            if (!applyingFromGraph) pushToBrowser()
            pushBreakpoints() // lines moved: the same breakpoints may now sit in other steps
            pushImplementations()
        }
    }

    init {
        Disposer.register(this, browser)

        // Graph edit -> document. The payload is the full file text already in the file's format.
        onEdit.addHandler { text ->
            writeToDocument(text)
            null
        }

        // Graph export -> a file the user picks. JCEF has no download handler, so the page hands
        // the SVG over instead of trying to save it itself.
        onExport.addHandler { payload ->
            saveExport(payload)
            null
        }

        // Execution dock -> engine or IDE. Answered off the CEF thread: requests and dialogs take time.
        onHost.addHandler { payload ->
            ApplicationManager.getApplication().executeOnPooledThread {
                val reply = execution.handle(payload, file.name)
                if (disposed) return@executeOnPooledThread
                val id = runCatching { MAPPER.readTree(reply).path("id").asLong() }.getOrDefault(0L)
                val b64 = Base64.getEncoder().encodeToString(reply.toByteArray(StandardCharsets.UTF_8))
                exec("window.__ecHostReply && window.__ecHostReply($id, \"$b64\");")
            }
            null
        }

        // Graph -> debugger: a node's breakpoint dot (or F9), and the toolbar's Run / Debug locally.
        onDebug.addHandler { payload ->
            ApplicationManager.getApplication().invokeLater {
                if (disposed || project.isDisposed) return@invokeLater
                when {
                    payload.startsWith("toggle:") -> nodeBreakpoints.toggle(payload.removePrefix("toggle:"))
                    payload == "run" || payload == "debug" -> {
                        FileDocumentManager.getInstance().saveAllDocuments()
                        WorkflowRuns.launch(project, file, payload == "debug")
                    }
                }
            }
            null
        }
        // Graph -> IDE: "open:<ref>" (one of the refs sent) or "create:<stepId>".
        onImpl.addHandler { payload ->
            ApplicationManager.getApplication().invokeLater {
                if (disposed || project.isDisposed) return@invokeLater
                when {
                    payload.startsWith("open:") -> payload.removePrefix("open:").takeIf { it in implementationRefs }
                        ?.let { ProjectImplementations.navigate(project, it) }
                    payload.startsWith("create:") -> CreateImplementation.start(project, file, payload.removePrefix("create:"))
                }
            }
            null
        }
        // Any code change may add or remove an implementation: search again, coalesced.
        project.messageBus.connect(this).subscribe(PsiModificationTracker.TOPIC, PsiModificationTracker.Listener { pushImplementations() })
        project.messageBus.connect(this).subscribe(XBreakpointListener.TOPIC, object : XBreakpointListener<XBreakpoint<*>> {
            override fun breakpointAdded(breakpoint: XBreakpoint<*>) = pushBreakpoints()
            override fun breakpointRemoved(breakpoint: XBreakpoint<*>) = pushBreakpoints()
            override fun breakpointChanged(breakpoint: XBreakpoint<*>) = pushBreakpoints()
        })

        browser.jbCefClient.addLoadHandler(object : CefLoadHandlerAdapter() {
            override fun onLoadEnd(b: CefBrowser?, frame: CefFrame?, httpStatusCode: Int) {
                exec("window.__ecOnEdit = function(t){ ${onEdit.inject("t")} };")
                exec("window.__ecOnExport = function(p){ ${onExport.inject("p")} };")
                exec("window.__ecHostQuery = function(p){ ${onHost.inject("p")} };")
                exec("window.__ecOnDebug = function(p){ ${onDebug.inject("p")} };")
                exec("window.__ecOnImpl = function(p){ ${onImpl.inject("p")} };")
                exec("window.__ecSetTheme(${isDarkTheme()});")
                pageReady = true
                pushToBrowser()
                pushBreakpoints()
                pushImplementations()
                if (runOnLoad) { runOnLoad = false; runWorkflow() }
            }
        }, browser.cefBrowser)

        document?.addDocumentListener(documentListener, this)
        registerZoomShortcuts()
        browser.loadHTML(buildHtml())
    }

    /**
     * The editor toolbar's "Export Graph as SVG": asks the page to export, which takes the same
     * path as the graph's own export button and comes back through [onExport] to [saveExport].
     */
    fun requestExport() {
        if (!pageReady) return
        exec("(function(g){ if (g && g.requestExport) g.requestExport(); })(document.querySelector('eventconductor-workflow-graph'));")
    }

    /** "Run Workflow": opens the execution dock with its input variables, as the graph's ▶ Run workflow does. */
    fun runWorkflow() {
        if (!pageReady) { runOnLoad = true; return }
        exec("window.__ecRunWorkflow && window.__ecRunWorkflow();")
    }

    /**
     * A local debug run's step states on this graph (the overlay the execution dock uses: stepId → `{state, active}`),
     * or null to clear it. The page drops it by itself when the definition is edited.
     */
    fun showDebugOverlay(json: String?) {
        if (!pageReady) return
        exec("window.__ecSetDebugOverlay && window.__ecSetDebugOverlay(${b64(json)});")
    }

    /** The step a debug session of this file is stopped at (amber border, execution arrow), or null when it runs on. */
    fun showDebugStopped(stepId: String?) {
        if (!pageReady) return
        exec("window.__ecSetDebugStopped && window.__ecSetDebugStopped(${b64(stepId)});")
    }

    /** The node breakpoints: the steps with an EventConductor line breakpoint in their item. Coalesced, off the EDT's way. */
    private fun pushBreakpoints() {
        if (breakpointsQueued) return
        breakpointsQueued = true
        ApplicationManager.getApplication().invokeLater {
            breakpointsQueued = false
            if (disposed || !pageReady || project.isDisposed) return@invokeLater
            val json = MAPPER.writeValueAsString(nodeBreakpoints.current())
            exec("window.__ecSetBreakpoints && window.__ecSetBreakpoints(${b64(json)});")
        }
    }

    /** The code behind each ACTION step (stepId -> [{label, kind, ref, weak}]), searched in a read action off the EDT. */
    private fun pushImplementations() {
        if (disposed) return
        implementationsAlarm.cancelAllRequests()
        implementationsAlarm.addRequest({
            if (disposed || !pageReady || project.isDisposed) return@addRequest
            val text = runReadAction { document?.text } ?: return@addRequest
            val found = try { runReadAction { ProjectImplementations.find(project, text) } }
                catch (e: com.intellij.openapi.progress.ProcessCanceledException) { pushImplementations(); return@addRequest }
            implementationRefs = found.values.flatten().map { it.ref }.toSet()
            val json = MAPPER.writeValueAsString(found.mapValues { (_, list) ->
                list.map { mapOf("label" to it.label, "kind" to it.kind, "ref" to it.ref, "weak" to it.weak) }
            })
            exec("window.__ecSetImplementations && window.__ecSetImplementations(${b64(json)});")
        }, 400)
    }

    private fun b64(text: String?): String =
        text?.let { "\"" + Base64.getEncoder().encodeToString(it.toByteArray(StandardCharsets.UTF_8)) + "\"" } ?: "null"

    // Monitoring polls only while the graph is on screen, as in VS Code.
    override fun selectNotify() { if (pageReady) exec("window.__ecSetVisible && window.__ecSetVisible(true);") }
    override fun deselectNotify() { if (pageReady) exec("window.__ecSetVisible && window.__ecSetVisible(false);") }

    private fun exec(js: String) = browser.cefBrowser.executeJavaScript(js, browser.cefBrowser.url, 0)

    /**
     * Cmd/Ctrl + (or =), − and 0 zoom the graph while it has the focus. Registered on the browser
     * component, so they win over the IDE keymap there: Cmd/Ctrl + and − are the IDE's expand/collapse
     * (and Cmd/Ctrl 0 nothing useful), and as global shortcuts they never reached the page.
     */
    private fun registerZoomShortcuts() {
        val menu = if (System.getProperty("os.name").lowercase().contains("mac")) InputEvent.META_DOWN_MASK
                   else InputEvent.CTRL_DOWN_MASK
        fun bind(js: String, vararg keys: Pair<Int, Int>) {
            val shortcuts: Array<Shortcut> = keys.map { (code, extra) -> KeyboardShortcut(KeyStroke.getKeyStroke(code, menu or extra), null) }.toTypedArray()
            object : DumbAwareAction() {
                override fun actionPerformed(e: AnActionEvent) {
                    if (pageReady) exec("(function(g){ if (g && g.$js) g.$js(); })(document.querySelector('eventconductor-workflow-graph'));")
                }
            }.registerCustomShortcutSet(CustomShortcutSet(*shortcuts), browser.component, this)
        }
        bind("zoomIn", KeyEvent.VK_EQUALS to 0, KeyEvent.VK_PLUS to 0, KeyEvent.VK_EQUALS to InputEvent.SHIFT_DOWN_MASK,
            KeyEvent.VK_ADD to 0)
        bind("zoomOut", KeyEvent.VK_MINUS to 0, KeyEvent.VK_SUBTRACT to 0)
        bind("zoomToFit", KeyEvent.VK_0 to 0, KeyEvent.VK_NUMPAD0 to 0)
    }

    /** Dark vs light UI from the panel background luminance — avoids the removed isUnderDarcula(). */
    private fun isDarkTheme(): Boolean {
        val c = UIUtil.getPanelBackground()
        return (c.red * 0.299 + c.green * 0.587 + c.blue * 0.114) < 128
    }

    private fun pushToBrowser() {
        if (!pageReady) return
        val text = document?.text ?: ""
        val b64 = Base64.getEncoder().encodeToString(text.toByteArray(StandardCharsets.UTF_8))
        exec("window.__ecSetFileB64(\"$b64\");")
    }

    /**
     * Writes an exported graph where the user asks. The payload is the page's suggested file name
     * and the SVG, both base64 and joined by a dot — base64's alphabet has no dot, so the split
     * needs no escaping in the injected call.
     *
     * <p>The save dialog opens beside the definition the graph came from, named after it
     * (`orders.ec` -> `orders.svg`), which is where somebody exporting a picture of this file
     * expects to find it. The page's own suggestion (the workflow id) is only the fallback.
     */
    private fun saveExport(payload: String) {
        val dot = payload.indexOf('.')
        if (dot <= 0) return
        val decoder = Base64.getDecoder()
        val suggested = String(decoder.decode(payload.substring(0, dot)), StandardCharsets.UTF_8)
        val svg = String(decoder.decode(payload.substring(dot + 1)), StandardCharsets.UTF_8)
        val name = file.nameWithoutExtension.takeIf { it.isNotBlank() }?.let { "$it.svg" } ?: suggested
        ApplicationManager.getApplication().invokeLater {
            // Deprecated from 2025.1 in favour of FileSaverDescriptor(title, description) plus
            // withExtensionFilter, neither of which exists in 2024.2 (sinceBuild 242). Switch when the
            // plugin's minimum platform moves to 251; until then this is the only call both accept.
            @Suppress("DEPRECATION")
            val descriptor = FileSaverDescriptor("Export Workflow Graph", "Save the graph as an SVG image", "svg")
            val dialog = FileChooserFactory.getInstance().createSaveFileDialog(descriptor, project)
            val wrapper = dialog.save(file.parent, name) ?: return@invokeLater  // cancelled
            wrapper.file.writeText(svg, StandardCharsets.UTF_8)
        }
    }

    private fun writeToDocument(newText: String) {
        val doc = document ?: return
        ApplicationManager.getApplication().invokeLater {
            if (doc.text == newText) return@invokeLater
            applyingFromGraph = true
            try {
                WriteCommandAction.runWriteCommandAction(project, "Edit EventConductor Graph", null, Runnable {
                    // Only the span that differs: the caret, folding and undo steps of the text half stay put.
                    replaceChangedSpan(doc, newText)
                })
            } finally {
                applyingFromGraph = false
            }
        }
    }

    private fun buildHtml(): String {
        val yamlEdit = readResource("/webview/ec-yaml-edit.js")
        val bundle = readResource("/webview/workflow-graph.js")
        val main = readResource("/webview/ec-main.js")
        val graphState = readResource("/webview/graph-state.js")
        val dock = readResource("/webview/execution.js")
        val dockController = readResource("/webview/ec-execution.js")
        val dockCss = readResource("/webview/execution.css")
        val connectors = ConnectorCatalogue.toScriptJson(ConnectorCatalogue.read(ConnectorCatalogue.packSources() + projectConnectors()))
        return """
            <!DOCTYPE html><html><head><meta charset="UTF-8"/>
            <style>html,body{height:100%;margin:0}body{display:flex;flex-direction:column;overflow:hidden}
            eventconductor-workflow-graph{flex:1 1 auto;min-height:0}
            /* The dock's stylesheet speaks VS Code's theme variables; these are the IDE's light and dark. */
            body{--vscode-foreground:#1f2328;--vscode-editor-background:#ffffff;--vscode-panel-border:#d0d7de;
              --vscode-font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif;--vscode-editor-font-family:"JetBrains Mono",Menlo,monospace;
              --vscode-button-background:#3574f0;--vscode-button-foreground:#fff;--vscode-button-secondaryBackground:#ebecf0;
              --vscode-button-secondaryForeground:#1f2328;--vscode-button-secondaryHoverBackground:#dfe1e5;--vscode-focusBorder:#3574f0;
              --vscode-descriptionForeground:#6c707e;--vscode-input-background:#fff;--vscode-input-foreground:#1f2328;--vscode-input-border:#c9ccd6;
              --vscode-inputValidation-errorBackground:#fff0f0;--vscode-inputValidation-errorBorder:#e55765;--vscode-inputValidation-warningBackground:#fff6de;
              --vscode-errorForeground:#d0342c}
            body.ec-dark{--vscode-foreground:#dfe1e5;--vscode-editor-background:#1e1f22;--vscode-panel-border:#393b40;
              --vscode-button-background:#3574f0;--vscode-button-secondaryBackground:#2b2d30;--vscode-button-secondaryForeground:#dfe1e5;
              --vscode-button-secondaryHoverBackground:#393b40;--vscode-descriptionForeground:#868a91;--vscode-input-background:#1e1f22;
              --vscode-input-foreground:#dfe1e5;--vscode-input-border:#4e5157;--vscode-inputValidation-errorBackground:#402929;
              --vscode-inputValidation-errorBorder:#e55765;--vscode-inputValidation-warningBackground:#3d3223;--vscode-errorForeground:#f75464}
            </style><style>$dockCss</style></head>
            <body>
            <!-- no-expand: this editor pane is already the whole surface the graph can have -->
            <eventconductor-workflow-graph no-expand host-connector-catalogue host-execution host-local-run></eventconductor-workflow-graph>
            <script>$yamlEdit</script>
            <script type="module">$bundle</script>
            <script>customElements.whenDefined('eventconductor-workflow-graph').then(function(){
              document.querySelector('eventconductor-workflow-graph').setConnectorCatalogue($connectors);
            });</script>
            <script>$graphState</script>
            <script>$dock</script>
            <script>$dockController</script>
            <script>$main</script>
            </body></html>
        """.trimIndent()
    }

    /** The project's own .ecconnector files; none while the index is not ready. */
    private fun projectConnectors(): List<Pair<String, String>> = try {
        runReadAction {
            FilenameIndex.getAllFilesByExt(project, "ecconnector", GlobalSearchScope.projectScope(project))
                .take(500).map { it.path to VfsUtilCore.loadText(it) }
        }
    } catch (e: Exception) {
        emptyList()
    }

    companion object {
        private val MAPPER = com.fasterxml.jackson.databind.ObjectMapper()

        /** The open graph editors of [file] (alone or as the preview half of the split editor). */
        fun graphsOf(project: Project, file: VirtualFile): List<EcGraphFileEditor> =
            com.intellij.openapi.fileEditor.FileEditorManager.getInstance(project).getAllEditors(file).mapNotNull {
                it as? EcGraphFileEditor ?: (it as? com.intellij.openapi.fileEditor.TextEditorWithPreview)?.previewEditor as? EcGraphFileEditor
            }
    }

    private fun readResource(path: String): String =
        javaClass.getResourceAsStream(path)?.use { it.readBytes().toString(StandardCharsets.UTF_8) }
            ?: error("Missing plugin resource: $path — run the syncBundle Gradle task")

    override fun getComponent(): JComponent = browser.component
    override fun getPreferredFocusedComponent(): JComponent = browser.component
    override fun getName(): String = "Graph"
    override fun setState(state: FileEditorState) {}
    override fun isModified(): Boolean = false
    override fun isValid(): Boolean = true
    override fun addPropertyChangeListener(listener: PropertyChangeListener) {}
    override fun removePropertyChangeListener(listener: PropertyChangeListener) {}
    override fun getCurrentLocation(): FileEditorLocation? = null
    override fun getFile(): VirtualFile = file

    override fun dispose() {
        disposed = true
        Disposer.dispose(onHost)
        Disposer.dispose(onDebug)
        Disposer.dispose(onImpl)
        Disposer.dispose(onEdit)
        Disposer.dispose(onExport)
    }
}
