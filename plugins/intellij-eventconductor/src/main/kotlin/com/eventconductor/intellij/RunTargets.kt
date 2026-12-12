package com.eventconductor.intellij

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages

/** Where a run or a try goes: a local engine the plugin starts on the fly, or the configured remote test engine. */
internal enum class RunTarget { LOCAL, REMOTE }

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

    /** Asks on the EDT; returns null when cancelled. */
    fun choose(project: Project, title: String): RunTarget? {
        val remote = TestEngineSettings.url()
        val local = LocalEngineService.of(project).runningEndpoint
        val options = arrayOf(
            if (local != null) "Local engine (running at $local)" else "Local engine (start on the fly)",
            if (remote != null) "Remote: $remote" else "Remote engine (configure…)",
            "Cancel")
        val default = if (last(project) == RunTarget.REMOTE) 1 else 0
        val message = "Where should it run?\n\n" +
            "Local: an engine started by the IDE on 127.0.0.1, in memory, gone when it stops" +
            " (settings from ${LocalEngineJar.PROJECT_PROPERTIES} in the project root, if present).\n" +
            "Remote: the test engine set in EventConductor: Configure Test Engine."
        val choice = Messages.showDialog(project, message, title, options, default, Messages.getQuestionIcon())
        val target = when (choice) { 0 -> RunTarget.LOCAL; 1 -> RunTarget.REMOTE; else -> return null }
        if (target == RunTarget.REMOTE && remote == null) {
            TestEngineSettings.configure(project)
            if (TestEngineSettings.url() == null) return null
        }
        PropertiesComponent.getInstance(project).setValue(KEY, target.name)
        return target
    }

    /** [choose] from a background thread. */
    fun chooseFromBackground(project: Project, title: String): RunTarget? {
        var picked: RunTarget? = null
        ApplicationManager.getApplication().invokeAndWait({ picked = choose(project, title) }, ModalityState.defaultModalityState())
        return picked
    }

    /** The client for [target]; starts the local engine if it must. Blocks: never on the EDT. */
    fun client(project: Project, target: RunTarget): TryStepClient = when (target) {
        RunTarget.LOCAL -> TryStepClient(LocalEngineService.of(project).ensureRunning(), null, null)
        RunTarget.REMOTE -> TestEngineSettings.client()
    }

    /** What the graph's execution dock runs on: asks for the target, then resolves it. */
    fun engineForRun(project: Project): ExecutionHost.Engine {
        val target = chooseFromBackground(project, "Run Workflow") ?: throw IllegalStateException(NOT_CHOSEN)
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
        val project = e.project
        val current = LocalEngineSettings.jarOverride
        val choice = Messages.showDialog(project,
            "The local engine is downloaded from the EventConductor release (version ${LocalEngineSettings.version})" +
                (current?.let { ", unless a jar is set: currently $it" } ?: "") + ".",
            "Local Engine", arrayOf("Use a Jar…", "Download a Version…", "Use the Default Download", "Cancel"), 0, null)
        when (choice) {
            0 -> {
                val descriptor = FileChooserDescriptorFactory.createSingleFileDescriptor("jar").withTitle("Local Engine Jar")
                FileChooser.chooseFile(descriptor, project, null)?.let { LocalEngineSettings.jarOverride = it.path }
            }
            1 -> {
                val value = Messages.showInputDialog(project, "Engine version (a release with the dev engine jar):",
                    "Local Engine", null, LocalEngineSettings.version, null) ?: return
                try { LocalEngineSettings.version = value; LocalEngineSettings.jarOverride = null }
                catch (error: IllegalArgumentException) { Messages.showErrorDialog(project, error.message, "Local Engine") }
            }
            2 -> { LocalEngineSettings.jarOverride = null; LocalEngineSettings.version = LocalEngineJar.defaultVersion }
        }
    }
}
