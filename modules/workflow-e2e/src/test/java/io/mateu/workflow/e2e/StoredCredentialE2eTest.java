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
import io.mateu.workflow.integration.credentials.CredentialCipher;
import io.mateu.workflow.integration.credentials.CredentialException;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * An HTTP_CALL that names a stored credential ({@code auth: { credential: chat-bot }}): the store opens it for
 * the http-call task, the request carries it, and it appears nowhere in the process — not in its variables,
 * not in its log. Disabling it fails the step without a retry; deleting it is refused while a definition names it.
 */
class StoredCredentialE2eTest extends AbstractE2eTest {

    static final String TOKEN = "xoxb-very-secret-token";

    @Autowired WorkflowDefinitionRepository definitions;

    HttpServer server;
    final List<String> authorizations = new CopyOnWriteArrayList<>();
    CredentialService store;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/chat/messages", exchange -> {
            authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            var bytes = "{\"id\":\"m-1\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();

        store = new CredentialService(new InMemoryCredentialRepository(),
                new CredentialCipher(MasterKeyCredentialKeyProvider.of(Base64.getEncoder().encodeToString(new byte[32]))),
                new DefinitionCredentialUsage(definitions), HttpClient.newHttpClient(), Clock.systemUTC());
        store.create(new CredentialService.NewCredential("chat-bot", "bearer", "The chat bot", List.of("127.0.0.1"),
                null, Map.of("token", TOKEN)), "ops");

        var properties = new HttpWorkerProperties();
        var chat = new HttpWorkerProperties.Connection();
        chat.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/chat");
        properties.getConnections().put("chat", chat);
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
        worker.on("post", (request, callback, invocation) -> dispatcher.dispatch(request));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void theStoredCredentialIsSentAndLeavesNoTraceInTheProcess() {
        createProcess("http-stored-credential", "sc-1", new Variable("bookingId", "B-1"));

        var process = process("sc-1");
        assertThat(process.getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(authorizations).containsExactly("Bearer " + TOKEN);
        assertThat(process.getVariables()).extracting("name", "value")
                .contains(org.assertj.core.groups.Tuple.tuple("messageId", "m-1"));
        assertThat(process.getVariables().toString()).doesNotContain(TOKEN);
        assertThat(logsOf("sc-1")).noneMatch(line -> line.contains(TOKEN));
        assertThat(store.get("chat-bot").lastUsedAt()).isNotNull();
    }

    @Test
    void aDisabledCredentialFailsTheStepWithoutCallingAndCannotBeDeletedWhileNamed() {
        store.disable("chat-bot", "token leaked", "ops");

        createProcess("http-stored-credential", "sc-2", new Variable("bookingId", "B-2"));

        assertThat(authorizations).isEmpty();
        assertThat(step("sc-2", "post").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(errorsOf("sc-2")).anyMatch(error -> error.contains("HTTP_CREDENTIAL") && error.contains("token leaked"));

        assertThatThrownBy(() -> store.delete("chat-bot", "ops")).isInstanceOf(CredentialException.Conflict.class)
                .hasMessageContaining("http-stored-credential");
    }
}
