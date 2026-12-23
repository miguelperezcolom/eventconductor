package com.eventconductor.intellij

import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.RunnerAndConfigurationSettings
import com.intellij.execution.actions.ConfigurationContext
import com.intellij.execution.actions.LazyRunConfigurationProducer
import com.intellij.execution.configurations.ConfigurationFactory
import com.intellij.execution.configurations.ConfigurationTypeUtil
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.execution.lineMarker.ExecutorAction
import com.intellij.execution.lineMarker.RunLineMarkerContributor
import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Ref
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiComment
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiWhiteSpace
import com.intellij.psi.util.PsiTreeUtil

internal object WorkflowRuns {
    fun type(): WorkflowConfigurationType = ConfigurationTypeUtil.findConfigurationType(WorkflowConfigurationType::class.java)

    /** `booking.ec.yaml` → `booking`. */
    fun name(file: VirtualFile): String = name(file.name)

    fun name(name: String): String {
        val suffix = EcFiles.WORKFLOW_SUFFIXES.filter { name.lowercase().endsWith(it) }.maxByOrNull { it.length }
        return suffix?.let { name.dropLast(it.length) }?.ifEmpty { null } ?: name
    }

    fun setUp(configuration: WorkflowRunConfiguration, file: VirtualFile) {
        configuration.file = file.path
        configuration.name = name(file)
    }

    /** A saved configuration for [file] if there is one (the first), else a new temporary one, selected. */
    fun settingsFor(project: Project, file: VirtualFile): RunnerAndConfigurationSettings {
        val manager = RunManager.getInstance(project)
        manager.getConfigurationSettingsList(type()).firstOrNull { (it.configuration as? WorkflowRunConfiguration)?.file == file.path }
            ?.let { manager.selectedConfiguration = it; return it }
        val settings = manager.createConfiguration(name(file), type().factory)
        setUp(settings.configuration as WorkflowRunConfiguration, file)
        manager.setTemporaryConfiguration(settings)
        manager.selectedConfiguration = settings
        return settings
    }

    private val starts = LaunchGuard()

    /**
     * Runs or debugs [file] as a local process. Call on the EDT. A second start of the same definition while one is
     * starting is dropped (see [LaunchGuard]).
     */
    fun launch(project: Project, file: VirtualFile, debug: Boolean) {
        if (!starts.shouldStart(file.path)) return
        val executor = if (debug) DefaultDebugExecutor.getDebugExecutorInstance() else DefaultRunExecutor.getRunExecutorInstance()
        ProgramRunnerUtil.executeConfiguration(settingsFor(project, file), executor)
    }
}

/** Right-click an `*.ec.yaml` (project view or editor): Run / Debug '<name>'. */
class WorkflowRunConfigurationProducer : LazyRunConfigurationProducer<WorkflowRunConfiguration>() {
    override fun getConfigurationFactory(): ConfigurationFactory = WorkflowRuns.type().factory

    private fun workflowFile(context: ConfigurationContext): VirtualFile? =
        (context.location?.virtualFile ?: context.psiLocation?.containingFile?.virtualFile)?.takeIf { !it.isDirectory && EcFiles.isWorkflow(it) }

    override fun setupConfigurationFromContext(configuration: WorkflowRunConfiguration, context: ConfigurationContext,
                                               sourceElement: Ref<PsiElement>): Boolean {
        val file = workflowFile(context) ?: return false
        WorkflowRuns.setUp(configuration, file)
        return true
    }

    override fun isConfigurationFromContext(configuration: WorkflowRunConfiguration, context: ConfigurationContext): Boolean =
        workflowFile(context)?.path?.let { it == configuration.file } ?: false
}

/**
 * ▶ in the gutter of a workflow definition's first line (its first token that is not a comment): Run / Debug, through
 * [WorkflowRunConfigurationProducer]. Looking back only to the previous token keeps it linear in the file.
 */
class WorkflowRunLineMarkerContributor : RunLineMarkerContributor() {
    override fun getInfo(element: PsiElement): Info? {
        if (element.firstChild != null || blank(element)) return null
        val file = element.containingFile?.virtualFile ?: return null
        if (!EcFiles.isWorkflow(file)) return null
        var previous = PsiTreeUtil.prevLeaf(element)
        while (previous != null) {
            if (!blank(previous)) return null
            previous = PsiTreeUtil.prevLeaf(previous)
        }
        return Info(AllIcons.RunConfigurations.TestState.Run, ExecutorAction.getActions(0)) { "Run or debug this workflow locally" }
    }

    /** Whitespace, comments and YAML's end-of-line / indent tokens (which are not PsiWhiteSpace). */
    private fun blank(leaf: PsiElement) = leaf is PsiWhiteSpace || leaf is PsiComment || leaf.text.isBlank()
}

/**
 * Drops a second start of the same definition within [windowMillis] of the first, the time a run takes to get going
 * (save, resolve the runner jar, start the JVM). Once, in the IDE e2e harness, one click on the graph's Run locally
 * started three runs of the same file in the same second; it was not reproduced again, so this guards the launch
 * whatever sent the duplicates (a repeated page event, the gutter and the graph at once, a double click).
 */
internal class LaunchGuard(private val windowMillis: Long = 3_000, private val clock: () -> Long = System::currentTimeMillis) {
    private val lastStart = HashMap<String, Long>()

    @Synchronized
    fun shouldStart(key: String): Boolean {
        val now = clock()
        val last = lastStart[key]
        if (last != null && now - last < windowMillis) return false
        lastStart[key] = now
        return true
    }
}
