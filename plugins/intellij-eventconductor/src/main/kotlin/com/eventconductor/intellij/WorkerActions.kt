package com.eventconductor.intellij

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiElement
import io.mateu.workflow.codegen.ContractFromStep
import io.mateu.workflow.codegen.ContractYaml
import io.mateu.workflow.codegen.WorkerGenerator
import io.mateu.workflow.codegen.WorkerSpec
import io.mateu.workflow.codegen.WorkerTarget
import org.yaml.snakeyaml.Yaml

/**
 * "Generate Worker…": from a task contract, or from the ACTION step under the caret of a workflow (which first
 * drafts `<task>.ectask.yaml` next to the workflow and sets `task:` on the step, touching nothing else). Then a
 * target and a name, and worker-codegen's WorkerGenerator writes the project — the same output as the Maven goal
 * `generate-worker` and the console. Starter files already there (the handler, its test, the build file) are kept.
 */
internal object WorkerGeneration {

    private val mapper = ObjectMapper()

    /** The ACTION step whose block holds [line] (0-based), or null. */
    fun stepAt(text: String, line: Int): JsonNode? {
        val lines = text.split('\n')
        val idLine = Regex("""^(\s*(?:-\s+)?)id:\s*["']?([^"'#\s]+)["']?\s*(#.*)?$""")
        var i = minOf(line, lines.size - 1)
        while (i >= 0) {
            val match = idLine.find(lines[i])
            if (match != null) {
                val step = findStep(parse(text), match.groupValues[2])
                if (step != null) return if (ContractFromStep.applies(step)) step else null
            }
            i--
        }
        return null
    }

    fun parse(text: String): JsonNode = TaskProjectScaffolder.parseContract(text)

    private fun findStep(node: JsonNode?, id: String): JsonNode? {
        val steps = node?.get("steps") ?: return null
        if (!steps.isArray) return null
        for (step in steps) {
            if (step.path("id").asText() == id && step.has("type")) return step
            findStep(step, id)?.let { return it }
        }
        return null
    }

    /** From a step: write the contract next to the workflow, set `task:`, then generate. */
    fun fromStep(project: Project, workflow: VirtualFile, step: JsonNode) {
        val text = FileDocumentManager.getInstance().getDocument(workflow)?.text ?: VfsUtil.loadText(workflow)
        val contract = ContractFromStep.contract(step, null)
        val id = contract.get("id").asText()
        val ref = id + "@" + contract.get("version").asInt()
        val dir = workflow.parent
        val existing = dir.findChild("$id.ectask.yaml") ?: dir.findChild("$id.ectask")
        val contractText = existing?.let { VfsUtil.loadText(it) } ?: ContractYaml.write(contract)
        val edited = ContractFromStep.withTaskReference(text, step.path("id").asText(), ref)
        WriteCommandAction.runWriteCommandAction(project, "Generate Worker", null, {
            if (existing == null) {
                VfsUtil.saveText(dir.createChildData(this, "$id.ectask.yaml"), contractText)
            }
            if (edited != null && edited != text) {
                val document = FileDocumentManager.getInstance().getDocument(workflow)
                if (document != null) document.setText(edited) else VfsUtil.saveText(workflow, edited)
            }
        })
        if (edited == null && !step.has("task")) {
            Messages.showInfoMessage(project, "Add `task: $ref` to step '${step.path("id").asText()}' by hand (a JSON definition is not edited).", "Generate Worker")
        }
        fromContract(project, parse(contractText), contractText, text, workflow.name)
    }

    /** From a contract: ask for the target and the folder, generate, then offer the local engine. */
    fun fromContract(project: Project, contract: JsonNode, contractText: String, workflowText: String?, workflowName: String?) {
        val targets = WorkerTarget.values()
        val choice = Messages.showChooseDialog(project, "Generate a worker for task ${contract.path("id").asText()} in:",
            "Generate Worker", null, targets.map { it.label() }.toTypedArray(), WorkerTarget.JAVA_HTTP.label())
        if (choice < 0) return
        val target = targets[choice]
        val defaultName = contract.path("id").asText() + "-" + target.id()
        val name = Messages.showInputDialog(project, "Project folder (in the project root)", "Generate Worker", null, defaultName, null)
            ?.takeIf { it.isNotBlank() } ?: return
        val spec = WorkerSpec(target, contract, contractText, null, name, null, null, null, workflowText, workflowName)
        val generated = WorkerGenerator().generate(spec)
        val base = project.guessProjectDir() ?: return
        var kept = 0
        WriteCommandAction.runWriteCommandAction(project, "Generate Worker", null, {
            val root = base.findChild(name) ?: base.createChildDirectory(this, name)
            for (file in generated.files()) {
                if (file.starter() && root.findFileByRelativePath(file.path()) != null) { kept++; continue }
                write(root, file.path(), file.content())
            }
        })
        if (target.usesHttpWorkerApi()) offerLocalEngine(project, base, contract.path("topic").asText(contract.path("id").asText()))
        Messages.showInfoMessage(project, "Generated $name (${target.label()})." +
            (if (kept > 0) " Kept $kept file(s) of yours." else "") + " See its README to run it.", "Generate Worker")
    }

    /** HTTP workers need the engine to serve their topic: add it to eventconductor-dev.properties and start the local engine. */
    private fun offerLocalEngine(project: Project, base: VirtualFile, topic: String) {
        val answer = Messages.showYesNoDialog(project,
            "Serve topic '$topic' to HTTP workers on the local engine (adds it to ${LocalEngineJar.PROJECT_PROPERTIES}) and start it?",
            "Generate Worker", null)
        if (answer != Messages.YES) return
        WriteCommandAction.runWriteCommandAction(project) {
            val file = base.findChild(LocalEngineJar.PROJECT_PROPERTIES) ?: base.createChildData(this, LocalEngineJar.PROJECT_PROPERTIES)
            VfsUtil.saveText(file, withTopic(VfsUtil.loadText(file), topic))
        }
        object : Task.Backgroundable(project, "Starting the local EventConductor engine", true) {
            override fun run(indicator: ProgressIndicator) {
                try {
                    val service = LocalEngineService.of(project)
                    if (service.runningEndpoint != null) service.stop()   // it reads the properties on start
                    service.ensureRunning()
                } catch (error: Exception) {
                    ApplicationManager.getApplication().invokeLater {
                        Messages.showErrorDialog(project, error.message ?: "The local engine did not start.", "Local Engine")
                    }
                }
            }
        }.queue()
    }

    /** The properties text with HTTP workers on and [topic] among their topics. */
    fun withTopic(text: String, topic: String): String {
        val lines = text.lines().toMutableList()
        while (lines.isNotEmpty() && lines.last().isBlank()) lines.removeAt(lines.size - 1)
        if (lines.none { it.trim().startsWith("workflow.workers.http.enabled") }) lines.add("workflow.workers.http.enabled=true")
        val index = lines.indexOfFirst { it.trim().startsWith("workflow.workers.http.topics") }
        if (index < 0) {
            lines.add("workflow.workers.http.topics=$topic")
        } else {
            val current = lines[index].substringAfter('=').split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (topic !in current) lines[index] = "workflow.workers.http.topics=" + (current + topic).joinToString(",")
        }
        return lines.joinToString("\n") + "\n"
    }

    private fun write(root: VirtualFile, relativePath: String, content: String) {
        val segments = relativePath.split('/')
        var dir = root
        for (i in 0 until segments.size - 1) dir = dir.findChild(segments[i]) ?: dir.createChildDirectory(this, segments[i])
        val file = dir.findChild(segments.last()) ?: dir.createChildData(this, segments.last())
        VfsUtil.saveText(file, content)
    }
}

/** Editor and project-view action: on a `.ectask.yaml`, or on a workflow with the caret on an ACTION step. */
class GenerateWorkerAction : AnAction() {
    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun update(event: AnActionEvent) {
        val file = event.getData(CommonDataKeys.VIRTUAL_FILE)
        event.presentation.isEnabledAndVisible = file != null && (EcFiles.isTask(file) || EcFiles.isWorkflow(file))
    }

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val file = event.getData(CommonDataKeys.VIRTUAL_FILE) ?: return
        try {
            if (EcFiles.isTask(file)) {
                val text = VfsUtil.loadText(file)
                WorkerGeneration.fromContract(project, WorkerGeneration.parse(text), text, null, null)
                return
            }
            val editor = event.getData(CommonDataKeys.EDITOR)
            val text = editor?.document?.text ?: VfsUtil.loadText(file)
            val step = editor?.let { WorkerGeneration.stepAt(text, it.caretModel.logicalPosition.line) }
            if (step == null) {
                Messages.showErrorDialog(project, "Put the caret on an ACTION step, or run this on a task contract (.ectask.yaml).", "Generate Worker")
                return
            }
            WorkerGeneration.fromStep(project, file, step)
        } catch (error: Exception) {
            Messages.showErrorDialog(project, error.message ?: error.toString(), "Generate Worker")
        }
    }
}

/** Alt+Enter on an ACTION step of a workflow: Generate worker… */
class GenerateWorkerIntention : PsiElementBaseIntentionAction() {
    override fun getFamilyName() = "EventConductor"
    override fun getText() = "Generate worker…"
    override fun startInWriteAction() = false

    override fun isAvailable(project: Project, editor: Editor?, element: PsiElement): Boolean {
        val file = element.containingFile?.virtualFile ?: return false
        if (editor == null || !EcFiles.isWorkflow(file)) return false
        return try {
            WorkerGeneration.stepAt(editor.document.text, editor.caretModel.logicalPosition.line) != null
        } catch (e: Exception) {
            false
        }
    }

    override fun invoke(project: Project, editor: Editor?, element: PsiElement) {
        val file = element.containingFile?.virtualFile ?: return
        val step = editor?.let { WorkerGeneration.stepAt(it.document.text, it.caretModel.logicalPosition.line) } ?: return
        ApplicationManager.getApplication().invokeLater { WorkerGeneration.fromStep(project, file, step) }
    }
}
