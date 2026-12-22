package com.eventconductor.intellij

import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VfsUtilCore
import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

/**
 * "Draw with Mateu": creates the `<name>.ui.yaml` of a `<name>.form.yaml`, if it has none, and opens it. It is a
 * Mateu page, which Mateu's plugin opens in its visual editor.
 */
class DrawFormAction : AnAction() {

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        e.presentation.isEnabledAndVisible =
            e.project != null && e.getData(CommonDataKeys.VIRTUAL_FILE)?.let { EcFiles.isForm(it) } == true
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val form = e.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        val name = EcFiles.formBase(form.name)?.plus(".ui.yaml") ?: return
        val drawing = form.parent.findChild(name) ?: try {
            val text = FileDocumentManager.getInstance().getDocument(form)?.text ?: VfsUtilCore.loadText(form)
            val first = firstDrawing(text)
            WriteCommandAction.writeCommandAction(project).withName("Draw Form").compute<com.intellij.openapi.vfs.VirtualFile, Exception> {
                form.parent.createChildData(this, name).also { VfsUtil.saveText(it, first) }
            }
        } catch (problem: Exception) {
            Messages.showErrorDialog(project, problem.message ?: "The form could not be read", "Draw with Mateu")
            return
        }
        FileEditorManager.getInstance(project).openFile(drawing, true)
    }

    companion object {

        /**
         * The form's entries one under another, to be arranged from there. A field's label and type are there for the
         * editor's canvas; what the task shows of it is always what the form says.
         */
        fun firstDrawing(form: String): String {
            val fields = (Yaml(SafeConstructor(LoaderOptions())).load<Any?>(form) as? Map<*, *>)?.get("fields") as? List<*>
            val content = fields.orEmpty().filterIsInstance<Map<*, *>>().filter { it["id"] != null }.map { field ->
                linkedMapOf<String, Any?>(
                    "type" to "FormField",
                    "id" to field["id"].toString(),
                    "label" to (field["label"] ?: field["text"] ?: field["id"]).toString(),
                    "dataType" to (field["dataType"] ?: "string"),
                ).apply { field["stereotype"]?.let { put("stereotype", it) } }
            }
            val options = DumperOptions().apply { defaultFlowStyle = DumperOptions.FlowStyle.BLOCK }
            return Yaml(options).dump(mapOf("layout" to linkedMapOf("type" to "VerticalLayout", "content" to content)))
        }
    }
}
