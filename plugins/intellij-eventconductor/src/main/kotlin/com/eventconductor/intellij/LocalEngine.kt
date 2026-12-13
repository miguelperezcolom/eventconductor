package com.eventconductor.intellij

import com.intellij.execution.RunContentExecutor
import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.OSProcessHandler
import com.intellij.execution.process.ProcessAdapter
import com.intellij.execution.process.ProcessEvent
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.service
import com.intellij.openapi.project.Project
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Where the local engine's jar comes from, and the command that starts it. Pure, so it is tested
 * without an IDE: [LocalEngineService] supplies the downloader, the cache directory and the process.
 *
 * The jar is the engine release's `eventconductor-dev-engine-<version>.jar` (apps/dev-app with its
 * `local` profile: in-memory H2, embedded workers, test runs and try for unidentified callers),
 * checked against the `.sha256` published next to it, and cached per version. A local jar set in
 * the settings wins: for development of the engine itself, and for working offline.
 */
internal object LocalEngineJar {
    val JAR = ReleaseJar("eventconductor-dev-engine", "local engine", "EventConductor: Configure Local Engine")
    const val RELEASES = ReleaseJar.RELEASES

    /** The engine release this plugin was built against (resource `eventconductor-local-engine.properties`). */
    val defaultVersion: String get() = ReleaseJar.defaultVersion

    fun version(value: String): String = ReleaseJar.version(value)
    fun fileName(version: String) = JAR.fileName(version)
    fun url(version: String) = JAR.url(version)
    fun cached(cacheRoot: Path, version: String): Path = JAR.cached(cacheRoot, version)
    fun parseSha256(text: String): String = ReleaseJar.parseSha256(text)
    fun sha256(file: Path): String = ReleaseJar.sha256(file)

    /** See [ReleaseJar.resolve]. */
    fun resolve(override: String?, version: String, cacheRoot: Path, downloader: ReleaseJar.Downloader): Path =
        JAR.resolve(override, version, cacheRoot, downloader)

    /** The command line: loopback only, the `local` profile, and the project's optional overrides. */
    fun command(java: Path, jar: Path, port: Int, projectDir: Path?): List<String> {
        require(port in 1..65535) { "Invalid port $port." }
        return buildList {
            add(java.toString())
            add("-XX:TieredStopAtLevel=1") // starts faster; a test engine does not need peak throughput
            add("-jar"); add(jar.toString())
            add("--spring.profiles.active=local")
            add("--server.address=127.0.0.1")
            add("--server.port=$port")
            projectDir?.let { add("--spring.config.additional-location=optional:file:${it.resolve(PROJECT_PROPERTIES)}") }
        }
    }

    /** Per-project settings for the local engine (workflow.http.connections.*, credentials, ...). */
    const val PROJECT_PROPERTIES = "eventconductor-dev.properties"

    fun javaOfThisIde(): Path {
        val home = Paths.get(System.getProperty("java.home"))
        val exe = if (System.getProperty("os.name").lowercase().startsWith("windows")) "java.exe" else "java"
        return home.resolve("bin").resolve(exe)
    }

    fun freePort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
}

/** Settings of the local engine, IDE-wide: a jar to use instead of downloading, and the version to download. */
internal val LocalEngineSettings = ReleaseJarSettings("eventconductor.localEngine")

/**
 * One local engine per project, started on demand and stopped with the project (or from its console).
 * Its output goes to a Run tool window console with the usual Stop button.
 */
@Service(Service.Level.PROJECT)
internal class LocalEngineService(private val project: Project) : Disposable {

    @Volatile private var handler: OSProcessHandler? = null
    @Volatile private var endpoint: String? = null
    private val lock = Any()

    val runningEndpoint: String? get() = endpoint?.takeIf { handler?.isProcessTerminated == false }

    /**
     * The endpoint of a running local engine, starting one first if needed. Blocks until the engine answers
     * HTTP (or fails); never call it on the EDT.
     */
    fun ensureRunning(): String {
        runningEndpoint?.let { return it }
        synchronized(lock) {
            runningEndpoint?.let { return it }
            notify("Starting the local EventConductor engine…", NotificationType.INFORMATION)
            val jar = LocalEngineJar.resolve(LocalEngineSettings.jarOverride, LocalEngineSettings.version,
                Paths.get(PathManager.getSystemPath(), "eventconductor", "engines"), IdeDownloader)
            val port = LocalEngineJar.freePort()
            val projectDir = project.basePath?.let { Paths.get(it) }
            val command = GeneralCommandLine(LocalEngineJar.command(LocalEngineJar.javaOfThisIde(), jar, port, projectDir))
                .withWorkDirectory(Files.createDirectories(Paths.get(PathManager.getSystemPath(), "eventconductor", "work")).toFile())
                .withParentEnvironmentType(GeneralCommandLine.ParentEnvironmentType.CONSOLE)
            val started = OSProcessHandler(command)
            val url = "http://127.0.0.1:$port/"
            started.addProcessListener(object : ProcessAdapter() {
                override fun processTerminated(event: ProcessEvent) {
                    if (handler === started) { handler = null; endpoint = null }
                }
            })
            handler = started
            ApplicationManager.getApplication().invokeAndWait {
                RunContentExecutor(project, started).withTitle("EventConductor local engine").withActivateToolWindow(false).run()
            }
            awaitReady(started, url)
            endpoint = url
            notify("Local EventConductor engine ready at $url (version ${if (LocalEngineSettings.jarOverride != null) "from your jar" else LocalEngineSettings.version}).",
                NotificationType.INFORMATION)
            return url
        }
    }

    fun stop() {
        handler?.destroyProcess()
        handler = null; endpoint = null
    }

    private fun awaitReady(process: OSProcessHandler, url: String) {
        val deadline = System.currentTimeMillis() + 180_000
        while (System.currentTimeMillis() < deadline) {
            if (process.isProcessTerminated) throw IOException("The local engine stopped while starting; see its console.")
            if (answers(url)) return
            Thread.sleep(500)
        }
        process.destroyProcess()
        throw IOException("The local engine did not answer within 3 minutes; see its console.")
    }

    /** Any HTTP answer from the engine's REST API means it is up (a missing process is a 404). */
    private fun answers(url: String): Boolean = try {
        val connection = URI(url + "workflow/api/processes/local-engine-check/graph").toURL().openConnection() as HttpURLConnection
        connection.connectTimeout = 1000; connection.readTimeout = 2000
        try { connection.responseCode > 0 } finally { connection.disconnect() }
    } catch (e: IOException) { false }

    private fun notify(text: String, type: NotificationType) {
        NotificationGroupManager.getInstance().getNotificationGroup("EventConductor").createNotification(text, type).notify(project)
    }

    override fun dispose() = stop()

    companion object {
        fun of(project: Project): LocalEngineService = project.service()
    }
}
