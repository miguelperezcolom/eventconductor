package com.eventconductor.intellij.implementation

import com.eventconductor.intellij.implementation.ActionImplementations.CreateOptions
import com.eventconductor.intellij.implementation.ActionImplementations.Kind
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.UIUtil
import javax.swing.ButtonGroup
import javax.swing.JComponent

/**
 * "Create implementation…" for an ACTION step (from the graph, the gutter icon on its `id` line): asks the kind, the
 * package and the class name, writes the files into the module that holds the definition and opens the handler.
 *
 * Either kind depends on worker-api alone, so the handler runs embedded (worker-embedded) or in a remote worker over
 * Kafka (worker-kafka) without a change; the registration is never in the handler class.
 */
object CreateImplementation {

    /** Everything the dialog and the writer need, read from the project. */
    data class Plan(
        val stepId: String,
        val target: ActionImplementations.Target,
        val moduleRoot: VirtualFile,
        val defaultPackage: String,
        val build: ActionImplementations.BuildInfo,
        val contract: ExistingContract?,
        val workflowId: String?,
        val stepName: String?,
        val fields: ActionImplementations.StepFields,
        /** The step's `topic:`, if it names one. */
        val topic: String? = null,
    ) {
        val version: Int get() = target.version ?: contract?.version ?: 1
        val contractInterface: String get() = "${ActionImplementations.pascal(target.id)}V${version}Task"
    }

    data class ExistingContract(val file: VirtualFile, val version: Int, val group: String?)

    /** The nearest directory at or above [dir] with a pom.xml / build.gradle(.kts). */
    fun moduleRootOf(dir: VirtualFile?): VirtualFile? {
        var current = dir
        while (current != null) {
            if (listOf("pom.xml", "build.gradle", "build.gradle.kts").any { current!!.findChild(it) != null }) return current
            current = current.parent
        }
        return null
    }

    /** Reads what a create needs; null when [stepId] is not an ACTION of the definition. Call in a read action. */
    fun plan(project: Project, definition: VirtualFile, stepId: String): Plan? {
        val text = FileDocumentManager.getInstance().getDocument(definition)?.text ?: VfsUtilCore.loadText(definition)
        val parsed = ActionImplementations.parseDefinition(text)
        val action = ActionImplementations.actionSteps(parsed).firstOrNull { it.id == stepId } ?: return null
        val target = ActionImplementations.target(action.id, action.task)
        val moduleRoot = moduleRootOf(definition.parent) ?: project.guessProjectDir() ?: definition.parent
        val moduleFiles = ProjectImplementations.sources(project).filter { it.path.startsWith(moduleRoot.url + "/") }
        val buildFile = listOf("pom.xml", "build.gradle", "build.gradle.kts").firstNotNullOfOrNull { moduleRoot.findChild(it) }
        val build = ActionImplementations.buildInfo(buildFile?.let { VfsUtilCore.loadText(it) } ?: "")
        return Plan(stepId, target, moduleRoot, ActionImplementations.defaultPackage(moduleFiles), build, existingContract(project, target.id),
            parsed?.get("id")?.toString(), action.step["name"]?.toString(), ActionImplementations.stepFields(parsed, action.step),
            action.step["topic"]?.toString()?.takeIf { it.isNotBlank() })
    }

    /** A `.ectask` of the project with this id (its highest version). */
    private fun existingContract(project: Project, id: String): ExistingContract? =
        FilenameIndex.getAllFilesByExt(project, "ectask", GlobalSearchScope.projectScope(project)).mapNotNull { file ->
            val contract = ActionImplementations.parseDefinition(runCatching { VfsUtilCore.loadText(file) }.getOrDefault("")) ?: return@mapNotNull null
            if (contract["id"]?.toString() != id) return@mapNotNull null
            ExistingContract(file, (contract["version"] as? Number)?.toInt() ?: 1, contract["group"]?.toString())
        }.maxByOrNull { it.version }

    fun options(plan: Plan, kind: Kind, packageName: String, className: String) = CreateOptions(
        kind, packageName, className, plan.target.id, plan.version, plan.stepId, plan.workflowId, plan.stepName, plan.fields,
        group = plan.contract?.group ?: plan.build.group ?: plan.workflowId ?: "tasks", basePackage = plan.build.basePackage)

    /** The files of a create, minus the `.ectask` when the contract already exists. */
    fun filesFor(plan: Plan, options: CreateOptions): List<ActionImplementations.NewFile> =
        ActionImplementations.files(options).filter { !(plan.contract != null && it.path.endsWith(".ectask")) }

    /** Writes the files under [moduleRoot] in one undoable command; returns them in order. Call on the EDT. */
    fun write(project: Project, moduleRoot: VirtualFile, files: List<ActionImplementations.NewFile>): List<VirtualFile> {
        val written = mutableListOf<VirtualFile>()
        WriteCommandAction.runWriteCommandAction(project, "Create Step Implementation", null, Runnable {
            for (file in files) {
                val dir = VfsUtil.createDirectoryIfMissing(moduleRoot, file.path.substringBeforeLast('/', ""))
                    ?: error("Cannot create ${file.path.substringBeforeLast('/')}")
                val name = file.path.substringAfterLast('/')
                val vf = dir.findChild(name) ?: dir.createChildData(this, name)
                VfsUtil.saveText(vf, file.content)
                written += vf
            }
        })
        return written
    }

    /** The whole flow: plan, dialog, write, open. Call on the EDT. */
    fun start(project: Project, definition: VirtualFile, stepId: String) {
        FileDocumentManager.getInstance().getDocument(definition)?.let { FileDocumentManager.getInstance().saveDocument(it) }
        val plan = runReadAction { plan(project, definition, stepId) }
        if (plan == null) {
            Messages.showErrorDialog(project, "'$stepId' is not an ACTION step of ${definition.name}.", "Create Step Implementation")
            return
        }
        val dialog = CreateImplementationDialog(project, plan)
        if (!dialog.showAndGet()) return
        if (dialog.newWorker) {
            startWorker(project, plan, dialog.packageName, dialog.className)
            return
        }
        val options = options(plan, dialog.kind, dialog.packageName, dialog.className)
        val files = filesFor(plan, options)
        val existing = files.filter { plan.moduleRoot.findFileByRelativePath(it.path) != null }
        if (existing.isNotEmpty() && Messages.showYesNoDialog(project, existing.joinToString(", ") { it.path.substringAfterLast('/') } + " already exist. Overwrite?",
                "Create Step Implementation", Messages.getWarningIcon()) != Messages.YES) return
        val written = write(project, plan.moduleRoot, files)
        written.lastOrNull { it.name == options.className + ".java" }?.let { FileEditorManager.getInstance(project).openFile(it, true) }
        if (dialog.kind == Kind.CONTRACT && !plan.build.wired) {
            NotificationGroupManager.getInstance().getNotificationGroup("EventConductor").createNotification(
                "${plan.contractInterface} is generated at build time",
                "Into ${ActionImplementations.contractPackage(options.basePackage, options.group)}: add the workflow-maven-plugin's " +
                    "<b>generate-worker-sources</b> goal to ${plan.moduleRoot.name} (or inherit <b>task-module-parent</b>), then build.",
                NotificationType.INFORMATION).notify(project)
        }
    }
}

/**
 * "In a new worker service": the worker archetype's project, next to the module of the definition, serving this
 * step (its task id, version and topic) with a handler for its fields.
 */
private fun startWorker(project: Project, plan: CreateImplementation.Plan, packageName: String, className: String) {
    val parent = plan.moduleRoot.parent?.takeIf { it.findChild("pom.xml") != null } ?: project.guessProjectDir() ?: plan.moduleRoot
    val base = (plan.workflowId ?: plan.target.id).lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "tasks" }
    val artifactId = generateSequence(1) { it + 1 }.map { if (it == 1) "$base-worker" else "$base-worker-$it" }
        .first { parent.findChild(it) == null }
    val describe = "the ACTION step {@code ${plan.stepId}}" + (plan.workflowId?.let { " of workflow {@code $it}" } ?: "")
    com.eventconductor.intellij.worker.NewWorker.start(project, parent,
        com.eventconductor.intellij.worker.WorkerArchetype.Options(
            groupId = plan.build.group?.takeIf { it.contains('.') } ?: "com.example",
            artifactId = artifactId,
            packageName = packageName.ifEmpty { "com.example.worker" },
            topic = plan.topic ?: artifactId,
            stepId = plan.target.id,
            stepVersion = plan.version,
            handler = className),
        com.eventconductor.intellij.worker.NewWorker.StepHandler(describe, plan.fields, plan.topic))
}

/** Kind (contract, handler + registration, or a new worker service), package and class name of a new implementation. */
class CreateImplementationDialog(project: Project, private val plan: CreateImplementation.Plan) : DialogWrapper(project) {

    private val contract = JBRadioButton("Task contract (.ectask) + handler implementing ${plan.contractInterface}")
    private val handler = JBRadioButton("TaskHandler + registration")
    private val worker = JBRadioButton("In a new worker service (Spring Boot, Java, Micronaut or Quarkus)")
    private val packageField = JBTextField(plan.defaultPackage, 30)
    private val classField = JBTextField(ActionImplementations.defaultClassName(plan.target.id), 30)

    val kind: Kind get() = if (contract.isSelected) Kind.CONTRACT else Kind.HANDLER
    /** A worker service of its own instead of a class in this module. */
    val newWorker: Boolean get() = worker.isSelected
    val packageName: String get() = packageField.text.trim()
    val className: String get() = classField.text.trim()

    init {
        title = "Create the Implementation of '${plan.stepId}'"
        ButtonGroup().apply { add(contract); add(handler); add(worker) }
        // The contract when the module is set up for it (or the contract exists); the plain handler otherwise.
        (if (plan.build.wired || plan.contract != null) contract else handler).isSelected = true
        init()
    }

    private fun comment(text: String) = JBLabel("<html>$text</html>").apply {
        componentStyle = UIUtil.ComponentStyle.SMALL
        foreground = UIUtil.getContextHelpForeground()
    }

    override fun createCenterPanel(): JComponent {
        val contractNote = (plan.contract?.let { "Uses ${it.file.name} (version ${it.version}). " } ?: "Writes tasks/${plan.target.id}.ectask. ") +
            if (plan.build.wired) "This module generates the interface (generate-worker-sources is wired)."
            else "Needs the workflow-maven-plugin's generate-worker-sources goal (or the task-module-parent) to generate the interface."
        return FormBuilder.createFormBuilder()
            .addComponent(contract)
            .addComponent(comment("<b>Recommended to share the task between embedded and remote workers</b>: the contract is the " +
                "shared shape, the same handler runs in the engine (worker-embedded) or in a worker service over Kafka (worker-kafka). $contractNote"))
            .addVerticalGap(6)
            .addComponent(handler)
            .addComponent(comment("worker-api only: a handler class and a separate @Configuration registering it as " +
                "'${plan.target.id}'${plan.target.version?.let { "@$it" } ?: ""}. Moves to a Kafka worker unchanged."))
            .addVerticalGap(6)
            .addComponent(worker)
            .addComponent(comment("A project of its own, from the worker archetype: it asks the engine for this step's tasks over " +
                "HTTP (worker-remote, topic " + (plan.topic?.let { "'$it'" } ?: "to choose: the step names none") + ") and runs " +
                "this handler. Next: its name, framework and topic."))
            .addVerticalGap(8)
            .addLabeledComponent("Package:", packageField)
            .addLabeledComponent("Class name:", classField)
            .addComponent(comment("In ${plan.moduleRoot.name}/src/main/java. Input/Output from " + when (plan.fields.inputFrom) {
                "mapping" -> "the step's input/output mappings."
                "definition" -> "the definition's variables (a guess: trim it)."
                else -> "nothing known: empty records with a TODO."
            }))
            .panel
    }

    override fun getPreferredFocusedComponent(): JComponent = classField

    override fun doValidate(): ValidationInfo? = when {
        !ActionImplementations.isJavaPackage(packageName) -> ValidationInfo("Not a Java package name", packageField)
        !ActionImplementations.isJavaClassName(className) -> ValidationInfo("Not a Java class name", classField)
        else -> null
    }
}
