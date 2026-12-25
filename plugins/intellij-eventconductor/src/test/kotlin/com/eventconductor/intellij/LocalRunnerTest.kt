package com.eventconductor.intellij

import junit.framework.TestCase
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.HexFormat

/** The local runner: where its jar comes from and the command line a run configuration becomes. */
class LocalRunnerTest : TestCase() {

    private lateinit var cache: Path
    override fun setUp() { super.setUp(); cache = Files.createTempDirectory("ec-runners") }
    override fun tearDown() { cache.toFile().deleteRecursively(); super.tearDown() }

    private val java = Paths.get("/jbr/bin/java")
    private val jar = Paths.get("/cache/runner.jar")

    fun testTheReleaseAssetIsTheRunnersOwn() {
        assertEquals("https://github.com/miguelperezcolom/eventconductor/releases/download/v2.49.0/eventconductor-runner-2.49.0.jar",
            LocalRunner.JAR.url("2.49.0"))
        assertEquals(cache.resolve("2.49.0").resolve("eventconductor-runner-2.49.0.jar"), LocalRunner.JAR.cached(cache, "2.49.0"))
    }

    fun testTheDefaultRunnerIsTheFirstReleaseThatShipsIt() {
        assertEquals("2.58.2", ReleaseJar.defaultRunnerVersion)
    }

    fun testARunnerDownloadIsCheckedAndCachedLikeTheEngine() {
        val bytes = "runner".toByteArray()
        val sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        val downloader = object : ReleaseJar.Downloader {
            override fun toFile(url: String, target: Path) { Files.write(target, bytes) }
            override fun text(url: String) = "$sha  eventconductor-runner-2.49.0.jar"
        }
        val resolved = LocalRunner.JAR.resolve(null, "2.49.0", cache, downloader)
        assertTrue(bytes.contentEquals(Files.readAllBytes(resolved)))
    }

    fun testAReleaseWithoutTheRunnerSaysToConfigureAJar() {
        val missing = object : ReleaseJar.Downloader {
            override fun toFile(url: String, target: Path) = throw ReleaseJar.NotFound(url)
            override fun text(url: String): String = throw ReleaseJar.NotFound(url)
        }
        try {
            LocalRunner.JAR.resolve(null, "2.48.1", cache, missing); fail()
        } catch (expected: IOException) {
            val message = expected.message!!
            assertTrue(message, message.contains("eventconductor-runner-2.48.1.jar"))
            assertTrue(message, message.contains("Configure Local Runner"))
            assertTrue(message, message.contains("404"))
        }
        assertTrue(cache.resolve("2.48.1").toFile().list().isNullOrEmpty())
    }

    fun testAJarOfYourOwnWinsWithoutDownloading() {
        val own = Files.write(cache.resolve("workflow-runner-1.0-SNAPSHOT-exec.jar"), byteArrayOf(1))
        val never = object : ReleaseJar.Downloader {
            override fun toFile(url: String, target: Path) = fail("downloaded")
            override fun text(url: String): String { fail("downloaded"); return "" }
        }
        assertEquals(own, LocalRunner.JAR.resolve(" $own ", "2.48.1", cache, never))
    }

    fun testTheSimplestRunIsJavaJarTheFile() {
        assertEquals(listOf("/jbr/bin/java", "-XX:TieredStopAtLevel=1", "-jar", "/cache/runner.jar", "/w/booking.ec.yaml"),
            LocalRunner.command(java, jar, LocalRunner.Options(file = "/w/booking.ec.yaml")))
    }

    fun testEveryOptionBecomesItsRunnerFlag() {
        val command = LocalRunner.command(java, jar, LocalRunner.Options(
            file = "/w/booking.ec.yaml", variables = """{"guest": "Ann Lee", "nights": 3}""", scenario = "s.yaml#approved",
            offline = true, timeout = "PT2M", programArgs = "--verbose --set \"greeting=hello world\"", vmOptions = "-Xmx512m -Dx=1",
            config = "/w/eventconductor-dev.properties", debugPort = 0))
        assertEquals(listOf("/jbr/bin/java", "-XX:TieredStopAtLevel=1", "-Xmx512m", "-Dx=1", "-jar", "/cache/runner.jar",
            "/w/booking.ec.yaml", "--variables", """{"guest": "Ann Lee", "nights": 3}""", "--scenario", "s.yaml#approved",
            "--offline", "--timeout", "PT2M", "--config", "/w/eventconductor-dev.properties",
            "--verbose", "--set", "greeting=hello world", "--debug", "0"), command)
    }

    fun testVariablesTextWinsOverAVariablesFileAndBlanksAreLeftOut() {
        val both = LocalRunner.command(java, jar, LocalRunner.Options(file = "f.ec", variables = "{}", variablesFile = "v.json"))
        assertTrue(both.containsAll(listOf("--variables", "{}")))
        assertFalse(both.contains("--variables-file"))
        val file = LocalRunner.command(java, jar, LocalRunner.Options(file = "f.ec", variables = "  ", variablesFile = "v.json",
            timeout = " ", config = "", scenario = "", programArgs = " "))
        assertEquals(listOf("--variables-file", "v.json"), file.drop(5))
    }

    fun testADefinitionIsRequired() {
        try { LocalRunner.command(java, jar, LocalRunner.Options(file = " ")); fail() } catch (expected: IllegalArgumentException) {}
        try { LocalRunner.command(java, jar, LocalRunner.Options(file = "f.ec", debugPort = 70000)); fail() } catch (expected: IllegalArgumentException) {}
    }

    fun testTheDebuggerLineGivesThePort() {
        assertEquals(51234, LocalRunner.debugPort("EventConductor debugger listening on 127.0.0.1:51234"))
        assertEquals(5005, LocalRunner.debugPort("EventConductor debugger listening on 127.0.0.1:5005\n"))
        assertNull(LocalRunner.debugPort("▶ workflow 'booking' from workflows/booking.ec.yaml"))
        assertNull(LocalRunner.debugPort("EventConductor debugger listening on 10.0.0.1:5005"))
        assertNull(LocalRunner.debugPort("EventConductor debugger listening on 127.0.0.1:99999"))
    }

    fun testExitCodesAreExplained() {
        for (code in listOf(0, 1, 2, 3, 4, 130)) assertNotNull(LocalRunner.exitMeaning(code))
        assertNull(LocalRunner.exitMeaning(137))
    }

    fun testAConfigurationIsNamedAfterItsWorkflow() {
        assertEquals("booking", WorkflowRuns.name("booking.ec.yaml"))
        assertEquals("orders", WorkflowRuns.name("orders.ec"))
        assertEquals("sync", WorkflowRuns.name("sync.workflow.yml"))
        assertEquals(".ec", WorkflowRuns.name(".ec"))
    }
}
