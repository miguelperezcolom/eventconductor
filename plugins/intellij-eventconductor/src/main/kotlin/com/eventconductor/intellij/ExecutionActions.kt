package com.eventconductor.intellij

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditorWithPreview
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VfsUtilCore
import java.awt.datatransfer.StringSelection

/** The dialogs, clipboard and recent-run list behind [ExecutionHost]: called off the EDT, they hop onto it. */
internal class ExecutionUi(private val project: Project) : ExecutionHost.Ui {

    private fun <T> onEdt(block: () -> T): T {
        var result: Result<T>? = null
        ApplicationManager.getApplication().invokeAndWait({ result = runCatching(block) }, ModalityState.defaultModalityState())
        return result!!.getOrThrow()
    }

    override fun loadVariables(): String? = onEdt {
        val descriptor = FileChooserDescriptorFactory.createSingleFileDescriptor("json").withTitle("Load Execution Variables")
        val chosen = FileChooser.chooseFile(descriptor, project, null) ?: return@onEdt null
        if (chosen.length > 1_048_576) throw IllegalArgumentException("The input file is too large (maximum 1 MiB).")
        VfsUtilCore.loadText(chosen)
    }

    override fun copy(text: String) = onEdt { CopyPasteManager.getInstance().setContents(StringSelection(text)) }

    override fun askExecutionId(recent: List<ExecutionHost.RecentRun>): String? = onEdt {
        val hint = if (recent.isEmpty()) "" else "\n\nRecent runs on this engine:\n" +
            recent.take(8).joinToString("\n") { "${it.name}  ${it.id}" }
        Messages.showInputDialog(project, "Execution ID:$hint", "Open EventConductor Execution", null,
            recent.firstOrNull()?.id ?: "", null)
    }

    override fun notify(message: String) = onEdt {
        if (message == RunTargets.NOT_CHOSEN || message == RunTargets.HANDED_OFF) {
            // The user closed the engine chooser, or the run went to a local process: nothing went wrong.
        } else if (message.contains("Configure Test Engine")) {
            val choice = Messages.showOkCancelDialog(project, message, "Run Workflow", "Configure Test Engine…", "Cancel", null)
            if (choice == Messages.OK) TestEngineSettings.configure(project)
        } else {
            Messages.showErrorDialog(project, message, "Run Workflow")
        }
    }

    override fun recent(): List<ExecutionHost.RecentRun> =
        PropertiesComponent.getInstance(project).getList(RECENT)?.mapNotNull { line ->
            line.split('\t').takeIf { it.size == 3 }?.let { ExecutionHost.RecentRun(it[0], it[1], it[2]) }
        } ?: emptyList()

    override fun remember(run: ExecutionHost.RecentRun) {
        val entries = listOf(run) + recent().filter { it.id != run.id || it.endpoint != run.endpoint }
        PropertiesComponent.getInstance(project).setList(RECENT, entries.take(20).map { "${it.id}\t${it.endpoint}\t${it.name.replace('\t', ' ')}" })
    }

    private companion object { const val RECENT = "eventconductor.executions" }
}

/**
 * "EventConductor: Run Workflow" from the editor or the project view: opens the definition's graph and
 * its execution dock, where the input variables are filled in and the run starts — the same place as
 * the graph's own ▶ Run workflow.
 */
class RunWorkflowAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        e.presentation.isEnabledAndVisible = e.project != null && file != null && EcFiles.isWorkflow(file) && Jcef.isAvailable
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        val editors = FileEditorManager.getInstance(project).openFile(file, true)
        val split = editors.filterIsInstance<TextEditorWithPreview>().firstOrNull()
        val graph = split?.previewEditor as? EcGraphFileEditor ?: editors.filterIsInstance<EcGraphFileEditor>().firstOrNull()
        if (graph == null) {
            Messages.showErrorDialog(project, "Open this workflow in the EventConductor graph editor to run it.", "Run Workflow")
            return
        }
        // The graph half must be on screen for the dock to show.
        if (split != null && !graph.component.isShowing) split.setLayout(TextEditorWithPreview.Layout.SHOW_EDITOR_AND_PREVIEW)
        graph.runWorkflow()
    }
}
