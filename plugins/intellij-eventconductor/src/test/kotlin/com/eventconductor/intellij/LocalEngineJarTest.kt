package com.eventconductor.intellij

import junit.framework.TestCase
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.HexFormat

/** Where the local engine's jar comes from, how it is checked, and the command that starts it. */
class LocalEngineJarTest : TestCase() {

    private lateinit var cache: Path

    override fun setUp() { super.setUp(); cache = Files.createTempDirectory("ec-engines") }
    override fun tearDown() { cache.toFile().deleteRecursively(); super.tearDown() }

    private val jarBytes = "not really a jar".toByteArray()
    private val jarSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jarBytes))

    private class FakeDownloader(val bytes: ByteArray, val sha: String) : LocalEngineJar.Downloader {
        val requested = mutableListOf<String>()
        override fun toFile(url: String, target: Path) { requested += url; Files.write(target, bytes) }
        override fun text(url: String): String { requested += url; return sha }
    }

    fun testTheDefaultVersionIsBundledAndValid() {
        assertEquals(LocalEngineJar.defaultVersion, LocalEngineJar.version(LocalEngineJar.defaultVersion))
    }

    fun testVersionsAreReleaseNamesAndNothingElse() {
        assertEquals("2.47.2", LocalEngineJar.version("v2.47.2"))
        assertEquals("2.48.0-rc.1", LocalEngineJar.version("2.48.0-rc.1"))
        for (bad in listOf("", "latest", "2.47", "../2.47.2", "2.47.2/../../x")) {
            try { LocalEngineJar.version(bad); fail("accepted '$bad'") } catch (expected: IllegalArgumentException) {}
        }
    }

    fun testTheReleaseAssetUrl() {
        assertEquals("https://github.com/miguelperezcolom/eventconductor/releases/download/v2.47.2/eventconductor-dev-engine-2.47.2.jar",
            LocalEngineJar.url("2.47.2"))
    }

    fun testShaFilesMayBeBareOrSha256sumOutput() {
        assertEquals(jarSha, LocalEngineJar.parseSha256(jarSha.uppercase() + "\n"))
        assertEquals(jarSha, LocalEngineJar.parseSha256("$jarSha  eventconductor-dev-engine-2.47.2.jar\n"))
        try { LocalEngineJar.parseSha256("<html>Not Found</html>"); fail() } catch (expected: IOException) {}
    }

    fun testADownloadIsCheckedThenCachedAndReused() {
        val downloader = FakeDownloader(jarBytes, "$jarSha  x.jar")
        val jar = LocalEngineJar.resolve(null, "2.47.2", cache, downloader)
        assertEquals(cache.resolve("2.47.2").resolve("eventconductor-dev-engine-2.47.2.jar"), jar)
        assertTrue(jarBytes.contentEquals(Files.readAllBytes(jar)))
        assertEquals(listOf(LocalEngineJar.url("2.47.2") + ".sha256", LocalEngineJar.url("2.47.2")), downloader.requested)
        val again = FakeDownloader(jarBytes, jarSha)
        assertEquals(jar, LocalEngineJar.resolve(null, "2.47.2", cache, again))
        assertTrue("the cached jar is not downloaded again", again.requested.isEmpty())
    }

    fun testAJarThatDoesNotMatchItsDigestIsNeverKept() {
        val tampered = FakeDownloader("something else".toByteArray(), jarSha)
        try { LocalEngineJar.resolve(null, "2.47.2", cache, tampered); fail() }
        catch (expected: IOException) { assertTrue(expected.message!!.contains("SHA-256")) }
        val dir = cache.resolve("2.47.2")
        assertTrue("nothing left behind: ${dir.toFile().list()?.toList()}", dir.toFile().list().isNullOrEmpty())
    }

    fun testAJarFromTheSettingsWinsAndMustExist() {
        val own = Files.write(cache.resolve("own.jar"), jarBytes)
        val downloader = FakeDownloader(jarBytes, jarSha)
        assertEquals(own, LocalEngineJar.resolve(own.toString(), "2.47.2", cache, downloader))
        assertTrue(downloader.requested.isEmpty())
        try { LocalEngineJar.resolve(cache.resolve("missing.jar").toString(), "2.47.2", cache, downloader); fail() }
        catch (expected: IOException) {}
    }

    fun testTheCommandBindsToLoopbackWithTheLocalProfileAndTheProjectsOverrides() {
        val command = LocalEngineJar.command(Paths.get("/jbr/bin/java"), Paths.get("/cache/engine.jar"), 51234, Paths.get("/work/shop"))
        assertEquals("/jbr/bin/java", command.first())
        assertTrue(command.containsAll(listOf("-jar", "/cache/engine.jar", "--spring.profiles.active=local",
            "--server.address=127.0.0.1", "--server.port=51234",
            "--spring.config.additional-location=optional:file:/work/shop/eventconductor-dev.properties")))
        assertFalse(LocalEngineJar.command(Paths.get("java"), Paths.get("e.jar"), 1, null).any { it.contains("additional-location") })
        try { LocalEngineJar.command(Paths.get("java"), Paths.get("e.jar"), 0, null); fail() } catch (expected: IllegalArgumentException) {}
    }

    fun testAFreePortIsAUsablePort() {
        assertTrue(LocalEngineJar.freePort() in 1..65535)
    }
}
