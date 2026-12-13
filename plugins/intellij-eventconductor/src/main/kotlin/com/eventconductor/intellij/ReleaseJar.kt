package com.eventconductor.intellij

import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.util.io.HttpRequests
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties

/**
 * A jar the plugin runs, attached to every EventConductor release as `<prefix>-<version>.jar` with its `.sha256`:
 * the local engine (`eventconductor-dev-engine`) and the local runner (`eventconductor-runner`). Pure, so it is tested
 * without an IDE: the caller supplies the downloader and the cache directory.
 *
 * A download is checked against the published digest before it replaces the cache, and cached per version. A jar set
 * in the settings wins: for development of EventConductor itself, for working offline, and for a release that does
 * not carry the asset yet.
 *
 * @param prefix    the asset's name before `-<version>.jar`
 * @param label     what it is, in messages ("local engine")
 * @param configure the menu entry that sets a jar of one's own, named when the download is not there
 */
internal class ReleaseJar(val prefix: String, val label: String, val configure: String) {

    fun fileName(version: String) = "$prefix-${version(version)}.jar"
    fun url(version: String) = "$RELEASES/v${version(version)}/${fileName(version)}"
    fun cached(cacheRoot: Path, version: String): Path = cacheRoot.resolve(version(version)).resolve(fileName(version))

    /**
     * The jar to run: [override] when set (it must exist), else the cached copy of [version], else a download that
     * only replaces the cache once its digest matches the published one.
     */
    fun resolve(override: String?, version: String, cacheRoot: Path, downloader: Downloader): Path {
        override?.trim()?.takeIf { it.isNotEmpty() }?.let {
            val jar = Paths.get(it)
            if (!Files.isRegularFile(jar)) throw IOException("The $label jar set in the settings does not exist: $jar")
            return jar
        }
        val jar = cached(cacheRoot, version)
        if (Files.isRegularFile(jar)) return jar
        Files.createDirectories(jar.parent)
        val expected = try {
            parseSha256(downloader.text(url(version) + ".sha256"))
        } catch (missing: NotFound) {
            throw IOException("Release ${version(version)} has no ${fileName(version)} to download (${missing.url} answered 404). " +
                "Set a $label jar of your own in Tools → $configure, or choose a release that carries it.", missing)
        }
        val partial = jar.resolveSibling(jar.fileName.toString() + ".part")
        try {
            downloader.toFile(url(version), partial)
            val actual = sha256(partial)
            if (actual != expected) throw IOException("The downloaded $label does not match its published SHA-256 " +
                "(expected $expected, got $actual). Nothing was run.")
            Files.move(partial, jar, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            Files.deleteIfExists(partial)
        }
        return jar
    }

    /** Downloads [url] into [target]; reads a small text resource. Both may throw; a 404 is [NotFound]. */
    interface Downloader {
        fun toFile(url: String, target: Path)
        fun text(url: String): String
    }

    /** The asset is not on the release (HTTP 404). */
    class NotFound(val url: String) : IOException("Not found: $url")

    companion object {
        const val RELEASES = "https://github.com/miguelperezcolom/eventconductor/releases/download"
        private val VERSION = Regex("^[0-9]+\\.[0-9]+\\.[0-9]+([.-][A-Za-z0-9.]+)?$")

        /** The release this plugin was built against (resource `eventconductor-local-engine.properties`). */
        val defaultVersion: String by lazy { bundled("engine.version") }

        /** The runner release the plugin downloads by default (`runner.version`). */
        val defaultRunnerVersion: String by lazy { bundled("runner.version") }

        private fun bundled(key: String): String {
            val properties = Properties()
            ReleaseJar::class.java.getResourceAsStream("/eventconductor-local-engine.properties")?.use { properties.load(it) }
            return properties.getProperty(key) ?: error("eventconductor-local-engine.properties has no $key")
        }

        fun version(value: String): String =
            value.trim().removePrefix("v").takeIf { VERSION.matches(it) } ?: throw IllegalArgumentException("Not an EventConductor version: '$value'.")

        /** The hex digest out of a `.sha256` file: either the bare digest or `sha256sum` output. */
        fun parseSha256(text: String): String =
            text.trim().split(Regex("\\s+")).firstOrNull()?.lowercase()?.takeIf { it.matches(Regex("^[0-9a-f]{64}$")) }
                ?: throw IOException("The .sha256 file holds no SHA-256 digest.")

        fun sha256(file: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(file).use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
            }
            return HexFormat.of().formatHex(digest.digest())
        }

        /** Where downloaded jars are cached, per kind ("engines", "runners"). */
        fun cacheRoot(kind: String): Path = Paths.get(PathManager.getSystemPath(), "eventconductor", kind)
    }
}

/** Downloads through the IDE (its proxy settings), mapping a 404 to [ReleaseJar.NotFound]. */
internal object IdeDownloader : ReleaseJar.Downloader {
    override fun toFile(url: String, target: Path) = notFoundAware(url) {
        HttpRequests.request(url).productNameAsUserAgent().saveToFile(target.toFile(), null)
    }
    override fun text(url: String): String = notFoundAware(url) { HttpRequests.request(url).productNameAsUserAgent().readString() }

    private fun <T> notFoundAware(url: String, block: () -> T): T = try { block() } catch (e: HttpRequests.HttpStatusException) {
        if (e.statusCode == 404) throw ReleaseJar.NotFound(url) else throw e
    }
}

/** IDE-wide settings of a [ReleaseJar]: a jar to use instead of downloading, and the version to download. */
internal class ReleaseJarSettings(private val key: String, private val defaultVersion: () -> String = { ReleaseJar.defaultVersion }) {
    var jarOverride: String?
        get() = PropertiesComponent.getInstance().getValue("$key.jar")?.takeIf { it.isNotBlank() }
        set(value) = PropertiesComponent.getInstance().setValue("$key.jar", value?.trim()?.takeIf { it.isNotEmpty() }, null)

    var version: String
        get() = PropertiesComponent.getInstance().getValue("$key.version")?.takeIf { it.isNotBlank() } ?: defaultVersion()
        set(value) = PropertiesComponent.getInstance().setValue("$key.version",
            ReleaseJar.version(value).takeIf { it != defaultVersion() }, null)

    /** What is run, for messages: "version 2.49.0" or "your jar". */
    fun describe(): String = if (jarOverride != null) "your jar" else "version $version"

    /**
     * The jar to run, downloading it first when needed. From the EDT it shows a cancellable modal progress (only the
     * first run of a version downloads); from any other thread it simply blocks.
     */
    fun resolve(jar: ReleaseJar, cache: Path, project: Project?): Path {
        val override = jarOverride
        val version = version
        val task = { jar.resolve(override, version, cache, IdeDownloader) }
        if (!ApplicationManager.getApplication().isDispatchThread || override != null || Files.isRegularFile(jar.cached(cache, version))) {
            return task()
        }
        return ProgressManager.getInstance().runProcessWithProgressSynchronously<Path, IOException>(
            task, "Downloading the EventConductor ${jar.label} ($version)", true, project)
    }

    /** The "Configure …" dialog: a jar of one's own, a version to download, or back to the default. */
    fun configure(project: Project?, jar: ReleaseJar, title: String, extra: String = "") {
        val current = jarOverride
        val choice = Messages.showDialog(project,
            "The ${jar.label} is downloaded from the EventConductor release (${jar.fileName(version)})" +
                (current?.let { ", unless a jar is set: currently $it" } ?: "") + "." + extra,
            title, arrayOf("Use a Jar…", "Download a Version…", "Use the Default Download", "Cancel"), 0, null)
        when (choice) {
            0 -> {
                val descriptor = FileChooserDescriptorFactory.createSingleFileDescriptor("jar").withTitle("${title} Jar")
                FileChooser.chooseFile(descriptor, project, null)?.let { jarOverride = it.path }
            }
            1 -> {
                val value = Messages.showInputDialog(project, "EventConductor version (a release with ${jar.prefix}-<version>.jar):",
                    title, null, version, null) ?: return
                try { version = value; jarOverride = null }
                catch (error: IllegalArgumentException) { Messages.showErrorDialog(project, error.message, title) }
            }
            2 -> { jarOverride = null; version = defaultVersion() }
        }
    }
}
