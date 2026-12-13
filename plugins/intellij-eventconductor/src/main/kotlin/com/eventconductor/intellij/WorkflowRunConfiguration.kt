package com.eventconductor.intellij

import com.intellij.execution.ExecutionException
import com.intellij.execution.Executor
import com.intellij.execution.configurations.CommandLineState
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeBase
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.configurations.RunConfiguration
import com.intellij.execution.configurations.RunConfigurationBase
import com.intellij.execution.configurations.RunConfigurationOptions
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.configurations.RuntimeConfigurationError
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.process.KillableColoredProcessHandler
import com.intellij.execution.process.ProcessAdapter
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessHandler
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.process.ProcessTerminatedListener
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.BaseState
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.options.SettingsEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.RawCommandLineEditor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths
import javax.swing.JComponent

/** "EventConductor Workflow": run one definition in a process of its own with the local runner, like a main. */
class WorkflowConfigurationType : ConfigurationTypeBase(
    ID, "EventConductor Workflow",
    "Run one EventConductor workflow definition in a process of its own (the local runner) and exit when it ends",
    AllIcons.RunConfigurations.Application,
) {
    init { addFactory(WorkflowConfigurationFactory(this)) }

    val factory: ConfigurationFactory get() = configurationFactories.single()

    companion object {
        const val ID = "EventConductorWorkflow"
    }
}

class WorkflowConfigurationFactory(type: WorkflowConfigurationType) : ConfigurationFactory(type) {
    override fun getId(): String = WorkflowConfigurationType.ID
    override fun createTemplateConfiguration(project: Project): RunConfiguration =
        WorkflowRunConfiguration(project, this, "EventConductor Workflow")
    override fun getOptionsClass(): Class<out BaseState> = WorkflowRunOptions::class.java
}

/** What is saved (in the workspace or `.run/`); paths under the project are stored with `$PROJECT_DIR$`. */
class WorkflowRunOptions : RunConfigurationOptions() {
    var file by string()
    var variables by string()
    var variablesFile by string()
    var scenario by string()
    var offline by property(false)
    var timeout by string()
    var programArgs by string()
    var vmOptions by string()
    /** Null: the project's eventconductor-dev.properties. Empty: none. */
    var config by string()
}

class WorkflowRunConfiguration(project: Project, factory: ConfigurationFactory, name: String) :
    RunConfigurationBase<WorkflowRunOptions>(project, factory, name) {

    public override fun getOptions(): WorkflowRunOptions = super.getOptions() as WorkflowRunOptions

    var file: String? get() = options.file; set(value) { options.file = value }
    var variables: String? get() = options.variables; set(value) { options.variables = value }
    var variablesFile: String? get() = options.variablesFile; set(value) { options.variablesFile = value }
    var scenario: String? get() = options.scenario; set(value) { options.scenario = value }
    var offline: Boolean get() = options.offline; set(value) { options.offline = value }
    var timeout: String? get() = options.timeout; set(value) { options.timeout = value }
    var programArgs: String? get() = options.programArgs; set(value) { options.programArgs = value }
    var vmOptions: String? get() = options.vmOptions; set(value) { options.vmOptions = value }
    var config: String? get() = options.config; set(value) { options.config = value }

    /** The `--config` file: the one set, or the project's eventconductor-dev.properties. */
    fun effectiveConfig(): String? = config ?: LocalRunner.defaultConfig(project)

    internal fun runnerOptions(debugPort: Int?) = LocalRunner.Options(
        file = file.orEmpty(), variables = variables, variablesFile = variablesFile, scenario = scenario, offline = offline,
        timeout = timeout, programArgs = programArgs, vmOptions = vmOptions, config = effectiveConfig(), debugPort = debugPort)

    override fun checkConfiguration() {
        val path = file?.trim().orEmpty()
        if (path.isEmpty()) throw RuntimeConfigurationError("Choose the workflow definition to run.")
        if (!Files.isRegularFile(Paths.get(path))) throw RuntimeConfigurationError("The definition file does not exist: $path")
        variablesFile?.trim()?.takeIf { it.isNotEmpty() }?.let {
            if (!Files.isRegularFile(Paths.get(it))) throw RuntimeConfigurationError("The variables file does not exist: $it")
        }
    }

    override fun getConfigurationEditor(): SettingsEditor<out RunConfiguration> = WorkflowSettingsEditor(project)

    override fun getState(executor: Executor, environment: ExecutionEnvironment): RunProfileState =
        WorkflowRunState(environment, this, executor.id == DefaultDebugExecutor.EXECUTOR_ID)
}

/**
 * The runner as a plain process in the Run (or Debug) tool window: the console takes the answers to USER_TASKs on
 * stdin, ■ stops it, and the exit code is shown with what it means.
 */
class WorkflowRunState(environment: ExecutionEnvironment, private val configuration: WorkflowRunConfiguration,
                       val debug: Boolean) : CommandLineState(environment) {

    override fun startProcess(): ProcessHandler {
        val project = configuration.project
        // The runner reads the definition from disk: what is in the editor is what runs.
        if (ApplicationManager.getApplication().isDispatchThread) FileDocumentManager.getInstance().saveAllDocuments()
        val jar = try {
            LocalRunner.settings.resolve(LocalRunner.JAR, ReleaseJar.cacheRoot("runners"), project)
        } catch (e: IOException) {
            throw ExecutionException(e.message ?: "The local runner could not be downloaded.", e)
        }
        val command = LocalRunner.command(LocalRunner.java(project), jar, configuration.runnerOptions(if (debug) 0 else null))
        val line = GeneralCommandLine(command)
            .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
            .withCharset(Charsets.UTF_8)
        // The project root (relative paths in the options are read from there), else the definition's folder.
        (listOfNotNull(project.basePath, configuration.file?.let { Paths.get(it).parent?.toString() })
            .firstOrNull { Files.isDirectory(Paths.get(it)) })?.let { line.withWorkDirectory(it) }
        val handler = KillableColoredProcessHandler(line)
        // The runner's stop on SIGINT is a clean cancel (exit 130), so ■ asks politely before killing.
        handler.setShouldKillProcessSoftly(true)
        ProcessTerminatedListener.attach(handler)
        handler.addProcessListener(object : ProcessAdapter() {
            override fun processTerminated(event: ProcessEvent) {
                LocalRunner.exitMeaning(event.exitCode)?.let {
                    handler.notifyTextAvailable("Exit code ${event.exitCode}: $it.\n", ProcessOutputTypes.SYSTEM)
                }
            }
        })
        return handler
    }
}

/** The run configuration's form. */
class WorkflowSettingsEditor(private val project: Project) : SettingsEditor<WorkflowRunConfiguration>() {
    private val file = TextFieldWithBrowseButton().apply {
        @Suppress("DEPRECATION")
        addBrowseFolderListener("Workflow Definition", null, project, FileChooserDescriptorFactory.createSingleFileDescriptor())
    }
    private val variables = JBTextArea(4, 40)
    private val variablesFile = TextFieldWithBrowseButton().apply {
        @Suppress("DEPRECATION")
        addBrowseFolderListener("Start Variables File", null, project, FileChooserDescriptorFactory.createSingleFileDescriptor())
    }
    private val scenario = JBTextField().apply { emptyText.text = "src/test/scenarios/booking.yaml#approved" }
    private val offline = JBCheckBox("Offline: HTTP_CALL / LLM_CALL / AGENT fail unless a scenario stubs them")
    private val timeout = JBTextField().apply { emptyText.text = "ISO-8601, e.g. PT2M (empty: no limit)" }
    private val programArgs = RawCommandLineEditor()
    private val vmOptions = RawCommandLineEditor()
    private val config = TextFieldWithBrowseButton().apply {
        @Suppress("DEPRECATION")
        addBrowseFolderListener("Configuration File", null, project, FileChooserDescriptorFactory.createSingleFileDescriptor())
    }

    override fun resetEditorFrom(s: WorkflowRunConfiguration) {
        file.text = s.file.orEmpty()
        variables.text = s.variables.orEmpty()
        variablesFile.text = s.variablesFile.orEmpty()
        scenario.text = s.scenario.orEmpty()
        offline.isSelected = s.offline
        timeout.text = s.timeout.orEmpty()
        programArgs.text = s.programArgs.orEmpty()
        vmOptions.text = s.vmOptions.orEmpty()
        config.text = s.effectiveConfig().orEmpty()
    }

    override fun applyEditorTo(s: WorkflowRunConfiguration) {
        s.file = file.text.trim().ifEmpty { null }
        s.variables = variables.text.trim().ifEmpty { null }
        s.variablesFile = variablesFile.text.trim().ifEmpty { null }
        s.scenario = scenario.text.trim().ifEmpty { null }
        s.offline = offline.isSelected
        s.timeout = timeout.text.trim().ifEmpty { null }
        s.programArgs = programArgs.text.trim().ifEmpty { null }
        s.vmOptions = vmOptions.text.trim().ifEmpty { null }
        val chosen = config.text.trim()
        s.config = if (chosen == LocalRunner.defaultConfig(project)) null else chosen
    }

    override fun createEditor(): JComponent = FormBuilder.createFormBuilder()
        .addLabeledComponent("Definition file:", file)
        .addLabeledComponent("Start variables (JSON):", JBScrollPane(variables))
        .addLabeledComponent("Or variables file:", variablesFile)
        .addLabeledComponent("Scenario (file#name):", scenario)
        .addComponent(offline)
        .addLabeledComponent("Timeout:", timeout)
        .addLabeledComponent("Config file (--config):", config)
        .addTooltip("Spring properties for the run, e.g. workflow.http.connections.*; a missing file is skipped.")
        .addLabeledComponent("Runner arguments:", programArgs)
        .addTooltip("More runner options, e.g. --verbose --save-scenario src/test/scenarios/run.yaml --set key=value")
        .addLabeledComponent("VM options:", vmOptions)
        .addComponentFillVertically(javax.swing.JPanel(), 0)
        .panel
}
