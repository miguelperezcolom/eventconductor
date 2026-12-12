package io.mateu.workflow.codegen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.codegen.GeneratedProject.GeneratedProjectFile;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The worker projects per target. Each generated project is built and tested for real by the examples under
 * examples/workers (CI: example-workers.yml); here, what each target contains and which files are starters.
 */
class WorkerGeneratorTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final JsonNode ROOMS = read("""
            {"id": "hold-room", "version": 2, "group": "rooms", "topic": "rooms-queue",
             "description": "Hold a room",
             "input": {"roomType": {"type": "string", "required": true}, "check-in": {"type": "date", "required": true},
                       "guests": {"type": "integer"}, "extras": {"type": "array", "items": {"type": "string"}}},
             "output": {"reference": {"type": "string"}, "total": {"type": "number"}},
             "errors": [{"code": "NO_ROOM", "description": "full"}]}""");

    private static JsonNode read(String json) {
        try {
            return JSON.readTree(json);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static Map<String, GeneratedProjectFile> generate(WorkerTarget target) {
        return new WorkerGenerator().generate(WorkerSpec.of(target, ROOMS)).files().stream()
                .collect(Collectors.toMap(GeneratedProjectFile::path, f -> f));
    }

    @ParameterizedTest
    @EnumSource(WorkerTarget.class)
    void every_target_has_a_readme_a_contract_copy_and_a_starter_handler_and_test(WorkerTarget target) {
        var files = generate(target);

        assertThat(files.keySet()).anyMatch(p -> p.endsWith("README.md"));
        assertThat(files.keySet()).anyMatch(p -> p.endsWith("hold-room.ectask.yaml"));
        assertThat(files.values()).filteredOn(GeneratedProjectFile::starter)
                .extracting(GeneratedProjectFile::path)
                .anyMatch(p -> p.contains("andler"))
                .anyMatch(p -> p.contains("test") || p.contains("Test"));
        assertThat(files.get("README.md").starter()).isFalse();
    }

    @ParameterizedTest
    @EnumSource(WorkerTarget.class)
    void generation_is_deterministic(WorkerTarget target) {
        assertThat(new WorkerGenerator().generate(WorkerSpec.of(target, ROOMS)))
                .isEqualTo(new WorkerGenerator().generate(WorkerSpec.of(target, ROOMS)));
    }

    @Test
    void plain_java_gets_typed_records_an_interface_with_its_errors_and_the_http_runtime() {
        var files = generate(WorkerTarget.JAVA_HTTP);
        var gen = "src/main/java/com/example/rooms/generated/";

        assertThat(files.get(gen + "HoldRoomV2Input.java").content())
                .contains("java.lang.String roomType", "@com.fasterxml.jackson.annotation.JsonProperty(\"check-in\") java.time.LocalDate checkIn",
                        "java.lang.Long guests", "java.util.List<java.lang.String> extras");
        assertThat(files.get(gen + "HoldRoomV2Task.java").content())
                .contains("String TOPIC = \"rooms-queue\";", "int VERSION = 2;", "HoldRoomV2Output handle(HoldRoomV2Input input)",
                        "final class NoRoom extends TaskFailure");
        assertThat(files.get(gen + "HoldRoomV2Binding.java").content())
                .contains("RAW = Set.of(\"roomType\", \"check-in\")", "REQUIRED = Set.of(\"roomType\", \"check-in\")");
        assertThat(files).containsKeys(gen + "EventConductorHttpWorker.java", gen + "HoldRoomWorkerMain.java",
                "src/main/java/com/example/rooms/HoldRoomHandler.java");
        assertThat(files.get("pom.xml").starter()).isTrue();
        assertThat(files.get("README.md").content()).contains("workflow.workers.http.topics=rooms-queue");
    }

    @Test
    void quarkus_and_micronaut_wire_the_bean_with_a_startup_hook() {
        assertThat(generate(WorkerTarget.QUARKUS).get("src/main/java/com/example/rooms/generated/HoldRoomWorkerStartup.java").content())
                .contains("@ApplicationScoped", "@Observes StartupEvent", "@Inject", "HoldRoomV2Task handler");
        assertThat(generate(WorkerTarget.QUARKUS).get("src/main/java/com/example/rooms/HoldRoomHandler.java").content())
                .contains("@ApplicationScoped");
        assertThat(generate(WorkerTarget.MICRONAUT).get("src/main/java/com/example/rooms/generated/HoldRoomWorkerStartup.java").content())
                .contains("@Singleton", "ApplicationEventListener<StartupEvent>", "eventconductor.worker.enabled");
    }

    @Test
    void kafka_gets_the_raw_protocol_runtime_and_a_mock_broker_test() {
        var files = generate(WorkerTarget.JAVA_KAFKA);

        assertThat(files.get("src/main/java/com/example/rooms/generated/EventConductorKafkaWorker.java").content())
                .contains("task-execution-requested", "task-status-changed", "ReplyNotAcceptedException", "commitSync");
        assertThat(files.get("pom.xml").content()).contains("kafka-clients");
        assertThat(files.get("src/test/java/com/example/rooms/HoldRoomHandlerTest.java").content()).contains("MockConsumer", "MockProducer");
    }

    @Test
    void embedded_registers_the_handler_through_service_loader() {
        var files = generate(WorkerTarget.JAVA_EMBEDDED);

        assertThat(files.get("src/main/resources/META-INF/services/io.mateu.workflow.worker.api.TaskRegistrationProvider").content())
                .isEqualTo("com.example.rooms.generated.HoldRoomTaskProvider\n");
        assertThat(files.get("src/main/java/com/example/rooms/generated/HoldRoomTaskProvider.java").content())
                .contains("new TaskRegistration<>(\"hold-room\", 2, \"rooms-queue\"", "new com.example.rooms.HoldRoomHandler()");
        assertThat(files.get("pom.xml").content()).contains("<artifactId>worker-api</artifactId>").doesNotContain("spring");
    }

    @Test
    void spring_targets_reuse_the_task_project_and_add_the_handler_and_the_test_kit() {
        var module = generate(WorkerTarget.SPRING_MODULE);
        assertThat(module.get("pom.xml").content()).contains("task-module-parent", "<artifactId>workflow-test</artifactId>",
                "<artifactId>worker-embedded</artifactId>");
        assertThat(module.get("src/main/java/com/example/rooms/impl/HoldRoomHandler.java").content())
                .contains("@Component", "import com.example.rooms.rooms.HoldRoomV2Task;", "TaskContext context");
        assertThat(module).containsKey("src/main/resources/tasks/hold-room.ectask.yaml");
        assertThat(generate(WorkerTarget.SPRING_SERVICE).get("pom.xml").content()).contains("task-service-parent");
    }

    @Test
    void python_gets_dataclasses_typed_errors_and_the_sdk_wiring() {
        var files = generate(WorkerTarget.PYTHON);

        assertThat(files.get("hold_room/contract.py").content())
                .contains("class Input:", "room_type: str  # 'roomType'", "check_in: date  # 'check-in'",
                        "guests: Optional[int] = None", "extras: Optional[List[str]] = None",
                        "class NoRoom(TaskError):", "TOPIC = \"rooms-queue\"");
        assertThat(files.get("hold_room/worker.py").content()).contains("from eventconductor_worker import Worker",
                "worker.handle(topic or os.environ.get(\"EC_TOPIC\") or contract.TOPIC, serve)");
        assertThat(files.get("pyproject.toml").content()).contains("\"eventconductor-worker>=0.1\"");
        assertThat(files.get("hold_room/handler.py").starter()).isTrue();
    }

    @Test
    void typescript_gets_interfaces_typed_errors_and_the_client_wiring() {
        var files = generate(WorkerTarget.TYPESCRIPT);

        assertThat(files.get("src/contract.ts").content())
                .contains("export interface Input {", "  roomType: string;", "  \"check-in\": string;", "  guests?: number;",
                        "  extras?: string[];", "export class NoRoom extends TaskError {", "export const TOPIC = \"rooms-queue\";");
        assertThat(files.get("src/worker.ts").content()).contains("import { handle } from \"./handler.ts\";");
        assertThat(files.get("package.json").content()).contains("\"eventconductor-worker\": \"^0.1.0\"", "\"type\": \"module\"");
    }

    @Test
    void target_ids_round_trip_and_unknown_ones_are_refused() {
        for (var target : WorkerTarget.values()) {
            assertThat(WorkerTarget.of(target.id())).isEqualTo(target);
        }
        assertThat(WorkerTarget.of("JAVA_HTTP")).isEqualTo(WorkerTarget.JAVA_HTTP);
        assertThatThrownBy(() -> WorkerTarget.of("cobol")).hasMessageContaining("java-http");
        assertThat(WorkerTarget.PYTHON.usesHttpWorkerApi()).isTrue();
        assertThat(WorkerTarget.JAVA_KAFKA.usesHttpWorkerApi()).isFalse();
    }

    @Test
    void a_contract_without_source_is_written_as_yaml() {
        assertThat(ContractYaml.write(ROOMS)).isEqualTo("""
                id: hold-room
                version: 2
                group: rooms
                topic: rooms-queue
                description: Hold a room
                input:
                  roomType:
                    type: string
                    required: true
                  check-in:
                    type: date
                    required: true
                  guests:
                    type: integer
                  extras:
                    type: array
                    items:
                      type: string
                output:
                  reference:
                    type: string
                  total:
                    type: number
                errors:
                  - code: NO_ROOM
                    description: full
                """);
    }
}
