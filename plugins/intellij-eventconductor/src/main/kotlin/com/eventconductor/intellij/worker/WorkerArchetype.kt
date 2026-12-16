package com.eventconductor.intellij.worker

import org.apache.velocity.VelocityContext
import org.apache.velocity.app.VelocityEngine
import java.io.StringWriter
import java.util.Properties
import java.util.jar.JarFile

/**
 * A new worker service, from the templates of `io.mateu.workflow:worker-archetype` (bundled with the plugin), rendered
 * here as `mvn archetype:generate` would: the same files, without Maven or a network. The archetype stays the one
 * source of the project; this only maps its resources to paths and fills them in.
 */
object WorkerArchetype {

    val FRAMEWORKS = listOf("spring-boot", "java", "micronaut", "quarkus")

    data class Options(
        val groupId: String,
        val artifactId: String,
        val version: String = "0.1.0-SNAPSHOT",
        val packageName: String,
        val framework: String = "spring-boot",
        val topic: String,
        val stepId: String = "say-hello",
        val stepVersion: Int = 1,
        val handler: String = "SayHello",
        /** worker-remote's version; null: the archetype's default. */
        val eventconductorVersion: String? = null,
    )

    data class File(val path: String, val content: String)

    private const val ROOT = "archetype-resources/"
    private const val METADATA = "META-INF/maven/archetype-metadata.xml"

    /** The archetype's defaults (eventconductorVersion, the framework versions…), from its descriptor. */
    fun defaults(): Map<String, String> {
        val text = resource(METADATA) ?: return emptyMap()
        return Regex("""<requiredProperty key="([^"]+)">\s*<defaultValue>([^<]*)</defaultValue>""")
            .findAll(text).associate { it.groupValues[1] to it.groupValues[2] }
    }

    /** The project's files, relative to its own folder (`<artifactId>/`). */
    fun files(options: Options): List<File> {
        require(options.framework in FRAMEWORKS) { "Unknown framework '${options.framework}': use ${FRAMEWORKS.joinToString()}" }
        val properties = defaults().filterKeys { !it.contains("\${") } + mapOf(
            "groupId" to options.groupId, "artifactId" to options.artifactId, "version" to options.version,
            "package" to options.packageName, "framework" to options.framework, "topic" to options.topic,
            "stepId" to options.stepId, "stepVersion" to options.stepVersion.toString(), "handler" to options.handler) +
            (options.eventconductorVersion?.let { mapOf("eventconductorVersion" to it) } ?: emptyMap())
        val templates = templates()
        return withPluginClassLoader {
            val engine = VelocityEngine(Properties().apply {
                setProperty("runtime.strict_mode.enable", "false")
                setProperty("runtime.log.log_invalid_references", "false")
            }).apply { init() }
            val context = VelocityContext().apply { properties.forEach { (k, v) -> put(k, v) } }
            templates.mapNotNull { (relative, text) ->
                val path = target(relative, options) ?: return@mapNotNull null
                val out = StringWriter()
                engine.evaluate(context, out, relative, text)
                File(path, out.toString())
            }.sortedBy { it.path }
        }
    }

    /**
     * Runs [block] with the plugin's class loader as the thread's context class loader. Velocity looks up its
     * defaults (`velocity.properties`) and the classes they name through the context class loader first; in the IDE
     * that is the platform's, which bundles a Velocity of its own (1.7, for file templates), so Velocity 2 read the
     * old defaults and failed to initialise with an error about its resource manager or properties.
     */
    internal fun <T> withPluginClassLoader(block: () -> T): T {
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        thread.contextClassLoader = WorkerArchetype::class.java.classLoader
        try {
            return block()
        } finally {
            thread.contextClassLoader = previous
        }
    }

    /**
     * Where a template goes: `frameworks/<framework>/…` only for the chosen framework, without that prefix; the
     * package folders after `src/main/java` and `src/test/java`; `__handler__` as the handler's name; `gitignore`
     * as `.gitignore`. Null for a file that is not part of this project. The same as archetype-metadata.xml and
     * archetype-post-generate.groovy.
     */
    fun target(relative: String, options: Options): String? {
        var path = relative
        if (path.startsWith("frameworks/")) {
            val prefix = "frameworks/${options.framework}/"
            if (!path.startsWith(prefix)) return null
            path = path.removePrefix(prefix)
        }
        val packagePath = options.packageName.replace('.', '/')
        for (root in listOf("src/main/java/", "src/test/java/")) {
            if (path.startsWith(root)) path = root + packagePath + "/" + path.removePrefix(root)
        }
        path = path.replace("__handler__", options.handler)
        return if (path == "gitignore") ".gitignore" else path
    }

    /** The archetype's templates: path under archetype-resources/ → text. */
    private fun templates(): List<Pair<String, String>> {
        val anchor = WorkerArchetype::class.java.classLoader.getResource(ROOT + "pom.xml")
            ?: error("The worker archetype is not bundled with the plugin")
        // jar:file:/…/worker-archetype-<v>.jar!/archetype-resources/pom.xml (the IDE's URL handlers do not always give a
        // JarURLConnection for it, so the jar's path is read from the URL itself)
        val url = anchor.toString()
        require(url.startsWith("jar:") && url.contains("!/")) { "The worker archetype is not in a jar: $url" }
        val jarFile = java.io.File(java.net.URI(url.removePrefix("jar:").substringBefore("!/")))
        JarFile(jarFile).use { jar ->
            return jar.entries().asSequence()
                .filter { !it.isDirectory && it.name.startsWith(ROOT) }
                .map { it.name.removePrefix(ROOT) to jar.getInputStream(it).use { s -> s.readBytes().toString(Charsets.UTF_8) } }
                .toList()
        }
    }

    private fun resource(name: String): String? =
        WorkerArchetype::class.java.classLoader.getResourceAsStream(name)?.use { it.readBytes().toString(Charsets.UTF_8) }

    // ── names ────────────────────────────────────────────────────────────────────────────────────────────

    fun isArtifactId(s: String) = Regex("^[a-z0-9][a-z0-9._-]*$").matches(s)
    fun isGroupId(s: String) = Regex("^[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+)*$").matches(s)
    fun isTopic(s: String) = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$").matches(s)
}
