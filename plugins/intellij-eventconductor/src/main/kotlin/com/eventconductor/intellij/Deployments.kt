package com.eventconductor.intellij

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile

/**
 * "Deploy to engine": publishes the workflow in the editor — its text as it is, unsaved edits included — on the
 * local engine or the configured remote one, through the engine's deployment API
 * (`PUT /workflow/api/definitions/{id}`). Unlike Run Workflow, which runs a private draft, this replaces the
 * definition every client of that engine starts.
 */
internal object Deployments {

    /** The ids the engine accepts. */
    val ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,199}")

    sealed interface Result {
        data class Deployed(val id: String, val name: String, val version: Int, val previousVersion: Int?, val created: Boolean,
                            val changed: Boolean, val status: String) : Result
        data class Invalid(val message: String, val problems: List<String>) : Result
    }

    private val DECLARED_ID = Regex("""(?m)^id:\s*["']?([A-Za-z0-9][A-Za-z0-9._-]*)["']?\s*(#.*)?$""")
    private val JSON_ID = Regex("""^\s*\{[\s\S]*?"id"\s*:\s*"([^"]+)"""")

    /**
     * The id a document is deployed as: the one it declares (top-level `id:`), else its file name without the
     * workflow suffix — `reserva.ec.yaml` → `reserva`. Characters the engine does not take become `-`.
     */
    fun idFor(fileName: String, text: String): String {
        DECLARED_ID.find(text)?.let { return it.groupValues[1] }
        if (text.trimStart().startsWith("{")) JSON_ID.find(text)?.let { return it.groupValues[1] }
        val lower = fileName.lowercase()
        val suffix = (EcFiles.WORKFLOW_SUFFIXES + listOf(".json", ".yaml", ".yml")).filter { lower.endsWith(it) }.maxByOrNull { it.length }
        val base = if (suffix != null) fileName.dropLast(suffix.length) else fileName
        val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "-").trimStart('-', '.', '_').take(200)
        require(cleaned.isNotEmpty()) { "Cannot derive a definition id from '$fileName': declare one with id: in the file." }
        return cleaned
    }

    /** What the notification says about [result]. */
    fun describe(result: Result, engine: String): Pair<String, NotificationType> = when (result) {
        is Result.Deployed -> {
            val what = when {
                result.created -> "deployed as version ${result.version} (new)"
                result.changed -> "deployed as version ${result.version} (was ${result.previousVersion})"
                else -> "unchanged: version ${result.version} is already deployed"
            }
            val status = if (result.status != "ACTIVE") " Status ${result.status}: it does not start new processes." else ""
            "'${result.id}' $what on $engine.$status" to (if (result.status == "ACTIVE") NotificationType.INFORMATION else NotificationType.WARNING)
        }
        is Result.Invalid -> ("The engine refused the definition:\n" + result.problems.joinToString("\n") { "• $it" }
            .ifEmpty { result.message }) to NotificationType.ERROR
    }

    fun deploy(project: Project, file: VirtualFile) {
        val document = FileDocumentManager.getInstance().getDocument(file)
        val text = document?.text ?: VfsUtilCore.loadText(file)
        val id = try { idFor(file.name, text) } catch (e: IllegalArgumentException) {
            Messages.showErrorDialog(project, e.message, "Deploy to Engine"); return
        }
        val target = RunTargets.choose(project, "Deploy '$id'") ?: return
        if (target == RunTarget.REMOTE) {
            val remote = TestEngineSettings.url() ?: return
            val ok = Messages.showOkCancelDialog(project, "Deploy '$id' to $remote?\n\nIt becomes the definition every client of" +
                " that engine starts (a new version if it changed). Running processes keep their version.",
                "Deploy to Engine", "Deploy", "Cancel", Messages.getQuestionIcon())
            if (ok != Messages.OK) return
        }
        object : Task.Backgroundable(project, "Deploying '$id'", true) {
            override fun run(indicator: ProgressIndicator) {
                val (message, type) = try {
                    val client = RunTargets.client(project, target)
                    describe(client.deploy(id, text), client.endpoint.toString())
                } catch (e: Exception) {
                    (e.message ?: "The deployment failed.") to NotificationType.ERROR
                }
                ApplicationManager.getApplication().invokeLater {
                    NotificationGroupManager.getInstance().getNotificationGroup("EventConductor")
                        .createNotification("Deploy to engine", message, type).notify(project)
                }
            }
        }.queue()
    }
}

/** "EventConductor: Deploy to Engine" from the editor, its tab, the project view or the Tools menu. */
class DeployWorkflowAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        e.presentation.isEnabledAndVisible = e.project != null && file != null && !file.isDirectory && EcFiles.isWorkflow(file)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        Deployments.deploy(project, file)
    }
}
