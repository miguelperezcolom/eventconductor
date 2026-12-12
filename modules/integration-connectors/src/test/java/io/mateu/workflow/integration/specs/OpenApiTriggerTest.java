package io.mateu.workflow.integration.specs;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.sync.Invocation;
import io.mateu.workflow.application.sync.SyncInvocationService;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessReply;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.CallerResolver;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.ProblemDetail;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.IOException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Triggers that name an OpenAPI operation: expanded on import into the operation's contract, then served — the
 * request authorized by the operation's security, checked against its parameters and body, and turned into a start.
 */
class OpenApiTriggerTest {

    static final YAMLMapper YAML = new YAMLMapper();
    static final ObjectMapper JSON = new ObjectMapper();

    final OpenApiTriggerExpander expander = new OpenApiTriggerExpander(new SpecResolver(new SpecsProperties(),
            OpenApiTriggerTest.class.getClassLoader()));

    static WorkflowDefinition definition(String triggers, String extra) throws IOException {
        return YAML.readValue("""
                id: bookings
                name: Bookings
                version: 1
                """ + extra + """
                triggers:
                """ + triggers.strip().indent(2) + """
                steps:
                  - id: start
                    type: START
                    name: Start
                  - id: reply
                    type: REPLY
                    name: Booked
                    preconditionStepId: start
                    replyTemplate: { locator: "L-1" }
                """, WorkflowDefinition.class);
    }

    static final String TRIGGER = """
            - id: book
              openapi: bookings-api.yaml
              operationId: createBooking
              variables:
                hotel: "${path.hotel}"
                guest: "${body.guest}"
                nights: "${body.nights}"
                channel: "${headers['x-channel']}"
            """;

    WorkflowDefinition expanded(String triggers, String extra) throws IOException {
        return expander.expand(definition(triggers, extra));
    }

    // ── Import ───────────────────────────────────────────────────────────────────────────────────

    @Test
    void theTriggerGainsTheOperationsContractAndTheDocumentsHash() throws IOException {
        var trigger = expanded(TRIGGER, "").triggers().get(0);
        assertThat(trigger.openapiSha256()).hasSize(64);
        var api = trigger.api();
        assertThat(api).containsEntry("method", "POST").containsEntry("path", "/hotels/{hotel}/bookings");
        assertThat(((List<?>) api.get("parameters")).stream().map(p -> String.valueOf(((Map<?, ?>) p).get("name"))).toList())
                .containsExactly("hotel", "dryRun", "X-Channel");
        assertThat(((Map<?, ?>) api.get("requestBody")).get("required")).isEqualTo(true);
        assertThat(((Map<?, ?>) api.get("response")).get("status")).isEqualTo(201);
        assertThat((List<?>) api.get("security")).hasSize(2);
        assertThat(((Map<?, ?>) api.get("components")).containsKey("schemas")).isTrue();
        // Expanding again changes nothing (an imported definition is not expanded twice).
        var again = expander.expand(expanded(TRIGGER, ""));
        assertThat(again.triggers().get(0)).isEqualTo(trigger);
    }

    @Test
    void anOpenApiTriggerNeedsAnIdAnOperationAndNoEventSource() {
        assertThatThrownBy(() -> expanded("""
                - openapi: bookings-api.yaml
                  operationId: createBooking
                """, "")).hasMessageContaining("needs an id");
        assertThatThrownBy(() -> expanded("""
                - id: book
                  openapi: bookings-api.yaml
                  operationId: createBooking
                  destination: bookings
                  type: com.acme.booking
                """, "")).hasMessageContaining("'destination' cannot be set");
        assertThatThrownBy(() -> expanded("""
                - id: book
                  openapi: bookings-api.yaml
                  operationId: nope
                """, "")).hasMessageContaining("no operation 'nope'");
    }

    @Test
    void aSchemeTheEngineCannotEnforceFailsTheImport() {
        assertThatThrownBy(() -> expanded("""
                - id: legacy
                  openapi: bookings-api.yaml
                  operationId: legacyDigest
                """, "")).hasMessageContaining("'digest'").hasMessageContaining("basic and bearer");
    }

    // ── Serving ──────────────────────────────────────────────────────────────────────────────────

    WorkflowDefinitionRepository definitions = mock(WorkflowDefinitionRepository.class);
    ProcessOperationsService processes = mock(ProcessOperationsService.class);
    SyncInvocationService sync = mock(SyncInvocationService.class);
    CallerResolver callerResolver = mock(CallerResolver.class);
    OpenApiTriggerProperties properties = new OpenApiTriggerProperties();
    OpenApiTriggerController controller;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void serve() {
        ObjectProvider<SyncInvocationService> syncProvider = mock(ObjectProvider.class);
        when(syncProvider.getIfAvailable()).thenReturn(sync);
        ObjectProvider<CallerResolver> callers = mock(ObjectProvider.class);
        when(callers.getIfAvailable()).thenReturn(callerResolver);
        properties.setEnabled(true);
        properties.setApiKeys(Map.of("front-desk", "{sha256}" + OpenApiTriggerController.sha256Hex("s3cret")));
        controller = new OpenApiTriggerController(definitions, processes, syncProvider, callers, properties);
    }

    void deployed(WorkflowDefinition definition) {
        when(definitions.findById("bookings")).thenReturn(Optional.of(definition));
    }

    static MockHttpServletRequest post(String path, String body) {
        var request = new MockHttpServletRequest("POST", "/workflow/api/openapi/bookings" + path);
        request.setContentType("application/json");
        if (body != null) request.setContent(body.getBytes());
        return request;
    }

    Process process(String id, String key) {
        var process = mock(Process.class);
        when(process.getId()).thenReturn(id);
        when(process.getBusinessKey()).thenReturn(key);
        return process;
    }

    @SuppressWarnings("unchecked")
    @Test
    void aValidRequestWithTheApiKeyStartsTheProcessWithTheMappedVariables() throws IOException {
        deployed(expanded(TRIGGER, ""));
        when(processes.start(eq("bookings"), any(), anyList(), any(), isNull()))
                .thenAnswer(invocation -> new ProcessOperationsService.StartOutcome(process("p-1", invocation.getArgument(1)), true));
        var request = post("/hotels/PMI-1/bookings", """
                {"guest": "Ana Ruiz", "nights": 3, "notes": null}""");
        request.addHeader("X-Api-Key", "s3cret");
        request.addHeader("X-Channel", "web");
        request.addHeader("Idempotency-Key", "k-1");

        var response = controller.serve(request);

        assertThat(response.getStatusCode().value()).isEqualTo(202);
        assertThat((Map<String, Object>) response.getBody()).containsEntry("processId", "p-1");
        var variables = ArgumentCaptor.forClass(List.class);
        var key = ArgumentCaptor.forClass(String.class);
        verify(processes).start(eq("bookings"), key.capture(), variables.capture(), eq(AuthorizationContext.SYSTEM), isNull());
        assertThat((List<Variable>) variables.getValue()).extracting(Variable::name, Variable::value)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("hotel", "PMI-1"),
                        org.assertj.core.groups.Tuple.tuple("guest", "Ana Ruiz"),
                        org.assertj.core.groups.Tuple.tuple("nights", "3"),
                        org.assertj.core.groups.Tuple.tuple("channel", "web"));
        // The same Idempotency-Key is the same business key: a retry finds the process it started.
        assertThat(key.getValue()).startsWith("bookings-api-book-").isEqualTo(
                "bookings-api-book-" + OpenApiTriggerController.sha256Hex("k-1").substring(0, 32));
    }

    @Test
    void aRequestOutsideTheOperationIsRefusedWithEveryProblem() throws IOException {
        deployed(expanded(TRIGGER, ""));
        var request = post("/hotels/pmi/bookings", """
                {"nights": 0}""");
        request.setParameter("dryRun", "maybe");
        request.addHeader("X-Api-Key", "s3cret");
        request.addHeader("X-Channel", "fax");

        var response = controller.serve(request);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        var errors = String.valueOf(((ProblemDetail) response.getBody()).getProperties().get("errors"));
        assertThat(errors).contains("path.hotel").contains("query.dryRun").contains("header.X-Channel")
                .contains("guest").contains("body/nights");
        verify(processes, never()).start(any(), any(), anyList(), any(), any());
    }

    @Test
    void withoutCredentialsOrOnAnotherMethodOrPathNothingStarts() throws IOException {
        deployed(expanded(TRIGGER, ""));
        assertThat(controller.serve(post("/hotels/PMI-1/bookings", "{\"guest\":\"A\",\"nights\":1}"))
                .getStatusCode().value()).isEqualTo(401);
        var wrongKey = post("/hotels/PMI-1/bookings", "{\"guest\":\"A\",\"nights\":1}");
        wrongKey.addHeader("X-Api-Key", "guess");
        assertThat(controller.serve(wrongKey).getStatusCode().value()).isEqualTo(401);
        var get = new MockHttpServletRequest("GET", "/workflow/api/openapi/bookings/hotels/PMI-1/bookings");
        assertThat(controller.serve(get).getStatusCode().value()).isEqualTo(405);
        assertThat(controller.serve(post("/nowhere", "{}")).getStatusCode().value()).isEqualTo(404);
        verify(processes, never()).start(any(), any(), anyList(), any(), any());
    }

    @Test
    void anOAuth2CallerNeedsTheRequirementsScopesAndStartsAsItself() throws IOException {
        deployed(expanded(TRIGGER, ""));
        var clerk = new AuthorizationContext("clerk", List.of("bookings:read"), List.of());
        when(callerResolver.current()).thenReturn(clerk);
        assertThat(controller.serve(post("/hotels/PMI-1/bookings", "{\"guest\":\"A\",\"nights\":1}"))
                .getStatusCode().value()).isEqualTo(403);

        var booker = new AuthorizationContext("booker", List.of("bookings:write"), List.of());
        when(callerResolver.current()).thenReturn(booker);
        var started = process("p-2", null);
        when(processes.start(eq("bookings"), any(), anyList(), eq(booker), isNull()))
                .thenReturn(new ProcessOperationsService.StartOutcome(started, true));
        assertThat(controller.serve(post("/hotels/PMI-1/bookings", "{\"guest\":\"A\",\"nights\":1}"))
                .getStatusCode().value()).isEqualTo(202);
    }

    @Test
    void anOperationWithoutSecurityIsServedAnonymouslyOnlyWhenAllowed() throws IOException {
        deployed(expanded("""
                - id: lookup
                  openapi: bookings-api.yaml
                  operationId: getBooking
                  businessKey: "lookup-${path.locator}"
                """, ""));
        var get = new MockHttpServletRequest("GET", "/workflow/api/openapi/bookings/bookings/L-7");
        assertThat(controller.serve(get).getStatusCode().value()).isEqualTo(401);

        properties.setAllowAnonymous(true);
        var started = process("p-3", "lookup-L-7");
        when(processes.start(eq("bookings"), eq("lookup-L-7"), anyList(), eq(AuthorizationContext.SYSTEM), isNull()))
                .thenReturn(new ProcessOperationsService.StartOutcome(started, true));
        var again = new MockHttpServletRequest("GET", "/workflow/api/openapi/bookings/bookings/L-7");
        assertThat(controller.serve(again).getStatusCode().value()).isEqualTo(202);
    }

    Invocation invocation() {
        var now = LocalDateTime.now();
        return new Invocation("inv-1", "bookings", "k-9", "h", "p-9", now, now, now, null);
    }

    @Test
    void aSyncInvocableWorkflowAnswersWithItsReplyAsTheOperationsResponse() throws IOException {
        var definition = expanded(TRIGGER, "syncInvocation: { enabled: true }\n");
        assertThat(definition.isSyncInvocable()).isTrue();
        deployed(definition);
        var invocation = invocation();
        when(sync.start(any())).thenReturn(new SyncInvocationService.Started(invocation, true, Duration.ofSeconds(1)));
        when(sync.await(eq(invocation), any())).thenReturn(CompletableFuture.completedFuture(
                new SyncInvocationService.View(invocation, ProcessReply.replied("reply", "{\"locator\":\"L-1\",\"status\":\"OK\"}"), null)));
        var request = post("/hotels/PMI-1/bookings", "{\"guest\":\"A\",\"nights\":1}");
        request.addHeader("X-Api-Key", "s3cret");
        request.addHeader("Idempotency-Key", "k-9");

        var response = controller.serve(request);

        assertThat(response.getStatusCode().value()).isEqualTo(201);
        assertThat(String.valueOf(response.getBody())).contains("L-1");
        assertThat(response.getHeaders().getFirst("EventConductor-Process-Id")).isEqualTo("p-9");
        var asked = ArgumentCaptor.forClass(SyncInvocationService.StartRequest.class);
        verify(sync).start(asked.capture());
        assertThat(asked.getValue().idempotencyKey()).isEqualTo("k-9");
    }

    @Test
    void aReplyOutsideTheResponseSchemaIsABadGateway() throws IOException {
        deployed(expanded(TRIGGER, "syncInvocation: { enabled: true }\n"));
        var invocation = invocation();
        when(sync.start(any())).thenReturn(new SyncInvocationService.Started(invocation, true, Duration.ofSeconds(1)));
        when(sync.await(eq(invocation), any())).thenReturn(CompletableFuture.completedFuture(
                new SyncInvocationService.View(invocation, ProcessReply.replied("reply", "{\"status\":\"OK\"}"), null)));
        var request = post("/hotels/PMI-1/bookings", "{\"guest\":\"A\",\"nights\":1}");
        request.addHeader("X-Api-Key", "s3cret");

        var response = controller.serve(request);

        assertThat(response.getStatusCode().value()).isEqualTo(502);
        assertThat(String.valueOf(((ProblemDetail) response.getBody()).getProperties().get("errors"))).contains("locator");
    }

    @Test
    void pathTemplatesMatchAndKeysCompareByNameOrHash() {
        assertThat(OpenApiTriggerController.matchPath("/hotels/{hotel}/bookings", "/hotels/PMI%2D1/bookings"))
                .containsEntry("hotel", "PMI-1");
        assertThat(OpenApiTriggerController.matchPath("/hotels/{hotel}/bookings", "/hotels/a/b/bookings")).isNull();
        assertThat(OpenApiTriggerController.matchingKey(Map.of("a", "plain", "b", "{sha256}" + OpenApiTriggerController.sha256Hex("x")), "x"))
                .isEqualTo("b");
        assertThat(OpenApiTriggerController.matchingKey(Map.of("a", "plain"), "plain")).isEqualTo("a");
        assertThat(OpenApiTriggerController.matchingKey(Map.of("a", "plain"), "nope")).isNull();
    }
}
