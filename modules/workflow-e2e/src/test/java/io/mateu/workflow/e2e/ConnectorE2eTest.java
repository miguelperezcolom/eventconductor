package io.mateu.workflow.e2e;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.integration.connectors.ConnectorRegistry;
import io.mateu.workflow.integration.credentials.CredentialCipher;
import io.mateu.workflow.integration.credentials.CredentialService;
import io.mateu.workflow.integration.credentials.DefinitionCredentialUsage;
import io.mateu.workflow.integration.credentials.InMemoryCredentialRepository;
import io.mateu.workflow.integration.credentials.MasterKeyCredentialKeyProvider;
import io.mateu.workflow.integration.credentials.StoreCredentialResolver;
import io.mateu.workflow.worker.api.Cancellations;
import io.mateu.workflow.worker.api.TaskDispatcher;
import io.mateu.workflow.worker.api.TaskRegistry;
import io.mateu.workflow.worker.api.TaskReplySink;
import io.mateu.workflow.worker.http.HostGuard;
import io.mateu.workflow.worker.http.HttpCallHandler;
import io.mateu.workflow.worker.http.HttpWorkerAutoConfiguration;
import io.mateu.workflow.worker.http.HttpWorkerProperties;
import io.mateu.workflow.worker.http.SecretResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An HTTP_CALL that names a connector operation ({@code operation: slack/chat.postMessage}) is expanded on import
 * into the plain request — pinned to {@code slack@1}, titled for the graph — and runs as any HTTP_CALL: against a
 * local server standing in for Slack, with a stored bearer credential, its output mapped by the operation's name
 * and Slack's {@code ok: false} answer turned into the connector's named error.
 */
class ConnectorE2eTest extends AbstractE2eTest {

    static final String TOKEN = "xoxb-frontdesk-secret";
    static final String ACME_TOKEN = "acme-oauth-access-token";
    static final ObjectMapper JSON = new ObjectMapper();

    @Autowired WorkflowDefinitionRepository definitions;
    @Autowired ConnectorRegistry connectors;

    HttpServer server;
    final List<String> authorizations = new CopyOnWriteArrayList<>();
    final List<Map<?, ?>> bodies = new CopyOnWriteArrayList<>();
    final List<String> idempotencyKeys = new CopyOnWriteArrayList<>();
    @Autowired io.mateu.workflow.application.usecases.directoryimport.ImportWorkflowDefinitionsFromDirectoryUseCase directoryImport;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/chat.postMessage", exchange -> {
            authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            var body = JSON.readValue(exchange.getRequestBody(), Map.class);
            bodies.add(body);
            // Slack answers 200 either way; ok: false says it failed.
            var answer = "#closed-wing".equals(body.get("channel"))
                    ? "{\"ok\":false,\"error\":\"channel_not_found\"}"
                    : "{\"ok\":true,\"channel\":\"C0FRONT\",\"ts\":\"1712345678.000100\"}";
            var bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        // The Acme reservations API, for the connector generated from its OpenAPI document.
        server.createContext("/reservations/v2/reservations", exchange -> {
            authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            idempotencyKeys.add(String.valueOf(exchange.getRequestHeaders().getFirst("Idempotency-Key")));
            bodies.add(JSON.readValue(exchange.getRequestBody(), Map.class));
            var bytes = "{\"reservationId\":\"R-981\",\"status\":\"confirmed\",\"propertyId\":\"PMI-1\"}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(201, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();

        var store = new CredentialService(new InMemoryCredentialRepository(),
                new CredentialCipher(MasterKeyCredentialKeyProvider.of(Base64.getEncoder().encodeToString(new byte[32]))),
                new DefinitionCredentialUsage(definitions), HttpClient.newHttpClient(), Clock.systemUTC());
        store.create(new CredentialService.NewCredential("slack-frontdesk", "bearer", "Front desk bot", List.of("127.0.0.1"),
                null, Map.of("token", TOKEN)), "ops");

        var properties = new HttpWorkerProperties();
        var slack = new HttpWorkerProperties.Connection();
        slack.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/api");
        properties.getConnections().put("slack-local", slack);
        var acme = new HttpWorkerProperties.Connection();
        acme.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/reservations/v2");
        properties.getConnections().put("acme-local", acme);
        store.create(new CredentialService.NewCredential("acme-reservations", "bearer", "Acme reservations", List.of("127.0.0.1"),
                null, Map.of("token", ACME_TOKEN)), "ops");
        var resolver = new StoreCredentialResolver(store);
        var handler = new HttpCallHandler(properties, new SecretResolver(name -> null),
                new HostGuard(List.of(), InetAddress::getAllByName), null, () -> resolver);
        var sink = new TaskReplySink() {
            public void running(TaskExecutionRequested task) { }
            public void completed(TaskExecutionRequested task, List<Variable> variables) {
                updateStepExecutionUseCase.handle(new UpdateStepExecutionCommand(task.taskExecutionId(),
                        variables.stream().map(v -> new io.mateu.workflow.domain.aggregates.Variable(v.name(), v.value())).toList(),
                        "", StepExecutionStatus.COMPLETED));
            }
            public void failed(TaskExecutionRequested task, List<Variable> variables, String reason) {
                updateStepExecutionUseCase.handle(new UpdateStepExecutionCommand(task.taskExecutionId(),
                        List.of(), reason, StepExecutionStatus.ERROR));
            }
        };
        io.mateu.workflow.worker.api.TaskRegistration<?, ?> registration =
                new HttpWorkerAutoConfiguration().httpCallTaskRegistration(handler, properties);
        var dispatcher = new TaskDispatcher(new TaskRegistry(List.of(registration)), sink, Cancellations.NONE,
                new ObjectMapper(), true);
        worker.on("notify", (request, callback, invocation) -> dispatcher.dispatch(request));
        worker.on("reserve", (request, callback, invocation) -> dispatcher.dispatch(request));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void theOperationIsExpandedOnImportPinnedAndTitled() {
        assertThat(connectors.findLatest("slack")).isPresent();
        var http = definitions.findById("http-connector-slack").orElseThrow().steps().stream()
                .filter(step -> "notify".equals(step.id())).findFirst().orElseThrow().http();

        assertThat(http.operation()).isEqualTo("slack@1/chat.postMessage");
        assertThat(http.operationTitle()).isEqualTo("Slack · Post a message");
        assertThat(http.method()).isEqualTo("POST");
        assertThat(http.connection()).isEqualTo("slack-local");
        assertThat(http.path()).isEqualTo("/chat.postMessage");
        assertThat(http.output()).containsEntry("messageTs", "body.ts");
        assertThat(http.auth()).isEqualTo(Map.of("credential", "slack-frontdesk", "accepts", List.of("bearer")));
    }

    @Test
    void theExpandedCallPostsWithTheStoredCredentialAndMapsTheOutput() {
        createProcess("http-connector-slack", "cn-1", new Variable("bookingId", "B-1"),
                new Variable("guestName", "Ana Ruiz"), new Variable("channel", "#front-desk"));

        var process = process("cn-1");
        assertThat(process.getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(authorizations).containsExactly("Bearer " + TOKEN);
        // An optional input not given (thread_ts) is left out of the body, not sent as null.
        assertThat(bodies).containsExactly(Map.of("channel", "#front-desk", "text", "New booking B-1 for Ana Ruiz"));
        assertThat(process.getVariables()).extracting("name", "value")
                .contains(org.assertj.core.groups.Tuple.tuple("messageTs", "1712345678.000100"));
        assertThat(process.getVariables().toString()).doesNotContain(TOKEN);
        assertThat(logsOf("cn-1")).noneMatch(line -> line.contains(TOKEN));
    }

    @Test
    void slacksOkFalseBecomesTheConnectorsNamedErrorWithoutRetry() {
        createProcess("http-connector-slack", "cn-2", new Variable("bookingId", "B-2"),
                new Variable("guestName", "Luis Gil"), new Variable("channel", "#closed-wing"));

        assertThat(step("cn-2", "notify").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(errorsOf("cn-2")).anyMatch(error -> error.contains("channel_not_found"));
        assertThat(bodies).hasSize(1);
    }

    @Test
    void aConnectorGeneratedFromAnOpenApiDocumentIsImportedAndRuns(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws IOException {
        // eventconductor:generate-connector / the CLI, then the file loaded as the engine loads connectors.
        var generated = io.mateu.workflow.connectorgen.OpenApiConnectorGenerator.generate(
                new io.mateu.workflow.connectorgen.SpecLoader(io.mateu.workflow.connectorgen.SpecLoader.FetchPolicy.strict())
                        .load("../connector-generator/src/test/resources/openapi/reservations-oauth2.yaml"),
                io.mateu.workflow.connectorgen.GenerationOptions.defaults().withId("acme-reservations")
                        .withOperations(java.util.Set.of("createReservation", "getReservation")));
        connectors.register(io.mateu.workflow.integration.connectors.ConnectorParser.parse(generated.text(), generated.fileName()));

        java.nio.file.Files.writeString(dir.resolve("reserve-room.ec.yaml"), """
                id: reserve-room-generated-connector
                name: Reserve the room through the connector generated from the reservations API
                version: 1
                steps:
                  - id: start
                    type: START
                    name: Start
                  - id: reserve
                    type: HTTP_CALL
                    name: Reserve the room
                    preconditionStepId: start
                    http:
                      operation: acme-reservations/createReservation
                      connection: acme-local
                      auth: { credential: acme-reservations }
                      input:
                        idempotencyKey: "${bookingId}"
                        propertyId: "${hotelId}"
                        guest: { name: "${guestName}", email: "${guestEmail}" }
                        arrival: "${arrival}"
                        departure: "${departure}"
                      output:
                        reservationId: reservationId
                        reservationStatus: status
                  - id: end
                    type: END
                    name: End
                    preconditionStepId: reserve
                """);
        var result = directoryImport.handle(List.of(dir.toString()));
        assertThat(result.errors()).isEmpty();
        assertThat(result.imported()).isNotEmpty();
        var http = definitions.findById("reserve-room-generated-connector").orElseThrow().steps().stream()
                .filter(step -> "reserve".equals(step.id())).findFirst().orElseThrow().http();
        assertThat(http.operation()).isEqualTo("acme-reservations@1/createReservation");
        assertThat(http.operationTitle()).isEqualTo("Acme Hotels Reservations API · Create a reservation");

        createProcess("reserve-room-generated-connector", "gen-1", new Variable("bookingId", "B-77"),
                new Variable("hotelId", "PMI-1"), new Variable("guestName", "Ana Ruiz"),
                new Variable("guestEmail", "ana@example.com"), new Variable("arrival", "2027-03-01"),
                new Variable("departure", "2027-03-04"));

        var process = process("gen-1");
        assertThat(process.getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(authorizations).containsExactly("Bearer " + ACME_TOKEN);
        assertThat(idempotencyKeys).containsExactly("B-77");
        assertThat(bodies).containsExactly(Map.of("propertyId", "PMI-1", "arrival", "2027-03-01",
                "departure", "2027-03-04", "guest", Map.of("name", "Ana Ruiz", "email", "ana@example.com")));
        assertThat(process.getVariables()).extracting("name", "value")
                .contains(org.assertj.core.groups.Tuple.tuple("reservationId", "R-981"),
                        org.assertj.core.groups.Tuple.tuple("reservationStatus", "confirmed"));
        assertThat(process.getVariables().toString()).doesNotContain(ACME_TOKEN);
    }

    @Test
    void anOpenApiOperationNextToTheDefinitionIsExpandedOnImportAndRuns(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws IOException {
        // No connector at all: the step names the document (relative to its file) and the operationId.
        java.nio.file.Files.createDirectories(dir.resolve("specs"));
        java.nio.file.Files.copy(java.nio.file.Path.of("../connector-generator/src/test/resources/openapi/reservations-oauth2.yaml"),
                dir.resolve("specs/reservations.yaml"));
        java.nio.file.Files.writeString(dir.resolve("reserve-room.ec.yaml"), """
                id: reserve-room-openapi
                name: Reserve the room through the reservations API's OpenAPI document
                version: 1
                steps:
                  - id: start
                    type: START
                    name: Start
                  - id: reserve
                    type: HTTP_CALL
                    name: Reserve the room
                    preconditionStepId: start
                    http:
                      openapi: specs/reservations.yaml
                      operationId: createReservation
                      connection: acme-local
                      auth: { credential: acme-reservations }
                      input:
                        idempotencyKey: "${bookingId}"
                        propertyId: "${hotelId}"
                        guest: { name: "${guestName}", email: "${guestEmail}" }
                        arrival: "${arrival}"
                        departure: "${departure}"
                      output:
                        reservationId: reservationId
                        reservationStatus: body.status
                  - id: end
                    type: END
                    name: End
                    preconditionStepId: reserve
                """);
        var result = directoryImport.handle(List.of(dir.toString()));
        assertThat(result.errors()).isEmpty();
        var http = definitions.findById("reserve-room-openapi").orElseThrow().steps().stream()
                .filter(step -> "reserve".equals(step.id())).findFirst().orElseThrow().http();
        assertThat(http.openapi()).isEqualTo("specs/reservations.yaml");
        assertThat(http.operationId()).isEqualTo("createReservation");
        assertThat(http.openapiSha256()).hasSize(64);
        assertThat(http.method()).isEqualTo("POST");
        assertThat(http.connection()).isEqualTo("acme-local");

        // Importing the same files again is not a new version.
        var version = definitions.findById("reserve-room-openapi").orElseThrow().version();
        assertThat(directoryImport.handle(List.of(dir.toString())).errors()).isEmpty();
        assertThat(definitions.findById("reserve-room-openapi").orElseThrow().version()).isEqualTo(version);

        createProcess("reserve-room-openapi", "oa-1", new Variable("bookingId", "B-78"),
                new Variable("hotelId", "PMI-1"), new Variable("guestName", "Ana Ruiz"),
                new Variable("guestEmail", "ana@example.com"), new Variable("arrival", "2027-03-01"),
                new Variable("departure", "2027-03-04"));

        var process = process("oa-1");
        assertThat(process.getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(authorizations).containsExactly("Bearer " + ACME_TOKEN);
        assertThat(idempotencyKeys).containsExactly("B-78");
        assertThat(process.getVariables()).extracting("name", "value")
                .contains(org.assertj.core.groups.Tuple.tuple("reservationId", "R-981"),
                        org.assertj.core.groups.Tuple.tuple("reservationStatus", "confirmed"));
    }
}
