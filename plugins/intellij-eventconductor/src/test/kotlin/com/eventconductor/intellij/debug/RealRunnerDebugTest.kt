package com.eventconductor.intellij.debug

import com.eventconductor.intellij.LocalEngineJar
import com.eventconductor.intellij.LocalRunner
import com.fasterxml.jackson.databind.JsonNode
import junit.framework.TestCase
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * End to end against the real runner: the command line [LocalRunner] builds with `--debug 0`, the port line, and the
 * DAP session the debugger drives (breakpoint → frames → variables → setVariable → evaluate → continue → the console
 * answer on stdin → exit code). Runs when the runner jar is built
 * (`mvn install -pl modules/workflow-test,modules/workflow-runner -am` in the repository root); skipped otherwise.
 */
class RealRunnerDebugTest : TestCase() {

    private val repo: Path = Paths.get(System.getProperty("user.dir")).resolve("../..").normalize()
    private val jar: Path? = (System.getenv("EC_RUNNER_JAR")?.let { Paths.get(it) }
        ?: repo.resolve("modules/workflow-runner/target/workflow-runner-1.0-SNAPSHOT-exec.jar")).takeIf { Files.isRegularFile(it) }

    fun testDebugARunLikeTheIdeDoes() {
        val runner = jar ?: return println("RealRunnerDebugTest skipped: no runner jar (build modules/workflow-runner)")
        val definition = repo.resolve("modules/workflow-runner/src/test/resources/runs/approval.ec.yaml").toString()
        val command = LocalRunner.command(LocalEngineJar.javaOfThisIde(), runner,
            LocalRunner.Options(file = definition, config = repo.resolve("no-such.properties").toString(), timeout = "PT2M", debugPort = 0))
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        try {
            val output = StringBuffer()
            val port = CompletableFuture<Int>()
            Thread {
                BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).forEachLine { line ->
                    output.append(line).append('\n')
                    LocalRunner.debugPort(line)?.let { port.complete(it) }
                }
            }.apply { isDaemon = true }.start()
            val socket = Socket(InetAddress.getLoopbackAddress(), port.get(60, TimeUnit.SECONDS))
            val events = LinkedBlockingQueue<Pair<String, JsonNode>>()
            val dap = DapClient(socket.getInputStream(), socket.getOutputStream(), { e, b -> events.add(e to b) }).start()
            fun await(name: String): JsonNode {
                while (true) {
                    val (event, body) = events.poll(60, TimeUnit.SECONDS) ?: throw AssertionError("no '$name' event; output:\n$output")
                    if (event == name) return body
                }
            }
            fun req(command: String, args: JsonNode? = null) = dap.request(command, args).get(30, TimeUnit.SECONDS)

            assertTrue(req("initialize", DapRequests.initialize()).path("supportsSetVariable").asBoolean())
            dap.request("launch", DapClient.MAPPER.createObjectNode())
            await("initialized")
            // 0-based line 5 = the 6th line, inside 'approve' (whose id is on line 5); line 1 is the name: in no step.
            val verified = DapRequests.verified(req("setBreakpoints", DapRequests.setBreakpoints(definition,
                listOf(DapRequests.LineBreakpoint(5), DapRequests.LineBreakpoint(1)))))
            assertEquals(DapRequests.Verified(true, 5, null), verified[0].copy(message = null))
            assertFalse(verified[1].verified)
            req("setExceptionBreakpoints", DapRequests.setExceptionBreakpoints(false))
            req("configurationDone")

            val stopped = await("stopped")
            val thread = stopped.path("threadId").asInt()
            assertTrue(req("threads").path("threads")[0].path("name").asText().startsWith("approval ("))
            val frames = req("stackTrace", DapRequests.stackTrace(thread)).path("stackFrames")
            assertEquals("'Approve the request' (USER_TASK)", frames[0].path("name").asText())
            assertEquals(definition, frames[0].path("source").path("path").asText())
            assertEquals(5, frames[0].path("line").asInt())
            val scopes = req("scopes", DapRequests.scopes(frames[0].path("id").asInt())).path("scopes")
            val variables = scopes.first { it.path("name").asText() == "Variables" }.path("variablesReference").asInt()
            req("setVariable", DapRequests.setVariable(variables, "guest", """{"name": "Ann"}"""))
            val evaluated = req("evaluate", DapRequests.evaluate("guest.name", frames[0].path("id").asInt(), "watch"))
            assertEquals("Ann", evaluated.path("result").asText())

            req("continue", DapRequests.thread(thread))
            // The USER_TASK's answer typed in the console, as in the IDE's Debug console.
            val deadline = System.currentTimeMillis() + 60_000
            while (!output.contains("is waiting for a person") && System.currentTimeMillis() < deadline) Thread.sleep(100)
            process.outputStream.write("approved=false\n".toByteArray()); process.outputStream.flush()
            assertEquals(0, await("exited").path("exitCode").asInt())
            assertTrue(process.waitFor(30, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue())
            dap.close()
        } finally {
            process.destroyForcibly()
        }
    }
}
