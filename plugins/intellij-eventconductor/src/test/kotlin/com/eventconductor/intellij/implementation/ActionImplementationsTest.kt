package com.eventconductor.intellij.implementation

import com.eventconductor.intellij.implementation.ActionImplementations.Entry
import com.eventconductor.intellij.implementation.ActionImplementations.Field
import com.eventconductor.intellij.implementation.ActionImplementations.FieldType
import com.eventconductor.intellij.implementation.ActionImplementations.Kind
import com.eventconductor.intellij.implementation.ActionImplementations.Source
import com.eventconductor.intellij.implementation.ActionImplementations.StepFields
import com.eventconductor.intellij.implementation.ActionImplementations.Target
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** The text reading and the templates (the same cases as the VS Code extension's implementations.test). */
class ActionImplementationsTest {

    private val sources = listOf(
        Source("/ws/app/EnviarSaludo.java", """
            package taller.hola;

            @Component
            public class EnviarSaludo implements TaskHandler<EnviarSaludo.Entrada, EnviarSaludo.Salida> {
                public record Entrada(String nombre) {}
            }
        """.trimIndent() + "\n"),
        Source("/ws/app/Registro.java", """
            package taller.hola;

            @Component
            public class Registro {

                Salida apuntar(Entrada entrada, TaskContext contexto) {
                    return null;
                }
            }
        """.trimIndent() + "\n"),
        Source("/ws/app/Tareas.java", """
            package taller.hola;

            @Configuration
            public class Tareas {
                @Bean
                TaskRegistration<EnviarSaludo.Entrada, EnviarSaludo.Salida> enviar(EnviarSaludo tarea) {
                    return new TaskRegistration<>("enviar", 1, null, EnviarSaludo.Entrada.class, EnviarSaludo.Salida.class, tarea);
                }
                @Bean
                TaskRegistration<Registro.Entrada, Registro.Salida> apuntar(Registro registro) {
                    return new TaskRegistration<>("apuntar", 1, null, Registro.Entrada.class,
                            Registro.Salida.class, registro::apuntar);
                }
                @Bean
                TaskRegistration<Map<String, Object>, Void> limpiar() {
                    return new TaskRegistration<>("limpiar", 2, "otro", (Class) Map.class, Void.class, (in, ctx) -> null);
                }
            }
        """.trimIndent() + "\n"),
        Source("/ws/app/GreetHandler.java", "package com.acme;\n\npublic class GreetHandler implements GreetV1Task {\n}\n"),
        Source("/ws/app/GreetTwo.kt", "package com.acme\n\nclass GreetTwo(private val repo: Repo) : GreetV2Task {\n}\n"),
        Source("/ws/worker/Tareas.java", """
            package taller;

            public class Tareas {
                Object servir(String paso) {
                    return switch (paso) {
                        case "enviar" -> holaEnviar(v);
                        case "a", "apuntar" -> Map.of();
                        default -> null;
                    };
                }
                void viejo(TaskExecutionRequested request) {
                    if ("borrar-del-registro".equals(request.stepId())) { }
                }
            }
        """.trimIndent() + "\n"),
        Source("/ws/worker/Worker.kt", "fun serve(step: String) = when (step) {\n    \"enviar\" -> 1\n    else -> 0\n}\n"),
    )

    @Test
    fun targetIsTheTaskReferenceElseTheStepId() {
        assertEquals(Target("greet", 2), ActionImplementations.target("charge", "greet@2"))
        assertEquals(Target("greet"), ActionImplementations.target("charge", "greet"))
        assertEquals(Target("charge"), ActionImplementations.target("charge", null))
    }

    @Test
    fun registeredHandlerThenTheWeakerStringMatches() {
        val found = ActionImplementations.find(sources, Target("enviar"))
        assertEquals(Entry("EnviarSaludo", "TaskHandler · Tareas.java:7", "/ws/app/EnviarSaludo.java:4"), found[0])
        assertEquals(listOf("case \"enviar\"" to true, "\"enviar\" ->" to true), found.drop(1).map { it.kind to it.weak })
    }

    @Test
    fun methodReferencesResolveToTheMethodAndLambdasToTheRegistration() {
        val apuntar = ActionImplementations.find(sources, Target("apuntar"))
        assertEquals(Entry("Registro.apuntar", "TaskHandler · Tareas.java:11", "/ws/app/Registro.java:6"), apuntar[0])
        assertTrue(apuntar.any { it.kind == "case \"apuntar\"" && it.weak })
        assertEquals(listOf(Entry("Tareas.java:16", "TaskRegistration (lambda)", "/ws/app/Tareas.java:16")),
            ActionImplementations.find(sources, Target("limpiar")))
        assertTrue(ActionImplementations.find(sources, Target("limpiar", 1)).isEmpty())
    }

    @Test
    fun generatedContractInterfacesEveryVersionOrThePinnedOne() {
        assertEquals(listOf("GreetHandler" to "implements GreetV1Task", "GreetTwo" to "implements GreetV2Task"),
            ActionImplementations.find(sources, Target("greet")).map { it.label to it.kind })
        assertEquals(listOf("GreetTwo"), ActionImplementations.find(sources, Target("greet", 2)).map { it.label })
        assertEquals(listOf("\"borrar-del-registro\".equals(…)"), ActionImplementations.find(sources, Target("borrar-del-registro")).map { it.kind })
        assertTrue(ActionImplementations.find(sources, Target("nadie")).isEmpty())
    }

    private val definition = """
        id: hola
        steps:
          - { id: start, type: START }
          - id: saludar
            type: TRANSFORM
            set:
              saludo: "Hola, ${'$'}{nombre}."
          - id: cobrar
            type: ACTION
            task: charge@2
            input:
              amount: "${'$'}{booking.total}"
              retries: 3
              urgent: true
            output:
              chargeId: "id"
              chargedAt: "now"
              summary: "{'id': id, 'amount': result.amount}"
          - id: enviar
            type: ACTION
            preconditions: [ { stepId: saludar, expression: "aprobado == true" } ]
    """.trimIndent()

    @Test
    fun fieldsFromTheMappingsElseTheDefinitionsVariables() {
        val parsed = ActionImplementations.parseDefinition(definition)
        val actions = ActionImplementations.actionSteps(parsed)
        assertEquals(listOf("cobrar" to "charge@2", "enviar" to null), actions.map { it.id to it.task })
        val cobrar = ActionImplementations.stepFields(parsed, actions[0].step)
        assertEquals(listOf(Field("amount"), Field("retries", FieldType.INTEGER), Field("urgent", FieldType.BOOLEAN)), cobrar.input)
        assertEquals(listOf("id", "amount"), cobrar.output.map { it.name })
        val enviar = ActionImplementations.stepFields(parsed, actions[1].step)
        assertEquals("definition", enviar.inputFrom)
        assertEquals(listOf("saludo", "nombre", "booking", "chargeId", "chargedAt", "summary", "aprobado"), enviar.input.map { it.name })
        assertTrue(enviar.output.isEmpty())
    }

    private val fields = StepFields(listOf(Field("nombre"), Field("veces", FieldType.INTEGER)), listOf(Field("enviadoA")), "mapping", "mapping")
    private val options = ActionImplementations.CreateOptions(Kind.HANDLER, "taller.hola", "EnviarHandler", "enviar", 1, "enviar", "hola", "Enviar", fields)

    @Test
    fun handlerAndRegistrationDependOnWorkerApiAloneAndStayApart() {
        val handler = ActionImplementations.handlerSource(options)
        assertTrue(handler.contains("public class EnviarHandler implements TaskHandler<EnviarHandler.Input, EnviarHandler.Output>"))
        assertTrue(handler.contains("public record Input(String nombre, Long veces) {}"))
        assertEquals(listOf("io.mateu.workflow.worker.api.TaskContext", "io.mateu.workflow.worker.api.TaskHandler", "org.springframework.stereotype.Component"),
            Regex("(?m)^import ([\\w.]+);").findAll(handler).map { it.groupValues[1] }.toList())
        assertFalse(handler.contains("TaskRegistration"))
        val registration = ActionImplementations.registrationSource(options)
        assertTrue(registration.contains("new TaskRegistration<>(\"enviar\", 1, null, EnviarHandler.Input.class, EnviarHandler.Output.class, handler)"))
        assertFalse(Regex("io\\.mateu\\.workflow\\.(?!worker\\.api)").containsMatchIn(handler + registration))
        assertEquals(listOf("src/main/java/taller/hola/EnviarHandler.java", "src/main/java/taller/hola/EnviarRegistration.java"),
            ActionImplementations.files(options).map { it.path })
    }

    @Test
    fun contractAndTheHandlerOfItsGeneratedInterface() {
        val contract = options.copy(kind = Kind.CONTRACT, group = "saludos", basePackage = "com.acme.tasks")
        assertEquals(listOf("src/main/resources/tasks/enviar.task.yaml", "src/main/java/taller/hola/EnviarHandler.java"),
            ActionImplementations.files(contract).map { it.path })
        val yaml = ActionImplementations.parseDefinition(ActionImplementations.contractYaml(contract))!!
        assertEquals("enviar", yaml["id"]); assertEquals(1, yaml["version"]); assertEquals("saludos", yaml["group"])
        assertEquals(mapOf("nombre" to mapOf("type" to "string"), "veces" to mapOf("type" to "integer")), yaml["input"])
        val handler = ActionImplementations.contractHandlerSource(contract)
        assertTrue(handler.contains("import com.acme.tasks.saludos.EnviarV1Task;"))
        assertTrue(handler.contains("public EnviarV1Output handle(EnviarV1Input input, TaskContext context)"))
        assertFalse(handler.contains("TaskRegistration"))
    }

    @Test
    fun whereItGoes() {
        assertEquals(ActionImplementations.BuildInfo("com.acme", "saludos", true), ActionImplementations.buildInfo(
            "<parent><artifactId>task-module-parent</artifactId></parent><ec.group>saludos</ec.group><ec.basePackage>com.acme</ec.basePackage>"))
        assertFalse(ActionImplementations.buildInfo("<project/>").wired)
        assertEquals("taller.hola", ActionImplementations.defaultPackage(sources.take(3)))
        assertEquals("com.example", ActionImplementations.defaultPackage(emptyList()))
        assertEquals("BorrarDelRegistroHandler", ActionImplementations.defaultClassName("borrar-del-registro"))
        assertEquals(ActionImplementations.Location("file:///a/B.java", 12), ActionImplementations.parseRef("file:///a/B.java:12"))
    }

    /** The workshop's real code, when it is on this machine (read only): EC_WORKSHOP_DEMO_DIR points at it. */
    @Test
    fun theWorkshopDemoAndWorker() {
        val root = System.getenv("EC_WORKSHOP_DEMO_DIR")?.let(::File)
            ?: File(System.getProperty("user.home"), "IdeaProjects/workshop-local-run")
        assumeTrue(File(root, "demo/hola-embebido").isDirectory)
        val files = listOf(File(root, "demo/hola-embebido"), File(root, "worker")).flatMap { dir ->
            dir.walkTopDown().onEnter { it.name !in setOf("target", "build", ".git") }.filter { it.extension in setOf("java", "kt") }
                .map { Source(it.path, it.readText()) }.toList()
        }
        val parsed = ActionImplementations.parseDefinition(File(root, "demo/hola-embebido/src/main/resources/workflows/hola.ec.yaml").readText())
        val found = ActionImplementations.findAll(files, ActionImplementations.actionSteps(parsed))
        fun strong(id: String) = found[id]!!.filter { !it.weak }.map { it.label }
        fun weak(id: String) = found[id]!!.filter { it.weak }.map { it.kind }
        assertEquals(listOf("EnviarSaludo"), strong("enviar"))
        assertEquals(listOf("Registro.apuntar"), strong("apuntar"))
        assertEquals(listOf("Registro.borrar"), strong("borrar-del-registro"))
        assertEquals(listOf("case \"enviar\""), weak("enviar"))
        assertEquals(listOf("case \"apuntar\""), weak("apuntar"))
    }

    // Registrations a @Bean method builds through a factory of the code's own — how the video-series app writes them.
    private val factory = listOf(
        Source("/ws/series/DeepDiveHandlers.java", """
            |package series;
            |
            |@Configuration
            |public class DeepDiveHandlers {
            |
            |    private static <O> TaskRegistration<Map<String, Object>, O> task(String id, Class<O> out,
            |                                                                    TaskHandler<Map<String, Object>, O> handler) {
            |        return new TaskRegistration<>(id, 1, "hotel", (Class) Map.class, out, handler);
            |    }
            |
            |    @Bean
            |    TaskRegistration<Map<String, Object>, Key> encodeKey() {
            |        return task("encode-key", Key.class, (input, context) -> {
            |            return new Key("KEY-" + input.get("room"));
            |        });
            |    }
            |
            |    @Bean
            |    TaskRegistration<Map<String, Object>, Sent> sendKey(Concierge concierge) {
            |        return task("send-key", Sent.class, concierge::send);
            |    }
            |
            |    @Bean
            |    TaskRegistration<Map<String, Object>, Charge> charge() throws Exception {
            |        return Registrations.versioned("charge", 2, new ChargeHandler());
            |    }
            |
            |    void notARegistration() {
            |        log("encode-key", "only a log line");
            |    }
            |}
            |""".trimMargin()),
        Source("/ws/series/Concierge.java", """
            |package series;
            |
            |public class Concierge {
            |    Sent send(Map<String, Object> input, TaskContext context) { return null; }
            |}
            |""".trimMargin()),
        Source("/ws/series/ChargeHandler.java", "package series;\npublic class ChargeHandler implements TaskHandler<Map<String, Object>, Charge> {}\n"),
        Source("/ws/series/Workers.kt", """
            |package series
            |
            |@Bean
            |fun lateCheckout(): TaskRegistration<Map<String, Any>, Answer> = task("free-late-checkout", Answer::class.java) { input, _ ->
            |    Answer("free")
            |}
            |""".trimMargin()),
    )

    @Test
    fun `a registration a Bean builds through a factory - the call with the id, its lambda or its handler resolved`() {
        assertEquals(listOf(Entry("DeepDiveHandlers.java:13", "TaskRegistration via task() (lambda)", "/ws/series/DeepDiveHandlers.java:13")),
            ActionImplementations.find(factory, Target("encode-key")))
        assertEquals(listOf(Entry("Concierge.send", "TaskHandler · DeepDiveHandlers.java:20", "/ws/series/Concierge.java:4")),
            ActionImplementations.find(factory, Target("send-key")))
        assertEquals(listOf("ChargeHandler" to "TaskHandler · DeepDiveHandlers.java:25"),
            ActionImplementations.find(factory, Target("charge")).map { it.label to it.kind })
        assertTrue(ActionImplementations.find(factory, Target("charge", 1)).isEmpty())
        assertEquals(listOf("Workers.kt:4" to "TaskRegistration via task()"),
            ActionImplementations.find(factory, Target("free-late-checkout")).map { it.label to it.kind })
    }
}
