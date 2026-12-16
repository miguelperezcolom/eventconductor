package com.eventconductor.intellij.worker

import com.eventconductor.intellij.ReleaseJar
import com.eventconductor.intellij.implementation.ActionImplementations
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.UIUtil
import javax.swing.JComponent

/**
 * A new worker service in the project: the worker archetype's project ([WorkerArchetype]) written into a folder of its
 * own, added to the reactor pom when there is one, with its handler opened. From File | New, or from an ACTION step
 * ("Create the implementation of …" → in a new worker service), where it serves that step.
 */
object NewWorker {

    private val LOG = com.intellij.openapi.diagnostic.Logger.getInstance(NewWorker::class.java)

    /** What the step it serves gives the handler: its input and output records, and what to say about them. */
    data class StepHandler(val describe: String, val fields: ActionImplementations.StepFields, val topic: String? = null)

    private val labels = mapOf("spring-boot" to "Spring Boot", "java" to "Java (no framework)", "micronaut" to "Micronaut", "quarkus" to "Quarkus")
    fun label(framework: String) = labels[framework] ?: framework

    /** The EventConductor version of a new worker: the bundled archetype's, or, from a snapshot build, the plugin's engine. */
    fun defaultEventConductorVersion(): String =
        WorkerArchetype.defaults()["eventconductorVersion"]?.takeIf { it.isNotBlank() && !it.endsWith("-SNAPSHOT") }
            ?: runCatching { ReleaseJar.defaultVersion }.getOrDefault("")

    /** The files to write: the archetype's, with the handler rewritten for [step] when the worker serves one. */
    fun files(options: WorkerArchetype.Options, step: StepHandler?): List<WorkerArchetype.File> {
        val files = WorkerArchetype.files(options)
        if (step == null) return files
        val packagePath = options.packageName.replace('.', '/')
        val handler = "src/main/java/$packagePath/${options.handler}.java"
        val exampleTest = "src/test/java/$packagePath/${options.handler}Test.java"   // greets "Ana": not this step's
        return files.filter { it.path != exampleTest }.map {
            if (it.path == handler) WorkerArchetype.File(it.path, stepHandlerSource(options, step)) else it
        }
    }

    /** A handler for the step, with the framework's bean annotation: what the archetype's example would be for it. */
    fun stepHandlerSource(o: WorkerArchetype.Options, step: StepHandler): String {
        val (import, annotation) = when (o.framework) {
            "spring-boot" -> "import org.springframework.stereotype.Component;\n" to "@Component\n"
            "micronaut" -> "import jakarta.inject.Singleton;\n" to "@Singleton\n"
            "quarkus" -> "import jakarta.enterprise.context.ApplicationScoped;\n" to "@ApplicationScoped\n"
            else -> "" to ""
        }
        fun record(name: String, fields: List<ActionImplementations.Field>) =
            "    public record $name(${fields.joinToString(", ") { "${it.type.java} ${it.name}" }}) {}"
        val inputNote = when (step.fields.inputFrom) {
            "mapping" -> "the step's input mapping"
            "definition" -> "the definition's variables: a guess, keep the ones this step needs"
            else -> "TODO: the variables this step needs"
        }
        val outputNote = if (step.fields.outputFrom == "mapping") "what the step's output mapping reads"
        else "TODO: the variables this step returns to the process"
        return """package ${o.packageName};

import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskHandler;
$import
/** Serves ${step.describe}. Registered for it in {@link Tasks}. */
${annotation}public class ${o.handler} implements TaskHandler<${o.handler}.In, ${o.handler}.Out> {

    /** What the step receives ($inputNote), bound from the process variables by name. */
${record("In", step.fields.input)}

    /** What the step returns to the process ($outputNote). */
${record("Out", step.fields.output)}

    @Override
    public Out handle(In in, TaskContext ctx) throws Exception {
        // TODO: the step's work. Throw a TaskFailure to fail it with a business code; any other exception is retried.
        throw new UnsupportedOperationException("TODO: implement step '${o.stepId}'");
    }
}
"""
    }

    /** Asks, writes and opens. Call on the EDT. */
    fun start(project: Project, parent: VirtualFile, initial: WorkerArchetype.Options, step: StepHandler? = null) {
        val dialog = NewWorkerDialog(project, parent, initial, step)
        if (!dialog.showAndGet()) return
        val options = dialog.options
        val files = try {
            files(options, step)
        } catch (e: Throwable) {
            // A LinkageError (a library clash in the IDE) is not an Exception: catch it too, and log the whole of it,
            // since the dialog only has room for the message.
            if (e is com.intellij.openapi.progress.ProcessCanceledException) throw e
            LOG.warn("Could not generate the worker ${options.artifactId}", e)
            Messages.showErrorDialog(project, "Could not generate the worker: ${e.message ?: e.javaClass.name}" +
                "\n\nThe details are in the IDE log (Help › Show Log).", "New EventConductor Worker")
            return
        }
        val written = write(project, parent, options.artifactId, files)
        addModuleToReactor(project, parent, options.artifactId)
        written.firstOrNull { it.name == "${options.handler}.java" }?.let { FileEditorManager.getInstance(project).openFile(it, true) }
        NotificationGroupManager.getInstance().getNotificationGroup("EventConductor").createNotification(
            "Worker ${options.artifactId} created (${label(options.framework)})",
            "It serves <b>${options.stepId}@${options.stepVersion}</b> on topic <b>${options.topic}</b>. Load it as a Maven project, " +
                "set <b>EVENTCONDUCTOR_URL</b> and <b>EVENTCONDUCTOR_WORKER_KEY</b> and run <b>Worker</b>; see its README." +
                (if (step != null && step.topic != options.topic) "<br>Give the step <b>topic: ${options.topic}</b>, so its tasks come to this worker." else ""),
            NotificationType.INFORMATION).notify(project)
    }

    /** Writes [files] under `parent/artifactId` in one undoable command. Call on the EDT. */
    fun write(project: Project, parent: VirtualFile, artifactId: String, files: List<WorkerArchetype.File>): List<VirtualFile> {
        val written = mutableListOf<VirtualFile>()
        WriteCommandAction.runWriteCommandAction(project, "New EventConductor Worker", null, Runnable {
            val root = parent.findChild(artifactId) ?: parent.createChildDirectory(this, artifactId)
            for (file in files) {
                val dir = VfsUtil.createDirectoryIfMissing(root, file.path.substringBeforeLast('/', ""))
                    ?: error("Cannot create ${file.path.substringBeforeLast('/')}")
                val name = file.path.substringAfterLast('/')
                val vf = dir.findChild(name) ?: dir.createChildData(this, name)
                VfsUtil.saveText(vf, file.content)
                written += vf
            }
        })
        return written
    }

    /** `<module>artifactId</module>` in the pom of [parent], when it is a reactor (has `<modules>`). */
    fun addModuleToReactor(project: Project, parent: VirtualFile, artifactId: String) {
        val pom = parent.findChild("pom.xml") ?: return
        val updated = withModule(VfsUtil.loadText(pom), artifactId) ?: return
        WriteCommandAction.runWriteCommandAction(project, "New EventConductor Worker", null, Runnable { VfsUtil.saveText(pom, updated) })
    }

    /** The pom with the module added; null when it is not a reactor or already lists it. */
    fun withModule(pom: String, module: String): String? {
        if (!pom.contains("</modules>") || pom.contains("<module>$module</module>")) return null
        val indent = Regex("""\n([ \t]*)<module>""").find(pom)?.groupValues?.get(1) ?: "    "
        return pom.replaceFirst(Regex("""\n([ \t]*)</modules>"""), "\n$indent<module>$module</module>\n$1</modules>")
    }
}

class NewWorkerDialog(
    project: Project,
    private val parent: VirtualFile,
    initial: WorkerArchetype.Options,
    private val step: NewWorker.StepHandler?,
) : DialogWrapper(project) {

    private val artifactField = JBTextField(initial.artifactId, 30)
    private val groupField = JBTextField(initial.groupId, 30)
    private val packageField = JBTextField(initial.packageName, 30)
    private val frameworkBox = ComboBox(WorkerArchetype.FRAMEWORKS.toTypedArray()).apply {
        selectedItem = initial.framework
        setRenderer { _, value, _, _, _ -> JBLabel(NewWorker.label(value ?: "")) }
    }
    private val topicField = JBTextField(initial.topic, 30)
    private val versionField = JBTextField(NewWorker.defaultEventConductorVersion(), 30)
    private val stepId = initial.stepId
    private val stepVersion = initial.stepVersion
    private val handler = initial.handler

    val options: WorkerArchetype.Options
        get() = WorkerArchetype.Options(groupField.text.trim(), artifactField.text.trim(), packageName = packageField.text.trim(),
            framework = frameworkBox.selectedItem as String, topic = topicField.text.trim(), stepId = stepId,
            stepVersion = stepVersion, handler = handler, eventconductorVersion = eventConductorVersion)

    /** The EventConductor version for worker-remote, as typed. */
    private val eventConductorVersion: String get() = versionField.text.trim()

    init {
        title = if (step == null) "New EventConductor Worker" else "A New Worker for '$stepId'"
        init()
    }

    private fun comment(text: String) = JBLabel("<html>$text</html>").apply {
        componentStyle = UIUtil.ComponentStyle.SMALL
        foreground = UIUtil.getContextHelpForeground()
    }

    override fun createCenterPanel(): JComponent = FormBuilder.createFormBuilder()
        .addComponent(comment("A service of its own that asks the engine for the tasks of its topic over HTTP (worker-remote) " +
            "and runs them: no engine, no broker. In ${parent.name}/&lt;artifact id&gt;."))
        .addVerticalGap(6)
        .addLabeledComponent("Artifact id:", artifactField)
        .addLabeledComponent("Group id:", groupField)
        .addLabeledComponent("Package:", packageField)
        .addLabeledComponent("Framework:", frameworkBox)
        .addLabeledComponent("Topic:", topicField)
        .addComponent(comment(if (step == null) "The topic: of the ACTION steps it serves; they must match." else
            "The step's topic: the worker asks for it, and serves '$stepId'@$stepVersion with $handler."))
        .addLabeledComponent("EventConductor version:", versionField)
        .addComponent(comment("worker-remote's. Plain Java, Micronaut and Quarkus need the version with RemoteWorkers."))
        .panel

    override fun getPreferredFocusedComponent(): JComponent = artifactField

    override fun doValidate(): ValidationInfo? {
        val o = options
        return when {
            !WorkerArchetype.isArtifactId(o.artifactId) -> ValidationInfo("Lowercase letters, digits, '.', '-' and '_'", artifactField)
            parent.findChild(o.artifactId)?.children?.isNotEmpty() == true -> ValidationInfo("${parent.name}/${o.artifactId} already exists", artifactField)
            !WorkerArchetype.isGroupId(o.groupId) -> ValidationInfo("Not a group id", groupField)
            !ActionImplementations.isJavaPackage(o.packageName) || o.packageName.isEmpty() -> ValidationInfo("Not a Java package name", packageField)
            !WorkerArchetype.isTopic(o.topic) -> ValidationInfo("Not a topic name", topicField)
            !Regex("^\\d+\\.\\d+\\.\\d+(-[A-Za-z0-9.]+)?$").matches(eventConductorVersion) -> ValidationInfo("A version, like 2.51.0", versionField)
            else -> null
        }
    }
}

/** File | New | EventConductor Worker, and the project view's New menu. */
class NewWorkerAction : AnAction() {

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    override fun actionPerformed(event: AnActionEvent) {
        val project = event.project ?: return
        val selected = event.getData(CommonDataKeys.VIRTUAL_FILE)
        val parent = (if (selected?.isDirectory == true) selected else selected?.parent) ?: project.guessProjectDir() ?: return
        NewWorker.start(project, parent, WorkerArchetype.Options(
            groupId = "com.example", artifactId = "my-worker", packageName = "com.example.worker", topic = "my-worker"))
    }

    override fun update(event: AnActionEvent) {
        event.presentation.isEnabledAndVisible = event.project != null
    }
}
