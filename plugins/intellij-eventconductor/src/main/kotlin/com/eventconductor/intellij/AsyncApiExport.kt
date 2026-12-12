package com.eventconductor.intellij

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.LightVirtualFile
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import java.nio.file.Path
import java.time.Duration

/**
 * "Export AsyncAPI": the engine (local or the configured remote one) turns the workflow in the editor — unsaved edits
 * included, the AsyncAPI/OpenAPI documents it names attached — into its AsyncAPI 3.0 document
 * (`POST /workflow/api/asyncapi`), opened as an unsaved YAML editor. Nothing is deployed.
 */
internal object AsyncApiExport {
    private val MAPPER = ObjectMapper()

    /** The request body: the definition and the documents it names, read next to its file. */
    fun request(definition: JsonNode, specs: Map<String, String>): String {
        require(definition.isObject) { "The workflow must be a YAML or JSON object." }
        return MAPPER.writeValueAsString(mapOf("definition" to definition, "specs" to specs))
    }

    /** The engine's answer, when it is an AsyncAPI 3 document. */
    fun checked(result: JsonNode): JsonNode {
        if (!result.path("asyncapi").asText("").startsWith("3.")) throw TryStepClient.EngineException("The engine did not return an AsyncAPI 3 document.")
        return result
    }

    fun export(project: Project, file: VirtualFile) {
        val text = FileDocumentManager.getInstance().getDocument(file)?.text ?: VfsUtilCore.loadText(file)
        val target = RunTargets.choose(project, "Export AsyncAPI") ?: return
        object : Task.Backgroundable(project, "Exporting AsyncAPI", true) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    val definition = MAPPER.valueToTree<JsonNode>(Yaml(LoaderOptions()).load<Any?>(text))
                    val base = file.parent?.toNioPath() ?: Path.of(".")
                    val body = request(definition, SpecFiles.read(base, definition))
                    val result = try {
                        checked(RunTargets.client(project, target).api("POST", "asyncapi", body, Duration.ofSeconds(60)))
                    } catch (e: TryStepClient.EngineException) {
                        if (e.status == 404) throw TryStepClient.EngineException("The engine has no AsyncAPI export: update it to EventConductor 2.49 or later.", 404)
                        throw e
                    }
                    val options = DumperOptions().apply { defaultFlowStyle = DumperOptions.FlowStyle.BLOCK; width = 120 }
                    val yaml = Yaml(options).dump(MAPPER.convertValue(result, Map::class.java))
                    val name = file.nameWithoutExtension.removeSuffix(".ec").removeSuffix(".workflow") + ".asyncapi.yaml"
                    ApplicationManager.getApplication().invokeLater {
                        FileEditorManager.getInstance(project).openFile(LightVirtualFile(name, yaml), true)
                    }
                } catch (e: Exception) {
                    ApplicationManager.getApplication().invokeLater {
                        NotificationGroupManager.getInstance().getNotificationGroup("EventConductor")
                            .createNotification("Export AsyncAPI", e.message ?: "The export failed.", NotificationType.ERROR).notify(project)
                    }
                }
            }
        }.queue()
    }
}

/** "EventConductor: Export AsyncAPI" from the editor, its tab, the project view or the Tools menu. */
class ExportAsyncApiAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE)
        e.presentation.isEnabledAndVisible = e.project != null && file != null && !file.isDirectory && EcFiles.isWorkflow(file)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val file = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        AsyncApiExport.export(project, file)
    }
}
