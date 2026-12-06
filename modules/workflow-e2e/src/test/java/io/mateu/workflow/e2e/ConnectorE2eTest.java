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
    static final ObjectMapper JSON = new ObjectMapper();

    @Autowired WorkflowDefinitionRepository definitions;
    @Autowired ConnectorRegistry connectors;

    HttpServer server;
    final List<String> authorizations = new CopyOnWriteArrayList<>();
    final List<Map<?, ?>> bodies = new CopyOnWriteArrayList<>();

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
}
