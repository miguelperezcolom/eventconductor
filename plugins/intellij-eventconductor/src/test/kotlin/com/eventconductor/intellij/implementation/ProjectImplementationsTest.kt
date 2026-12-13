package com.eventconductor.intellij.implementation

import com.eventconductor.intellij.implementation.ActionImplementations.Kind
import com.intellij.openapi.application.runReadAction
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/**
 * The project half, in a light fixture: the Java PSI finder (generated interface inheritors, TaskRegistration
 * handlers), its merge with the text reading, the gutter icon on the ACTION's id line, and the create writing files.
 */
class ProjectImplementationsTest : BasePlatformTestCase() {

    private val definition = """
        id: hola
        steps:
          - { id: start, type: START }
          - id: enviar
            type: ACTION
          - id: apuntar
            type: ACTION
          - id: greet-step
            type: ACTION
            task: greet
          - id: nadie
            type: ACTION
            input:
              nombre: "${'$'}{nombre}"
    """.trimIndent() + "\n"

    override fun setUp() {
        super.setUp()
        // The worker-api types, as the library would bring them.
        myFixture.addFileToProject("io/mateu/workflow/worker/api/TaskContext.java", "package io.mateu.workflow.worker.api;\npublic interface TaskContext {}\n")
        myFixture.addFileToProject("io/mateu/workflow/worker/api/TaskHandler.java",
            "package io.mateu.workflow.worker.api;\npublic interface TaskHandler<I, O> { O handle(I input, TaskContext context) throws Exception; }\n")
        myFixture.addFileToProject("io/mateu/workflow/worker/api/TaskRegistration.java",
            "package io.mateu.workflow.worker.api;\npublic record TaskRegistration<I, O>(String id, int version, String topic, Class<I> inputType, Class<O> outputType, TaskHandler<I, O> handler) {}\n")
        // A generated contract interface (target/generated-sources in a real build).
        myFixture.addFileToProject("com/acme/tasks/greetings/GreetV1Task.java",
            "package com.acme.tasks.greetings;\npublic interface GreetV1Task extends io.mateu.workflow.worker.api.TaskHandler<Object, Object> {}\n")
        myFixture.addFileToProject("app/GreetHandler.java", """
            package app;

            import com.acme.tasks.greetings.GreetV1Task;

            /** Implements the contract through a base class: only the PSI sees it. */
            public class GreetHandler extends BaseGreet {
            }
        """.trimIndent())
        myFixture.addFileToProject("app/BaseGreet.java", "package app;\npublic abstract class BaseGreet implements com.acme.tasks.greetings.GreetV1Task {}\n")
        myFixture.addFileToProject("app/EnviarSaludo.java", """
            package app;

            import io.mateu.workflow.worker.api.*;

            public class EnviarSaludo implements TaskHandler<String, String> {
                public String handle(String input, TaskContext context) { return input; }
            }
        """.trimIndent())
        myFixture.addFileToProject("app/Registro.java", """
            package app;

            import io.mateu.workflow.worker.api.TaskContext;

            public class Registro {
                String apuntar(String in, TaskContext c) { return in; }
            }
        """.trimIndent())
        myFixture.addFileToProject("app/Tareas.java", """
            package app;

            import io.mateu.workflow.worker.api.TaskRegistration;

            public class Tareas {
                static final String ENVIAR = "enviar";
                TaskRegistration<String, String> enviar(EnviarSaludo tarea) {
                    return new TaskRegistration<>(ENVIAR, 1, null, String.class, String.class, tarea);
                }
                TaskRegistration<String, String> apuntar(Registro registro) {
                    return new TaskRegistration<>("apuntar", 1, null, String.class, String.class, registro::apuntar);
                }
            }
        """.trimIndent())
        myFixture.addFileToProject("worker/Worker.java", """
            package worker;

            public class Worker {
                Object serve(String step) {
                    switch (step) {
                        case "enviar": return 1;
                        default: return null;
                    }
                }
            }
        """.trimIndent())
    }

    private fun labels(list: List<ActionImplementations.Entry>) = list.map { "${it.label} · ${it.kind}" + if (it.weak) " (weak)" else "" }

    fun testThePsiFinderResolvesWhatTheTextCannot() {
        val finder = JavaImplementationFinder()
        val scope = GlobalSearchScope.projectScope(project)
        val greet = runReadAction { finder.find(project, ActionImplementations.Target("greet"), scope) }
        assertTrue(labels(greet).toString(), labels(greet).contains("GreetHandler · implements GreetV1Task"))
        // A constant as the id, and a variable as the handler: resolved through the PSI.
        val enviar = runReadAction { finder.find(project, ActionImplementations.Target("enviar"), scope) }
        assertEquals(listOf("EnviarSaludo · TaskHandler · Tareas.java:8"), labels(enviar))
        assertTrue(enviar.single().ref.endsWith("/app/EnviarSaludo.java:5"))
        val apuntar = runReadAction { finder.find(project, ActionImplementations.Target("apuntar"), scope) }
        assertEquals(listOf("Registro.apuntar · TaskHandler · Tareas.java:11"), labels(apuntar))
        assertTrue(apuntar.single().ref.endsWith("/app/Registro.java:6"))
    }

    fun testTheProjectReadingMergesPsiAndText() {
        val found = runReadAction { ProjectImplementations.find(project, definition) }
        assertEquals(listOf("enviar", "apuntar", "greet-step", "nadie"), found.keys.toList())
        assertEquals(listOf("EnviarSaludo · TaskHandler · Tareas.java:8", "Worker.java:6 · case \"enviar\" (weak)"), labels(found["enviar"]!!))
        assertEquals(listOf("Registro.apuntar · TaskHandler · Tareas.java:11"), labels(found["apuntar"]!!))
        assertTrue(labels(found["greet-step"]!!).contains("GreetHandler · implements GreetV1Task"))
        assertEquals(emptyList<String>(), labels(found["nadie"]!!))
    }

    fun testTheGutterOnActionIdLines() {
        myFixture.configureByText("hola.ec.yaml", definition)
        val gutters = myFixture.findAllGutters().map { it.tooltipText ?: "" }
        assertTrue(gutters.toString(), gutters.any { it.startsWith("2 implementations") })
        assertTrue(gutters.toString(), gutters.contains("Go to Registro.apuntar (TaskHandler · Tareas.java:11)"))
        assertTrue(gutters.toString(), gutters.contains("No code found for 'nadie': create an implementation…"))
    }

    fun testCreateWritesTheHandlerAndItsRegistrationInTheModule() {
        myFixture.addFileToProject("svc/pom.xml", "<project/>")
        val workflow = myFixture.addFileToProject("svc/src/main/resources/workflows/hola.ec.yaml", definition).virtualFile
        val plan = runReadAction { CreateImplementation.plan(project, workflow, "nadie") }!!
        assertEquals("svc", plan.moduleRoot.name)
        assertEquals("mapping", plan.fields.inputFrom)
        assertFalse(plan.build.wired)
        val options = CreateImplementation.options(plan, Kind.HANDLER, "app.svc", "NadieHandler")
        val written = CreateImplementation.write(project, plan.moduleRoot, CreateImplementation.filesFor(plan, options))
        assertEquals(listOf("NadieHandler.java", "NadieRegistration.java"), written.map { it.name })
        val handler = plan.moduleRoot.findFileByRelativePath("src/main/java/app/svc/NadieHandler.java")!!
        val text = String(handler.contentsToByteArray())
        assertTrue(text.contains("public record Input(String nombre) {}"))
        assertTrue(text.contains("implements TaskHandler<NadieHandler.Input, NadieHandler.Output>"))
        val registration = String(plan.moduleRoot.findFileByRelativePath("src/main/java/app/svc/NadieRegistration.java")!!.contentsToByteArray())
        assertTrue(registration.contains("new TaskRegistration<>(\"nadie\", 1, null"))
        // Now found: the new handler is what the step resolves to.
        val found = runReadAction { ProjectImplementations.findOne(project, "nadie", null) }
        assertEquals("NadieHandler", found.first().label)
    }

    fun testCreateAContractUsesTheExistingContract() {
        myFixture.addFileToProject("svc/pom.xml", "<project><parent><artifactId>task-module-parent</artifactId></parent>" +
            "<properties><ec.basePackage>com.acme.tasks</ec.basePackage></properties></project>")
        myFixture.addFileToProject("svc/src/main/resources/tasks/greet.ectask", "id: greet\nversion: 3\ngroup: greetings\n")
        val workflow = myFixture.addFileToProject("svc/src/main/resources/workflows/hola.ec.yaml", definition).virtualFile
        val plan = runReadAction { CreateImplementation.plan(project, workflow, "greet-step") }!!
        assertTrue(plan.build.wired)
        assertEquals(3, plan.version)
        assertEquals("GreetV3Task", plan.contractInterface)
        val options = CreateImplementation.options(plan, Kind.CONTRACT, "app", "GreetHandler3")
        val files = CreateImplementation.filesFor(plan, options)
        assertEquals("the contract is there already", listOf("src/main/java/app/GreetHandler3.java"), files.map { it.path })
        assertTrue(files.single().content.contains("import com.acme.tasks.greetings.GreetV3Task;"))
    }
}
