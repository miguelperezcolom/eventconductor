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
 * A connector of the bundled pack ({@code modules/connectors}), on the classpath as a jar would be, runs end to end:
 * {@code stripe/paymentIntents.create} is expanded on import, its form body rendered with {@code formEncode} from the
 * step's inputs (nested metadata in brackets, inputs not given left out), sent with the stored key and the step
 * execution's {@code Idempotency-Key} to a local server standing in for Stripe, its outputs mapped by name — and
 * Stripe's 402 for a declined card becomes the connector's named error {@code card_declined}.
 */
class ConnectorPackE2eTest extends AbstractE2eTest {

    static final String TOKEN = "rk_test_hotel-secret";
    static final ObjectMapper JSON = new ObjectMapper();

    @Autowired WorkflowDefinitionRepository definitions;
    @Autowired ConnectorRegistry connectors;

    HttpServer server;
    final List<String> authorizations = new CopyOnWriteArrayList<>();
    final List<String> contentTypes = new CopyOnWriteArrayList<>();
    final List<String> idempotencyKeys = new CopyOnWriteArrayList<>();
    final List<String> bodies = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v1/payment_intents", exchange -> {
            authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            contentTypes.add(String.valueOf(exchange.getRequestHeaders().getFirst("Content-Type")));
            idempotencyKeys.add(String.valueOf(exchange.getRequestHeaders().getFirst("Idempotency-Key")));
            var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(body);
            // Stripe answers a declined card with 402 and { error: { type: card_error, code: card_declined } }.
            var declined = body.contains("payment_method=pm_card_chargeDeclined");
            var answer = declined
                    ? "{\"error\":{\"type\":\"card_error\",\"code\":\"card_declined\",\"decline_code\":\"insufficient_funds\"}}"
                    : "{\"id\":\"pi_3Hold\",\"object\":\"payment_intent\",\"status\":\"requires_capture\",\"amount\":20000}";
            var bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(declined ? 402 : 200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();

        var store = new CredentialService(new InMemoryCredentialRepository(),
                new CredentialCipher(MasterKeyCredentialKeyProvider.of(Base64.getEncoder().encodeToString(new byte[32]))),
                new DefinitionCredentialUsage(definitions), HttpClient.newHttpClient(), Clock.systemUTC());
        store.create(new CredentialService.NewCredential("stripe-hotel", "bearer", "Hotel restricted key", List.of("127.0.0.1"),
                null, Map.of("token", TOKEN)), "ops");

        var properties = new HttpWorkerProperties();
        var stripe = new HttpWorkerProperties.Connection();
        stripe.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
        properties.getConnections().put("stripe-local", stripe);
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
        worker.on("hold", (request, callback, invocation) -> dispatcher.dispatch(request));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void theWholePackIsLoadedFromTheClasspath() {
        assertThat(connectors.latest()).extracting(io.mateu.workflow.integration.connectors.Connector::id)
                .contains("slack", "microsoft-teams", "google-sheets", "gmail", "jira", "github", "stripe");
        assertThat(connectors.failures()).isEmpty();
        var http = definitions.findById("http-connector-stripe").orElseThrow().steps().stream()
                .filter(step -> "hold".equals(step.id())).findFirst().orElseThrow().http();
        assertThat(http.operation()).isEqualTo("stripe@1/paymentIntents.create");
        assertThat(http.operationTitle()).isEqualTo("Stripe · Charge or hold a card");
        assertThat(http.path()).isEqualTo("/payment_intents");
    }

    @Test
    void aHoldIsSentFormEncodedWithTheStoredKeyAndAnIdempotencyKey() {
        createProcess("http-connector-stripe", "st-1", new Variable("bookingId", "B-7"),
                new Variable("depositCents", "20000"), new Variable("customerId", "cus_Ana"),
                new Variable("paymentMethodId", "pm_card_visa"));

        var process = process("st-1");
        assertThat(process.getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(authorizations).containsExactly("Bearer " + TOKEN);
        assertThat(contentTypes).containsExactly("application/x-www-form-urlencoded");
        assertThat(idempotencyKeys).hasSize(1).allMatch(key -> !key.isBlank() && !"null".equals(key));
        assertThat(bodies).hasSize(1);
        assertThat(List.of(bodies.getFirst().split("&"))).containsExactlyInAnyOrder(
                "amount=20000", "currency=eur", "customer=cus_Ana", "payment_method=pm_card_visa", "confirm=true",
                "off_session=true", "capture_method=manual", "description=Incidentals%20deposit%2C%20booking%20B-7",
                "metadata%5BbookingId%5D=B-7");
        assertThat(process.getVariables()).extracting("name", "value").contains(
                org.assertj.core.groups.Tuple.tuple("depositIntentId", "pi_3Hold"),
                org.assertj.core.groups.Tuple.tuple("depositStatus", "requires_capture"));
        assertThat(process.getVariables().toString()).doesNotContain(TOKEN);
        assertThat(logsOf("st-1")).noneMatch(line -> line.contains(TOKEN));
    }

    @Test
    void aDeclinedCardIsTheConnectorsNamedErrorAndIsNotRetried() {
        createProcess("http-connector-stripe", "st-2", new Variable("bookingId", "B-8"),
                new Variable("depositCents", "20000"), new Variable("customerId", "cus_Luis"),
                new Variable("paymentMethodId", "pm_card_chargeDeclined"));

        assertThat(step("st-2", "hold").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(errorsOf("st-2")).anyMatch(error -> error.contains("card_declined"));
        assertThat(bodies).hasSize(1);
    }
}
