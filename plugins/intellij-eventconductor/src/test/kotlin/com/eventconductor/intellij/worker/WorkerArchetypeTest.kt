package com.eventconductor.intellij.worker

import com.eventconductor.intellij.implementation.ActionImplementations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class WorkerArchetypeTest {

    private fun options(framework: String) = WorkerArchetype.Options(
        groupId = "com.acme", artifactId = "payments-worker", packageName = "com.acme.payments",
        framework = framework, topic = "payments")

    private fun List<WorkerArchetype.File>.text(path: String) =
        firstOrNull { it.path == path }?.content ?: throw AssertionError("no $path in ${map { it.path }}")

    @Test
    fun eachFrameworkGetsItsOwnSourcesInThePackage() {
        val expected = mapOf(
            "spring-boot" to listOf("SayHello.java", "Tasks.java", "Worker.java"),
            "java" to listOf("SayHello.java", "Tasks.java", "Worker.java"),
            "micronaut" to listOf("RemoteWorkerService.java", "SayHello.java", "Tasks.java", "Worker.java"),
            "quarkus" to listOf("RemoteWorkerProducer.java", "SayHello.java", "Tasks.java", "Worker.java"))
        for ((framework, sources) in expected) {
            val files = WorkerArchetype.files(options(framework))
            val paths = files.map { it.path }
            assertEquals(framework, sources, paths.filter { it.startsWith("src/main/java/com/acme/payments/") }.map { it.substringAfterLast('/') }.sorted())
            assertTrue(framework, paths.containsAll(listOf("pom.xml", "README.md", ".gitignore", "src/main/resources/application.properties",
                "src/test/java/com/acme/payments/SayHelloTest.java")))
            assertFalse(framework, paths.any { it.startsWith("frameworks/") || it.contains("__") || it == "gitignore" })
            assertTrue(framework, files.text("pom.xml").contains("<artifactId>payments-worker</artifactId>"))
            assertTrue(framework, files.text("src/main/java/com/acme/payments/Worker.java").startsWith("package com.acme.payments;"))
        }
    }

    @Test
    fun theTemplatesAreFilledInAndTheRuntimePlaceholdersKept() {
        val files = WorkerArchetype.files(options("spring-boot"))
        val properties = files.text("src/main/resources/application.properties")
        assertTrue(properties, properties.contains("eventconductor.worker.remote.url=\${EVENTCONDUCTOR_URL:http://localhost:8080}"))
        assertTrue(properties, properties.contains("eventconductor.worker.remote.topics=\${EVENTCONDUCTOR_TOPICS:payments}"))
        assertTrue(properties, properties.contains("spring.main.web-application-type=none"))
        assertFalse(properties, properties.contains("#if") || properties.contains("#set"))
        val pom = files.text("pom.xml")
        assertTrue(pom, pom.contains("<version>\${eventconductor.version}</version>"))
        assertTrue(pom, pom.contains("spring-boot-starter-parent"))
        assertFalse(pom, pom.contains("quarkus") || pom.contains("micronaut"))
        val tasks = files.text("src/main/java/com/acme/payments/Tasks.java")
        assertTrue(tasks, tasks.contains("new TaskRegistration<>(\"say-hello\", 1, \"payments\", SayHello.In.class"))
        assertTrue(tasks, tasks.contains("sayHelloTask(SayHello handler)"))
        val java = WorkerArchetype.files(options("java")).text("src/main/java/com/acme/payments/Worker.java")
        assertTrue(java, java.contains("Pattern.compile(\"[\$]\\\\{"))
    }

    @Test
    fun theVersionIsTheOneAskedFor() {
        val pom = WorkerArchetype.files(options("quarkus").copy(eventconductorVersion = "2.51.0")).text("pom.xml")
        assertTrue(pom, pom.contains("<eventconductor.version>2.51.0</eventconductor.version>"))
        assertTrue(pom, pom.contains("quarkus-bom"))
    }

    @Test
    fun aWorkerForAStepServesItWithAHandlerForItsFields() {
        val o = options("micronaut").copy(stepId = "charge-card", stepVersion = 2, handler = "ChargeCardHandler")
        val fields = ActionImplementations.StepFields(
            input = listOf(ActionImplementations.Field("amount", ActionImplementations.FieldType.INTEGER),
                ActionImplementations.Field("card")),
            output = listOf(ActionImplementations.Field("chargeId")), inputFrom = "mapping", outputFrom = "mapping")
        val files = NewWorker.files(o, NewWorker.StepHandler("the ACTION step {@code charge-card}", fields, "payments"))
        val handler = files.text("src/main/java/com/acme/payments/ChargeCardHandler.java")
        assertTrue(handler, handler.contains("@Singleton\npublic class ChargeCardHandler implements TaskHandler<ChargeCardHandler.In, ChargeCardHandler.Out>"))
        assertTrue(handler, handler.contains("public record In(Long amount, String card) {}"))
        assertTrue(handler, handler.contains("public record Out(String chargeId) {}"))
        assertTrue(handler, handler.contains("import jakarta.inject.Singleton;"))
        val tasks = files.text("src/main/java/com/acme/payments/Tasks.java")
        assertTrue(tasks, tasks.contains("new TaskRegistration<>(\"charge-card\", 2, \"payments\", ChargeCardHandler.In.class"))
        assertFalse(files.any { it.path.endsWith("ChargeCardHandlerTest.java") })   // the example test greets Ana
    }

    @Test
    fun aJavaHandlerHasNoBeanAnnotation() {
        val handler = NewWorker.stepHandlerSource(options("java").copy(handler = "X"),
            NewWorker.StepHandler("a step", ActionImplementations.StepFields(emptyList(), emptyList(), "none", "none")))
        assertTrue(handler, handler.contains("\npublic class X implements"))
        assertTrue(handler, handler.contains("public record In() {}"))
        assertFalse(handler, handler.lines().any { it.startsWith("@") })
    }

    @Test
    fun theReactorGetsTheModuleOnce() {
        val pom = "<project>\n  <modules>\n    <module>app</module>\n  </modules>\n</project>"
        assertEquals("<project>\n  <modules>\n    <module>app</module>\n    <module>w</module>\n  </modules>\n</project>", NewWorker.withModule(pom, "w"))
        assertNull(NewWorker.withModule(NewWorker.withModule(pom, "w")!!, "w"))
        assertNull(NewWorker.withModule("<project/>", "w"))
    }

    @Test
    fun theDefaultsComeFromTheArchetype() {
        val defaults = WorkerArchetype.defaults()
        assertEquals("spring-boot", defaults["framework"])
        assertTrue(defaults.toString(), defaults["eventconductorVersion"]?.isNotBlank() == true)
        assertFalse(defaults["eventconductorVersion"]!!.contains("@"))
    }

    /**
     * The same files as Maven: the archetype's integration-test projects, generated by mvn archetype:generate (build
     * modules/worker-archetype with -Darchetype.test.skip=false first; skipped when they are not there).
     */
    @Test
    fun rendersWhatMavenGives() {
        val target = java.io.File("../../modules/worker-archetype/target")
        assumeTrue("no Maven-generated projects", java.io.File(target, "test-classes/projects/java/project").isDirectory)
        for (framework in WorkerArchetype.FRAMEWORKS) {
            val dir = java.io.File(target, "test-classes/projects/$framework")
            val generated = java.io.File(dir, "project/greetings-worker")
            val props = java.util.Properties().apply { java.io.File(dir, "archetype.properties").reader().use { load(it) } }
            val version = Regex("""<requiredProperty key="eventconductorVersion">\s*<defaultValue>([^<]*)""")
                .find(java.io.File(target, "classes/META-INF/maven/archetype-metadata.xml").readText())!!.groupValues[1]
            val files = WorkerArchetype.files(WorkerArchetype.Options(props.getProperty("groupId"), props.getProperty("artifactId"),
                props.getProperty("version"), props.getProperty("package"), props.getProperty("framework"), props.getProperty("topic"),
                props.getProperty("stepId") ?: "say-hello", props.getProperty("stepVersion")?.toInt() ?: 1,
                props.getProperty("handler") ?: "SayHello", version))
            val expected = generated.walkTopDown().onEnter { it.name != "target" }
                .filter { it.isFile && it.name != "build.log" }.map { it.relativeTo(generated).invariantSeparatorsPath }.sorted().toList()
            assertEquals(framework, expected, files.map { it.path }.sorted())
            for (f in files) assertEquals("$framework ${f.path}", java.io.File(generated, f.path).readText(), f.content)
        }
    }

    @Test
    fun velocityIgnoresTheContextClassLoaderOfTheIde() {
        // In the IDE the context class loader is the platform's, which loads a Velocity of its own. A loader with its
        // own copy of Velocity stands in for it: the classes Velocity names in its defaults would come from that copy
        // and not fit the engine's ("does not implement ResourceManager"). The templates still render, and the
        // caller's loader is put back.
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        val classUrl = org.apache.velocity.app.VelocityEngine::class.java.getResource("VelocityEngine.class").toString()
        assumeTrue("Velocity is not loaded from a jar: $classUrl", classUrl.startsWith("jar:") && classUrl.contains("!/"))
        val velocityJar = java.net.URI(classUrl.removePrefix("jar:").substringBefore("!/")).toURL()
        val foreign = java.net.URLClassLoader(arrayOf(velocityJar), null)
        thread.contextClassLoader = foreign
        try {
            val files = WorkerArchetype.files(options("java"))
            assertTrue(files.text("pom.xml").contains("<artifactId>payments-worker</artifactId>"))
            assertTrue(thread.contextClassLoader === foreign)
        } finally {
            thread.contextClassLoader = previous
        }
    }
}
