package com.eventconductor.intellij

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.vfs.VirtualFile

/**
 * Where a run or a try goes: a local engine the plugin starts on the fly, or the configured remote test engine. A
 * whole-workflow run from the graph may also go to a process of its own (the local runner, run or debugged).
 */
internal enum class RunTarget { LOCAL, REMOTE, PROCESS, PROCESS_DEBUG }

/**
 * The explicit choice between the two targets. It is asked each time a run or a try starts, with the last
 * choice of this project as the default button, so the target is always visible and never implied. Choosing
 * Local starts the engine when it is not running; choosing a remote engine that is not configured yet opens
 * its configuration first.
 */
internal object RunTargets {
    private const val KEY = "eventconductor.runTarget"

    /** Thrown when the user closes the chooser: the caller stops quietly, without an error dialog. */
    const val NOT_CHOSEN = "No engine was chosen."

    fun last(project: Project): RunTarget? =
        PropertiesComponent.getInstance(project).getValue(KEY)?.let { runCatching { RunTarget.valueOf(it) }.getOrNull() }

    /** Thrown when the run went to a local process instead: the dock stays closed, quietly. */
    const val HANDED_OFF = "The workflow runs as a local process."

    /**
     * Asks on the EDT; returns null when cancelled. [processes] adds the local runner (run or debug a process of its
     * own) — only for a whole-workflow run, not for a try.
     */
    fun choose(project: Project, title: String, processes: Boolean = false): RunTarget? {
        val remote = TestEngineSettings.url()
        val local = LocalEngineService.of(project).runningEndpoint
        val targets = buildList {
            add(RunTarget.LOCAL); add(RunTarget.REMOTE)
            if (processes) { add(RunTarget.PROCESS); add(RunTarget.PROCESS_DEBUG) }
        }
        val options = (targets.map {
            when (it) {
                RunTarget.LOCAL -> if (local != null) "Local engine (running at $local)" else "Local engine (start on the fly)"
                RunTarget.REMOTE -> if (remote != null) "Remote: $remote" else "Remote engine (configure…)"
                RunTarget.PROCESS -> "Run locally (process)"
                RunTarget.PROCESS_DEBUG -> "Debug locally (process)"
            }
        } + "Cancel").toTypedArray()
        val default = targets.indexOf(last(project)).coerceAtLeast(0)
        val message = "Where should it run?\n\n" +
            "Local: an engine started by the IDE on 127.0.0.1, in memory, gone when it stops" +
            " (settings from ${LocalEngineJar.PROJECT_PROPERTIES} in the project root, if present).\n" +
            "Remote: the test engine set in EventConductor: Configure Test Engine." +
            (if (processes) "\nLocally (process): the local runner runs this workflow in a process of its own and exits," +
                " like a main — its console asks for USER_TASKs; Debug stops at breakpoints in the definition." else "")
        val choice = Messages.showDialog(project, message, title, options, default, Messages.getQuestionIcon())
        val target = targets.getOrNull(choice) ?: return null
        if (target == RunTarget.REMOTE && remote == null) {
            TestEngineSettings.configure(project)
            if (TestEngineSettings.url() == null) return null
        }
        PropertiesComponent.getInstance(project).setValue(KEY, target.name)
        return target
    }

    /** [choose] from a background thread. */
    fun chooseFromBackground(project: Project, title: String, processes: Boolean = false): RunTarget? {
        var picked: RunTarget? = null
        ApplicationManager.getApplication().invokeAndWait({ picked = choose(project, title, processes) }, ModalityState.defaultModalityState())
        return picked
    }

    /** The client for [target]; starts the local engine if it must. Blocks: never on the EDT. */
    fun client(project: Project, target: RunTarget): TryStepClient = when (target) {
        RunTarget.LOCAL -> TryStepClient(LocalEngineService.of(project).ensureRunning(), null, null)
        RunTarget.REMOTE -> TestEngineSettings.client()
        RunTarget.PROCESS, RunTarget.PROCESS_DEBUG -> throw IllegalArgumentException("A local process is not an engine.")
    }

    /**
     * What the graph's execution dock runs on: asks for the target, then resolves it. A local process instead starts
     * [file]'s run configuration (Run or Debug) and ends the dock's request with [HANDED_OFF].
     */
    fun engineForRun(project: Project, file: VirtualFile): ExecutionHost.Engine {
        val target = chooseFromBackground(project, "Run Workflow", processes = true) ?: throw IllegalStateException(NOT_CHOSEN)
        if (target == RunTarget.PROCESS || target == RunTarget.PROCESS_DEBUG) {
            ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed) {
                    FileDocumentManager.getInstance().saveAllDocuments() // the runner reads the file from disk
                    WorkflowRuns.launch(project, file, target == RunTarget.PROCESS_DEBUG)
                }
            }
            throw IllegalStateException(HANDED_OFF)
        }
        return ExecutionHost.engineOf(client(project, target))
    }
}

class StartLocalEngineAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project?.let { LocalEngineService.of(it).runningEndpoint == null } ?: false
    }
    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        object : Task.Backgroundable(project, "Starting the local EventConductor engine", true) {
            override fun run(indicator: ProgressIndicator) {
                try { LocalEngineService.of(project).ensureRunning() } catch (error: Exception) {
                    ApplicationManager.getApplication().invokeLater {
                        Messages.showErrorDialog(project, error.message ?: "The local engine did not start.", "Local Engine")
                    }
                }
            }
        }.queue()
    }
}

class StopLocalEngineAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT
    override fun update(e: AnActionEvent) {
        e.presentation.isEnabled = e.project?.let { LocalEngineService.of(it).runningEndpoint != null } ?: false
    }
    override fun actionPerformed(e: AnActionEvent) { e.project?.let { LocalEngineService.of(it).stop() } }
}

/** The engine version to download, or a jar of your own (an engine built from source, or offline). */
class ConfigureLocalEngineAction : AnAction() {
    override fun actionPerformed(e: AnActionEvent) {
        LocalEngineSettings.configure(e.project, LocalEngineJar.JAR, "Local Engine")
    }
}
