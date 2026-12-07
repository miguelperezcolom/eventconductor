package io.mateu.workflow.e2e.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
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
import io.mateu.workflow.worker.http.HttpPollHandler;
import io.mateu.workflow.worker.http.HttpWorkerAutoConfiguration;
import io.mateu.workflow.worker.http.HttpWorkerProperties;
import io.mateu.workflow.worker.http.SecretResolver;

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
import java.util.concurrent.atomic.AtomicReference;

/**
 * A partner's booking sheet that cannot push — a local HTTP server answering {@code GET /sheet/rows} with the
 * rows it holds, behind a bearer token kept in the credential store — and the real {@code http-poll@1} handler
 * serving the engine's poll tasks, the way the built-in HTTP worker does in the engine's pod.
 */
public final class PollScenario implements AutoCloseable {

    public static final String TOKEN = "partner-sheet-token-do-not-log";

    private final HttpServer server;
    private final AtomicReference<String> rows = new AtomicReference<>("[]");
    public final List<String> requests = new CopyOnWriteArrayList<>();
    public final List<String> authorizations = new CopyOnWriteArrayList<>();
    private final TaskDispatcher dispatcher;

    public PollScenario(WorkflowDefinitionRepository definitions, UpdateStepExecutionUseCase updates) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        // The same rows behind Google Sheets' values.get path, for a poll that names the connector operation.
        server.createContext("/sheet/spreadsheets", exchange -> {
            requests.add(exchange.getRequestURI().getRawPath()
                    + (exchange.getRequestURI().getRawQuery() == null ? "" : "?" + exchange.getRequestURI().getRawQuery()));
            authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            var bytes = ("{\"range\":\"Bookings!A2:C\",\"values\":" + rows.get() + "}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.createContext("/sheet/rows", exchange -> {
            requests.add(exchange.getRequestURI().toString());
            authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            var bytes = ("{\"values\":" + rows.get() + "}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();

        var store = new CredentialService(new InMemoryCredentialRepository(),
                new CredentialCipher(MasterKeyCredentialKeyProvider.of(Base64.getEncoder().encodeToString(new byte[32]))),
                new DefinitionCredentialUsage(definitions), HttpClient.newHttpClient(), Clock.systemUTC());
        store.create(new CredentialService.NewCredential("partner-sheet", "bearer", "The partner's booking sheet",
                List.of("127.0.0.1"), null, Map.of("token", TOKEN)), "ops");

        var properties = new HttpWorkerProperties();
        var sheet = new HttpWorkerProperties.Connection();
        sheet.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/sheet");
        properties.getConnections().put("partner-sheet", sheet);
        var resolver = new StoreCredentialResolver(store);
        var http = new HttpCallHandler(properties, new SecretResolver(name -> null),
                new HostGuard(List.of(), InetAddress::getAllByName), null, () -> resolver);
        var configuration = new HttpWorkerAutoConfiguration();
        io.mateu.workflow.worker.api.TaskRegistration<?, ?> poll =
                configuration.httpPollTaskRegistration(new HttpPollHandler(http), properties);
        var sink = new TaskReplySink() {
            public void running(TaskExecutionRequested task) {
            }

            public void completed(TaskExecutionRequested task, List<Variable> variables) {
                updates.handle(new UpdateStepExecutionCommand(task.taskExecutionId(),
                        variables.stream().map(v -> new io.mateu.workflow.domain.aggregates.Variable(v.name(), v.value())).toList(),
                        "", StepExecutionStatus.COMPLETED));
            }

            public void failed(TaskExecutionRequested task, List<Variable> variables, String reason) {
                updates.handle(new UpdateStepExecutionCommand(task.taskExecutionId(), List.of(), reason,
                        StepExecutionStatus.ERROR));
            }
        };
        dispatcher = new TaskDispatcher(new TaskRegistry(List.of(poll)), sink, Cancellations.NONE, new ObjectMapper(), true);
    }

    /** Serves the poll tasks of trigger {@code triggerId} (the step id a detached poll task carries). */
    public void serve(TestWorker worker, String triggerId) {
        worker.on(triggerId, (request, callback, invocation) -> dispatcher.dispatch(request));
    }

    /** What the sheet holds now: rows of [bookingId, guest, updated]. */
    public void rows(String json) {
        rows.set(json);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
