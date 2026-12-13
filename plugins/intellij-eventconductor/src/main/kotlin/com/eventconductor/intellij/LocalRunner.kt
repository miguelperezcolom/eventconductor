package com.eventconductor.intellij

import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.project.Project
import com.intellij.openapi.projectRoots.Sdk
import com.intellij.openapi.roots.ProjectRootManager
import com.intellij.util.execution.ParametersListUtil
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * The local runner: `eventconductor-runner-<version>.jar` (modules/workflow-runner), which runs one workflow definition
 * in a JVM of its own and exits — the plugin's "Run / Debug a workflow like a main". Resolved like the local engine
 * ([ReleaseJar]); the command line is built here, pure, so it is tested without an IDE.
 */
internal object LocalRunner {
    val JAR = ReleaseJar("eventconductor-runner", "local runner", "EventConductor: Configure Local Runner")
    val settings = ReleaseJarSettings("eventconductor.localRunner") { ReleaseJar.defaultRunnerVersion }

    /** The runner's exit codes (RunOptions.USAGE), as the console explains them after the process ends. */
    fun exitMeaning(code: Int): String? = when (code) {
        0 -> "the process completed"
        1 -> "the process ended otherwise (error, compensated, cancelled) or a scenario expectation failed"
        2 -> "bad arguments, or a definition that does not import"
        3 -> "the process waits for input the run cannot give (--no-input, the input ended, or an outside event)"
        4 -> "the run timed out"
        130 -> "aborted"
        else -> null
    }

    /** The line the runner prints first with `--debug`, and the port in it. */
    private val LISTENING = Regex("EventConductor debugger listening on 127\\.0\\.0\\.1:(\\d{1,5})")
    fun debugPort(line: String): Int? = LISTENING.find(line)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..65535 }

    /**
     * What one run is asked to do — the run configuration's fields, already as text.
     *
     * @param variables     start variables as JSON text; wins over [variablesFile] when both are set
     * @param scenario      `file[#name]`
     * @param timeout       ISO-8601, e.g. PT2M
     * @param programArgs   more runner options, shell-quoted
     * @param vmOptions     JVM options, shell-quoted
     * @param config        the Spring properties file passed as `--config` (the runner skips a missing one)
     * @param debugPort     `--debug <port>` when debugging (0: the runner picks one)
     */
    data class Options(
        val file: String,
        val variables: String? = null,
        val variablesFile: String? = null,
        val scenario: String? = null,
        val offline: Boolean = false,
        val timeout: String? = null,
        val programArgs: String? = null,
        val vmOptions: String? = null,
        val config: String? = null,
        val debugPort: Int? = null,
    )

    fun command(java: Path, jar: Path, options: Options): List<String> {
        require(options.file.isNotBlank()) { "Choose the workflow definition to run." }
        options.debugPort?.let { require(it in 0..65535) { "Invalid debug port $it." } }
        return buildList {
            add(java.toString())
            add("-XX:TieredStopAtLevel=1") // starts faster; one run does not need peak throughput
            addAll(parse(options.vmOptions))
            add("-jar"); add(jar.toString())
            add(options.file)
            val variables = options.variables?.trim()?.takeIf { it.isNotEmpty() }
            val variablesFile = options.variablesFile?.trim()?.takeIf { it.isNotEmpty() }
            if (variables != null) { add("--variables"); add(variables) }
            else if (variablesFile != null) { add("--variables-file"); add(variablesFile) }
            options.scenario?.trim()?.takeIf { it.isNotEmpty() }?.let { add("--scenario"); add(it) }
            if (options.offline) add("--offline")
            options.timeout?.trim()?.takeIf { it.isNotEmpty() }?.let { add("--timeout"); add(it) }
            options.config?.trim()?.takeIf { it.isNotEmpty() }?.let { add("--config"); add(it) }
            addAll(parse(options.programArgs))
            options.debugPort?.let { add("--debug"); add(it.toString()) }
        }
    }

    private fun parse(text: String?): List<String> =
        text?.takeIf { it.isNotBlank() }?.let { ParametersListUtil.parse(it) } ?: emptyList()

    /** The project's `eventconductor-dev.properties`, the run configuration's default `--config`. */
    fun defaultConfig(project: Project): String? = project.basePath?.let { Paths.get(it).resolve(LocalEngineJar.PROJECT_PROPERTIES).toString() }

    /**
     * The `java` to run with: the project SDK's when it is a Java SDK, else the IDE's own runtime. Checked by the SDK
     * type's name, so the plugin does not need the Java plugin (it also runs in IDEs without it).
     */
    fun java(project: Project): Path {
        val sdk: Sdk? = ProjectRootManager.getInstance(project).projectSdk
        val home = sdk?.takeIf { it.sdkType.name == "JavaSDK" }?.homePath
        if (home != null) {
            val exe = Paths.get(home, "bin", if (isWindows()) "java.exe" else "java")
            if (Files.isRegularFile(exe)) return exe
        }
        return LocalEngineJar.javaOfThisIde()
    }

    private fun isWindows() = System.getProperty("os.name").lowercase().startsWith("windows")
}

/** The runner version to download, or a jar of your own (a runner built from source, or a release before it shipped). */
class ConfigureLocalRunnerAction : AnAction() {
    override fun actionPerformed(e: AnActionEvent) {
        LocalRunner.settings.configure(e.project, LocalRunner.JAR, "Local Runner",
            "\n\nBuild one from the EventConductor repository with: mvn install -pl modules/workflow-runner -am " +
                "(modules/workflow-runner/target/workflow-runner-<version>-exec.jar).")
    }
}
