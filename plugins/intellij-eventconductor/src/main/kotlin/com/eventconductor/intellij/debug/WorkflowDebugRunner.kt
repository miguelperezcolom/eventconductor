package com.eventconductor.intellij.debug

import com.eventconductor.intellij.WorkflowRunConfiguration
import com.eventconductor.intellij.WorkflowRunState
import com.intellij.execution.configurations.RunProfile
import com.intellij.execution.configurations.RunProfileState
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.runners.ExecutionEnvironment
import com.intellij.execution.runners.GenericProgramRunner
import com.intellij.execution.ui.RunContentDescriptor
import com.intellij.xdebugger.XDebugProcess
import com.intellij.xdebugger.XDebugProcessStarter
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import java.util.concurrent.CompletableFuture

/**
 * Debug for an "EventConductor Workflow" configuration: starts the runner with `--debug 0` in the Debug tool window
 * (its console still takes the USER_TASK answers), reads the port it prints, and attaches [WorkflowDebugProcess].
 */
class WorkflowDebugRunner : GenericProgramRunner<com.intellij.execution.configurations.RunnerSettings>() {
    override fun getRunnerId(): String = "EventConductorWorkflowDebugRunner"

    override fun canRun(executorId: String, profile: RunProfile): Boolean =
        executorId == DefaultDebugExecutor.EXECUTOR_ID && profile is WorkflowRunConfiguration

    override fun doExecute(state: RunProfileState, environment: ExecutionEnvironment): RunContentDescriptor? {
        val configuration = environment.runProfile as WorkflowRunConfiguration
        check(state is WorkflowRunState && state.debug) { "Not a debug run of a workflow." }
        val result = state.execute(environment.executor, this) ?: return null
        val port = CompletableFuture<Int>()
        result.processHandler.addProcessListener(DebugPortWatcher(port))
        val session = XDebuggerManager.getInstance(environment.project).startSession(environment, object : XDebugProcessStarter() {
            override fun start(session: XDebugSession): XDebugProcess =
                WorkflowDebugProcess(session, result, port, configuration.file.orEmpty())
        })
        return session.runContentDescriptor
    }
}
