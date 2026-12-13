package com.eventconductor.intellij.debug

import com.eventconductor.intellij.LocalRunner
import com.eventconductor.intellij.WorkflowRunConfiguration
import com.eventconductor.intellij.WorkflowRuns
import com.intellij.execution.RunManager
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.process.ProcessAdapter
import com.intellij.execution.process.ProcessEvent
import com.intellij.execution.process.ProcessOutputTypes
import com.intellij.execution.runners.ExecutionEnvironmentBuilder
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.xdebugger.XDebugSession
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XBreakpointType
import com.intellij.xdebugger.evaluation.XDebuggerEvaluator
import com.intellij.xdebugger.frame.XValue
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * The IDE side end to end: Debug on an "EventConductor Workflow" configuration with a line breakpoint, against the
 * real runner jar — the session suspends on the step's line, Evaluate answers, Resume runs on, the USER_TASK is
 * answered in the console (stdin) and the run exits 0. Skipped when the runner jar is not built.
 */
class RealRunnerXDebuggerTest : BasePlatformTestCase() {

    private val repo: Path = Paths.get(System.getProperty("user.dir")).resolve("../..").normalize()
    private val jar: Path? = (System.getenv("EC_RUNNER_JAR")?.let { Paths.get(it) }
        ?: repo.resolve("modules/workflow-runner/target/workflow-runner-1.0-SNAPSHOT-exec.jar")).takeIf { Files.isRegularFile(it) }

    override fun tearDown() {
        try { LocalRunner.settings.jarOverride = null } finally { super.tearDown() }
    }

    private fun waitFor(what: String, seconds: Long = 60, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + seconds * 1000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out waiting for $what")
            PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
            Thread.sleep(50)
        }
    }

    fun testDebugAWorkflowInTheIde() {
        val runner = jar ?: return println("RealRunnerXDebuggerTest skipped: no runner jar (build modules/workflow-runner)")
        LocalRunner.settings.jarOverride = runner.toString()
        val dir = Files.createTempDirectory("ec-debug")
        val definition = Files.copy(repo.resolve("modules/workflow-runner/src/test/resources/runs/approval.ec.yaml"), dir.resolve("approval.ec.yaml"))
        val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(definition)!!

        val type = XBreakpointType.EXTENSION_POINT_NAME.findExtension(WorkflowLineBreakpointType::class.java)!!
        val breakpoint = WriteAction.computeAndWait<Any, Throwable> {
            XDebuggerManager.getInstance(project).breakpointManager.addLineBreakpoint(type, file.url, 5, WorkflowBreakpointProperties())
        }
        try {
            val settings = RunManager.getInstance(project).createConfiguration("approval", WorkflowRuns.type().factory)
            (settings.configuration as WorkflowRunConfiguration).apply { this.file = definition.toString(); timeout = "PT2M" }
            val environment = ExecutionEnvironmentBuilder.create(DefaultDebugExecutor.getDebugExecutorInstance(), settings)
                .runner(WorkflowDebugRunner()).build()
            val output = StringBuffer()
            val exit = CompletableFuture<Int>()
            var session: XDebugSession? = null
            var content: com.intellij.execution.ui.RunContentDescriptor? = null
            environment.setCallback { descriptor ->
                content = descriptor
                descriptor.processHandler!!.addProcessListener(object : ProcessAdapter() {
                    override fun onTextAvailable(event: ProcessEvent, outputType: Key<*>) { output.append(event.text) }
                    override fun processTerminated(event: ProcessEvent) { exit.complete(event.exitCode) }
                })
                session = XDebuggerManager.getInstance(project).debugSessions.single()
            }
            environment.runner.execute(environment)
            waitFor("the session") { session != null }
            waitFor("the breakpoint (output so far:\n$output)") { session!!.isSuspended && session!!.currentPosition != null }

            assertEquals(file, session!!.currentPosition!!.file)
            assertEquals("the line of 'approve's id", 4, session!!.currentPosition!!.line)
            val evaluated = CompletableFuture<String>()
            session!!.currentStackFrame!!.evaluator!!.evaluate("1 + 2", object : XDebuggerEvaluator.XEvaluationCallback {
                override fun evaluated(result: XValue) { evaluated.complete((result as com.intellij.xdebugger.frame.XNamedValue).name) }
                override fun errorOccurred(errorMessage: String) { evaluated.completeExceptionally(AssertionError(errorMessage)) }
            }, null)
            waitFor("evaluate") { evaluated.isDone }
            evaluated.get()

            session!!.resume()
            waitFor("the USER_TASK prompt (output so far:\n$output)") { output.contains("is waiting for a person") }
            session!!.debugProcess.processHandler.processInput!!.apply { write("approved=false\n".toByteArray()); flush() }
            waitFor("the exit (output so far:\n$output)") { exit.isDone }
            assertEquals(output.toString(), 0, exit.get(1, TimeUnit.SECONDS))
            assertTrue(output.toString(), output.contains("Exit code 0: the process completed."))
            waitFor("the session to end") { session!!.isStopped }
            content?.let { com.intellij.openapi.util.Disposer.dispose(it) }
        } finally {
            WriteAction.runAndWait<Throwable> { XDebuggerManager.getInstance(project).breakpointManager.removeBreakpoint(breakpoint as com.intellij.xdebugger.breakpoints.XBreakpoint<*>) }
            dir.toFile().deleteRecursively()
        }
    }
}
