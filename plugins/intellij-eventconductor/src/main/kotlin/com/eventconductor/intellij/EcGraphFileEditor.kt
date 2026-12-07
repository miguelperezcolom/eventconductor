package com.eventconductor.intellij

import com.intellij.openapi.application.ApplicationManager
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
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLoadHandlerAdapter
import java.beans.PropertyChangeListener
import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.swing.JComponent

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

    @Volatile private var applyingFromGraph = false
    @Volatile private var pageReady = false

    private val documentListener = object : DocumentListener {
        override fun documentChanged(event: DocumentEvent) {
            if (!applyingFromGraph) pushToBrowser()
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

        browser.jbCefClient.addLoadHandler(object : CefLoadHandlerAdapter() {
            override fun onLoadEnd(b: CefBrowser?, frame: CefFrame?, httpStatusCode: Int) {
                exec("window.__ecOnEdit = function(t){ ${onEdit.inject("t")} };")
                exec("window.__ecOnExport = function(p){ ${onExport.inject("p")} };")
                exec("window.__ecSetTheme(${isDarkTheme()});")
                pageReady = true
                pushToBrowser()
            }
        }, browser.cefBrowser)

        document?.addDocumentListener(documentListener, this)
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

    private fun exec(js: String) = browser.cefBrowser.executeJavaScript(js, browser.cefBrowser.url, 0)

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
        val connectors = ConnectorCatalogue.toScriptJson(ConnectorCatalogue.read(ConnectorCatalogue.packSources() + projectConnectors()))
        return """
            <!DOCTYPE html><html><head><meta charset="UTF-8"/>
            <style>html,body{height:100%;margin:0}body{display:flex}
            eventconductor-workflow-graph{flex:1 1 auto;min-height:0}</style></head>
            <body>
            <!-- no-expand: this editor pane is already the whole surface the graph can have -->
            <eventconductor-workflow-graph no-expand host-connector-catalogue></eventconductor-workflow-graph>
            <script>$yamlEdit</script>
            <script type="module">$bundle</script>
            <script>customElements.whenDefined('eventconductor-workflow-graph').then(function(){
              document.querySelector('eventconductor-workflow-graph').setConnectorCatalogue($connectors);
            });</script>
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
        Disposer.dispose(onEdit)
        Disposer.dispose(onExport)
    }
}
