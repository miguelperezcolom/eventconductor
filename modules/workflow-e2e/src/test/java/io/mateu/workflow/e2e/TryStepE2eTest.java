package io.mateu.workflow.e2e;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.services.WorkflowDefinitionValidator;
import io.mateu.workflow.application.trystep.TryStepService;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.infra.config.EventDestinationsProperties;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.infra.in.rest.TryStepController;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.CallerResolver;
import io.mateu.workflow.trial.TaskTrialRunner;
import io.mateu.workflow.worker.api.RegistryTaskTrialRunner;
import io.mateu.workflow.worker.api.TaskRegistry;
import io.mateu.workflow.worker.http.HostGuard;
import io.mateu.workflow.worker.http.HttpCallHandler;
import io.mateu.workflow.worker.http.HttpWorkerAutoConfiguration;
import io.mateu.workflow.worker.http.HttpWorkerProperties;
import io.mateu.workflow.worker.http.SecretResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Try a step, end to end over HTTP: an HTTP_CALL of a definition that was never imported runs through the real
 * {@code http-call} handler against a local server — the request goes out with its credential, the answer comes
 * back with the response, the mapped variables and the duration, and the credential appears nowhere in it.
 * No process, no step execution is left behind; the worker's host guard applies to a try as to a process; and
 * the engine's own bean is off until {@code workflow.try.enabled}.
 */
class TryStepE2eTest extends AbstractE2eTest {

    static final String TOKEN = "pms-very-secret-token";
    static final ObjectMapper JSON = new ObjectMapper();

    @Autowired WorkflowDefinitionValidator validator;
    @Autowired TryStepService engineTryStepService;
    @Autowired StepExecutionRepository stepExecutions;
    @Autowired org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.out.WorkflowDefinitionExpander> expanders;

    HttpServer server;
    final List<String> authorizations = new CopyOnWriteArrayList<>();
    MockMvc mvc;

    String definition() {
        return """
                id: guest-care-try
                name: Look a booking up for a guest
                version: 1
                steps:
                  - { id: start, type: START, name: Start }
                  - id: lookup
                    type: HTTP_CALL
                    name: Look the booking up
                    preconditionStepId: start
                    http:
                      connection: pms
                      method: GET
                      path: "/bookings/${bookingId}"
                      auth: { type: bearer, token: "${secret:PMS_TOKEN}" }
                      output:
                        roomType: body.roomType
                        nights: body.nights
                  - id: direct
                    type: HTTP_CALL
                    name: Call the PMS without a connection
                    preconditionStepId: lookup
                    http:
                      method: GET
                      url: "http://127.0.0.1:%d/bookings/${bookingId}"
                  - id: rates
                    type: HTTP_CALL
                    name: Read the partner's rates (a connector operation)
                    preconditionStepId: direct
                    http:
                      operation: google-sheets/values.get
                      connection: pms
                      auth: { type: bearer, token: "${secret:PMS_TOKEN}" }
                      input: { spreadsheetId: partner-rates, range: "Rates!A2:C" }
                      output: { rows: values }
                  - { id: end, type: END, name: End, preconditionStepId: rates }
                triggers:
                  - id: arrivals
                    poll:
                      every: PT5M
                      http:
                        connection: pms
                        path: /arrivals
                        query: { since: "${cursor}" }
                        auth: { type: bearer, token: "${secret:PMS_TOKEN}" }
                      itemId: "${item.bookingId}"
                      cursor: "${max(map(items, i -> i.arrival))}"
                """.formatted(server.getAddress().getPort());
    }

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/pms/bookings/B-42", exchange -> {
            authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            var bytes = "{\"roomType\":\"suite\",\"nights\":3}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.createContext("/pms/arrivals", exchange -> {
            authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            var bytes = ("[{\"bookingId\":\"B-7\",\"arrival\":\"2026-12-10\"},"
                    + "{\"bookingId\":\"B-8\",\"arrival\":\"2026-12-11\"}]").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.createContext("/pms/spreadsheets", exchange -> {
            authorizations.add(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            var bytes = "{\"range\":\"Rates!A2:C\",\"values\":[[\"suite\",\"240\"]]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();

        var properties = new HttpWorkerProperties();
        var pms = new HttpWorkerProperties.Connection();
        pms.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/pms");
        properties.getConnections().put("pms", pms);
        var handler = new HttpCallHandler(properties, new SecretResolver(name -> "PMS_TOKEN".equals(name) ? TOKEN : null),
                new HostGuard(List.of(), InetAddress::getAllByName), null);
        io.mateu.workflow.worker.api.TaskRegistration<?, ?> registration =
                new HttpWorkerAutoConfiguration().httpCallTaskRegistration(handler, properties);
        io.mateu.workflow.worker.api.TaskRegistration<?, ?> poll = new HttpWorkerAutoConfiguration()
                .httpPollTaskRegistration(new io.mateu.workflow.worker.http.HttpPollHandler(handler), properties);
        TaskTrialRunner runner = new RegistryTaskTrialRunner(new TaskRegistry(List.of(registration, poll)));

        // The engine's own expanders (integration-connectors is on this classpath): operations are tried expanded.
        var service = new TryStepService(validator, () -> List.of(runner), () -> expanders.orderedStream().toList(),
                new EventDestinationsProperties(), false, true, List.of("ADMIN"), false, 30, Clock.systemUTC());
        var api = new MessageApiProperties();
        api.setApiKey("try-key");
        var beans = new StaticListableBeanFactory();
        beans.addBean("caller", (CallerResolver) () -> new AuthorizationContext("ana", List.of(), List.of("ADMIN")));
        mvc = MockMvcBuilders.standaloneSetup(new TryStepController(service, api,
                beans.getBeanProvider(CallerResolver.class))).build();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    JsonNode post(String stepId, String mode, int expectedStatus) throws Exception {
        var body = JSON.writeValueAsString(Map.of("definition", definition(), "stepId", stepId,
                "variables", Map.of("bookingId", "B-42"), "mode", mode));
        var response = mvc.perform(MockMvcRequestBuilders.post("/workflow/api/try/step").header("X-Api-Key", "try-key")
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(expectedStatus);
        return JSON.readTree(response.getContentAsString(StandardCharsets.UTF_8));
    }

    @Test
    void executesAnHttpCallAndAnswersTheMappedResponseWithoutAProcess() throws Exception {
        var processesBefore = processRepository.findAll().size();
        var stepsBefore = stepExecutions.findAll().size();

        var result = post("lookup", "execute", 200);

        assertThat(result.path("outcome").asText()).isEqualTo("COMPLETED");
        assertThat(result.path("variables").path("roomType").asText()).isEqualTo("suite");
        assertThat(result.path("variables").path("nights").asText()).isEqualTo("3");
        assertThat(result.path("response").path("status").asInt()).isEqualTo(200);
        assertThat(result.path("response").path("body").path("roomType").asText()).isEqualTo("suite");
        assertThat(result.path("request").path("url").asText()).endsWith("/pms/bookings/B-42");
        assertThat(result.path("request").path("headers").path("Authorization").asText()).isEqualTo("••••");
        assertThat(result.path("durationMs").isNumber()).isTrue();
        // The credential went out — and nowhere else.
        assertThat(authorizations).containsExactly("Bearer " + TOKEN);
        assertThat(result.toString()).doesNotContain(TOKEN);

        assertThat(processRepository.findAll()).hasSize(processesBefore);
        assertThat(stepExecutions.findAll()).hasSize(stepsBefore);
    }

    @Test
    void rendersWithoutCallingAnything() throws Exception {
        var result = post("lookup", "render", 200);

        assertThat(result.path("outcome").asText()).isEqualTo("RENDERED");
        assertThat(result.path("rendered").path("path").asText()).isEqualTo("/bookings/B-42");
        assertThat(result.path("rendered").path("auth").path("token").asText()).isEqualTo("${secret:PMS_TOKEN}");
        assertThat(authorizations).isEmpty();
    }

    @Test
    void theWorkersHostGuardAppliesToATry() throws Exception {
        var result = post("direct", "execute", 200);

        assertThat(result.path("outcome").asText()).isEqualTo("FAILED");
        assertThat(result.path("error").asText()).contains("HTTP_FORBIDDEN_HOST");
        assertThat(authorizations).isEmpty();
    }

    @Test
    void aStepThatNamesAConnectorOperationIsTriedAsThePlainRequestItExpandsInto() throws Exception {
        var rendered = post("rates", "render", 200);
        assertThat(rendered.path("outcome").asText()).isEqualTo("RENDERED");
        assertThat(rendered.path("rendered").path("operation").asText()).isEqualTo("google-sheets@1/values.get");
        assertThat(rendered.path("rendered").path("path").asText())
                .isEqualTo("/spreadsheets/partner-rates/values/Rates%21A2%3AC");

        var executed = post("rates", "execute", 200);
        assertThat(executed.path("outcome").asText()).isEqualTo("COMPLETED");
        assertThat(executed.path("variables").path("rows").get(0).get(0).asText()).isEqualTo("suite");
        assertThat(executed.toString()).doesNotContain(TOKEN);
    }

    @Test
    void aPollingTriggersCallIsRenderedAndExecutedWithoutStartingAnything() throws Exception {
        var processesBefore = processRepository.findAll().size();

        var rendered = postPoll("render", "2026-12-09");
        assertThat(rendered.path("outcome").asText()).isEqualTo("RENDERED");
        assertThat(rendered.path("stepType").asText()).isEqualTo("POLL");
        assertThat(rendered.path("rendered").path("request").path("query").path("since").asText()).isEqualTo("2026-12-09");
        assertThat(rendered.path("rendered").path("itemId").asText()).isEqualTo("${item.bookingId}");
        assertThat(authorizations).isEmpty();

        var executed = postPoll("execute", "2026-12-09");
        assertThat(executed.path("outcome").asText()).isEqualTo("COMPLETED");
        var result = executed.path("variables").path("__pollResult");
        assertThat(result.path("items")).hasSize(2);
        assertThat(result.path("items").get(0).path("id").asText()).isEqualTo("B-7");
        assertThat(result.path("cursor").asText()).isEqualTo("2026-12-11");
        assertThat(authorizations).containsExactly("Bearer " + TOKEN);
        assertThat(executed.toString()).doesNotContain(TOKEN);
        assertThat(processRepository.findAll()).hasSize(processesBefore);
    }

    JsonNode postPoll(String mode, String cursor) throws Exception {
        var body = JSON.writeValueAsString(Map.of("definition", definition(), "triggerId", "arrivals",
                "cursor", cursor, "mode", mode));
        var response = mvc.perform(MockMvcRequestBuilders.post("/workflow/api/try/poll").header("X-Api-Key", "try-key")
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn().getResponse();
        assertThat(response.getStatus()).isEqualTo(200);
        return JSON.readTree(response.getContentAsString(StandardCharsets.UTF_8));
    }

    @Test
    void theEnginesOwnServiceIsOffByDefault() {
        assertThat(engineTryStepService.enabled()).isFalse();
    }
}
