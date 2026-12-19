package io.mateu.workflow.application.trystep;

import io.mateu.workflow.application.services.WorkflowDefinitionValidator;
import io.mateu.workflow.application.trystep.TryStepService.Outcome;
import io.mateu.workflow.application.trystep.TryStepService.TryStepRequest;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.infra.config.EventDestinationsProperties;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.trial.TaskTrialOutcome;
import io.mateu.workflow.trial.TaskTrialRunner;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TryStepServiceTest {

    static final AuthorizationContext ADMIN = new AuthorizationContext("ana", List.of(), List.of("ADMIN"));
    static final AuthorizationContext GUEST = new AuthorizationContext("bob", List.of(), List.of("viewer"));

    static final String DEFINITION = """
            id: guest-care
            name: Look after a guest's complaint
            version: 1
            steps:
              - { id: start, type: START, name: Start }
              - id: lookup
                type: HTTP_CALL
                name: Look the booking up
                preconditionStepId: start
                http:
                  method: GET
                  url: "https://pms.example.com/bookings/${bookingId}"
                  headers:
                    X-Request-Source: eventconductor
                    X-Partner-Token: abc123
                  auth:
                    type: bearer
                    token: "${secret:PMS_TOKEN}"
                  output:
                    roomType: body.roomType
              - id: triage
                type: LLM_CALL
                name: Triage the complaint
                preconditionStepId: lookup
                llm:
                  connection: claude
                  system: "You help guests of booking ${bookingId}."
                  prompt: "${guest} wrote: ${complaint}"
                  output: { category: json.category }
              - id: shape
                type: TRANSFORM
                name: Shape the summary
                preconditionStepId: triage
                set:
                  nights: "${count(stays)}"
                  headline: "Complaint about booking ${bookingId}"
                unset: [complaint]
              - { id: classify, type: RULE, name: Classify, ruleId: complaint-priority, preconditionStepId: shape }
              - id: announce
                type: PUBLISH_EVENT
                name: Tell guest relations
                preconditionStepId: classify
                event:
                  destination: guest-relations
                  type: com.acme.guest.complaint-received
                  key: "${bookingId}"
                  payload: { bookingId: "${bookingId}", guest: "${guest}" }
              - { id: review, type: USER_TASK, name: Review, formId: review, preconditionStepId: announce }
              - { id: end, type: END, name: End, preconditionStepId: review }
            """;

    static final Map<String, Object> SAMPLE = Map.of("bookingId", "B-42", "guest", "Ana", "complaint", "The room was cold",
            "stays", List.of(Map.of("night", 1), Map.of("night", 2)));

    final List<TaskExecutionRequested> ran = new ArrayList<>();

    TryStepService service(boolean enabled, List<String> roles, boolean allowUnidentified, int perMinute,
                           List<TaskTrialRunner> runners) {
        return new TryStepService(new WorkflowDefinitionValidator(), () -> runners, new EventDestinationsProperties(),
                false, enabled, roles, allowUnidentified, perMinute,
                Clock.fixed(Instant.parse("2026-12-06T10:00:00Z"), ZoneOffset.UTC));
    }

    TryStepService service(List<TaskTrialRunner> runners) {
        return service(true, List.of("ADMIN"), false, 0, runners);
    }

    static TryStepRequest request(String stepId, String mode) {
        return new TryStepRequest(DEFINITION, stepId, SAMPLE, mode);
    }

    TaskTrialRunner runner(String taskId, TaskTrialOutcome outcome) {
        return new TaskTrialRunner() {
            public boolean serves(String id) {
                return taskId.equals(id);
            }

            public TaskTrialOutcome run(TaskExecutionRequested task) {
                ran.add(task);
                return outcome;
            }
        };
    }

    @Test
    void isOffByDefaultAndRefusesWhoeverIsNotAllowed() {
        assertThatThrownBy(() -> service(false, List.of("ADMIN"), true, 0, List.of()).tryStep(request("lookup", "render"), ADMIN))
                .isInstanceOf(TryStepException.class).extracting("kind").isEqualTo(TryStepException.Kind.DISABLED);
        assertThatThrownBy(() -> service(List.of()).tryStep(request("lookup", "render"), null))
                .extracting("kind").isEqualTo(TryStepException.Kind.FORBIDDEN);
        assertThatThrownBy(() -> service(List.of()).tryStep(request("lookup", "render"), GUEST))
                .extracting("kind").isEqualTo(TryStepException.Kind.FORBIDDEN);
        assertThatThrownBy(() -> service(true, List.of(), false, 0, List.of()).tryStep(request("lookup", "render"), ADMIN))
                .hasMessageContaining("workflow.try.required-roles");
        // A local engine without login can let unidentified callers in — identified ones still need the role.
        assertThat(service(true, List.of("ADMIN"), true, 0, List.of()).tryStep(request("lookup", "render"), null).outcome())
                .isEqualTo(Outcome.RENDERED);
        assertThatThrownBy(() -> service(true, List.of("ADMIN"), true, 0, List.of()).tryStep(request("lookup", "render"), GUEST))
                .extracting("kind").isEqualTo(TryStepException.Kind.FORBIDDEN);
    }

    @Test
    void rateLimitsEachCaller() {
        var service = service(true, List.of("ADMIN", "viewer"), false, 2, List.of());
        var both = new AuthorizationContext("carla", List.of(), List.of("ADMIN", "viewer"));
        service.tryStep(request("lookup", "render"), both);
        service.tryStep(request("lookup", "render"), both);
        assertThatThrownBy(() -> service.tryStep(request("lookup", "render"), both))
                .extracting("kind").isEqualTo(TryStepException.Kind.RATE_LIMITED);
        var other = new AuthorizationContext("dora", List.of(), List.of("ADMIN", "viewer"));
        assertThat(service.tryStep(request("lookup", "render"), other).outcome()).isEqualTo(Outcome.RENDERED);
    }

    @Test
    @SuppressWarnings("unchecked")
    void rendersAnHttpCallWithoutAnyCredential() {
        var result = service(List.of()).tryStep(request("lookup", "render"), ADMIN);

        assertThat(result.outcome()).isEqualTo(Outcome.RENDERED);
        assertThat(result.stepType()).isEqualTo("HTTP_CALL");
        assertThat(result.rendered()).containsEntry("method", "GET")
                .containsEntry("url", "https://pms.example.com/bookings/B-42");
        assertThat((Map<String, Object>) result.rendered().get("headers"))
                .containsEntry("X-Request-Source", "eventconductor").containsEntry("X-Partner-Token", "••••");
        assertThat((Map<String, Object>) result.rendered().get("auth"))
                .containsEntry("type", "bearer").containsEntry("token", "${secret:PMS_TOKEN}");
        assertThat(result.rendered()).doesNotContainKey("idempotencyKey");
        assertThat(result.toString()).doesNotContain("abc123");
        assertThat(ran).isEmpty();
    }

    @Test
    void rendersAPromptATransformARuleAndAnEvent() {
        var service = service(List.of());

        var llm = service.tryStep(request("triage", "render"), ADMIN);
        assertThat(llm.rendered()).containsEntry("prompt", "Ana wrote: The room was cold")
                .containsEntry("system", "You help guests of booking B-42.");

        var transform = service.tryStep(request("shape", null), ADMIN);
        assertThat(transform.outcome()).isEqualTo(Outcome.RENDERED);
        assertThat(transform.variables()).containsEntry("nights", "2")
                .containsEntry("headline", "Complaint about booking B-42");
        assertThat(transform.removed()).containsExactly("complaint");

        var rule = service.tryStep(request("classify", "render"), ADMIN);
        assertThat(rule.rendered()).containsEntry("ruleId", "complaint-priority");
        assertThat(rule.rendered().get("inputs").toString()).contains("bookingId=B-42");

        var event = service.tryStep(request("announce", "render"), ADMIN);
        assertThat(event.rendered()).containsEntry("destination", "guest-relations").containsEntry("key", "B-42")
                .containsEntry("payload", Map.of("bookingId", "B-42", "guest", "Ana"));
    }

    @Test
    void executesATransformWithoutAWorker() {
        var result = service(List.of()).tryStep(request("shape", "execute"), ADMIN);
        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(result.variables()).containsEntry("nights", "2");
        assertThat(result.durationMs()).isNotNull();
    }

    @Test
    void executesAnHttpCallThroughTheHandlerThatServesIt() {
        var runner = runner("http-call@1", TaskTrialOutcome.completed(List.of(new Variable("roomType", "suite")),
                Map.of("request", Map.of("method", "GET"), "response", Map.of("status", 200))));
        var result = service(List.of(runner)).tryStep(request("lookup", "execute"), ADMIN);

        assertThat(result.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(result.variables()).containsEntry("roomType", "suite");
        assertThat(result.response()).containsEntry("status", 200);
        assertThat(result.request()).containsEntry("method", "GET");
        assertThat(ran).singleElement().satisfies(task -> {
            assertThat(task.taskId()).isEqualTo("http-call@1");
            assertThat(task.stepId()).isEqualTo("lookup");
            assertThat(task.processId()).isNull();
            assertThat(task.variables()).extracting(Variable::name).contains("bookingId", "__http");
        });
    }

    @Test
    void aFailedExecutionIsAnAnswerNotAnError() {
        var runner = runner("evaluate-rule", TaskTrialOutcome.failed("Unknown rule complaint-priority", List.of(), Map.of()));
        var result = service(List.of(runner)).tryStep(request("classify", "execute"), ADMIN);
        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(result.error()).isEqualTo("Unknown rule complaint-priority");
        assertThat(ran.getFirst().variables()).contains(new Variable("ruleId", "complaint-priority"));
    }

    @Test
    void executesOnlyWhatMayBeExecutedAndOnlyWhereItsHandlerRuns() {
        var service = service(List.of());
        assertThatThrownBy(() -> service.tryStep(request("lookup", "execute"), ADMIN))
                .extracting("kind").isEqualTo(TryStepException.Kind.NOT_SERVED);
        assertThatThrownBy(() -> service.tryStep(request("announce", "execute"), ADMIN))
                .extracting("kind").isEqualTo(TryStepException.Kind.UNSUPPORTED);
        assertThatThrownBy(() -> service.tryStep(request("review", "render"), ADMIN))
                .extracting("kind").isEqualTo(TryStepException.Kind.UNSUPPORTED);
    }

    @Test
    void refusesABadRequest() {
        var service = service(List.of());
        assertThatThrownBy(() -> service.tryStep(request("nope", "render"), ADMIN))
                .extracting("kind").isEqualTo(TryStepException.Kind.INVALID);
        assertThatThrownBy(() -> service.tryStep(request("lookup", "dance"), ADMIN))
                .extracting("kind").isEqualTo(TryStepException.Kind.INVALID);
        assertThatThrownBy(() -> service.tryStep(new TryStepRequest(null, "lookup", SAMPLE, "render"), ADMIN))
                .extracting("kind").isEqualTo(TryStepException.Kind.INVALID);
        // The schema sees the document as written: a misspelt key is refused, as an import refuses it.
        assertThatThrownBy(() -> service.tryStep(new TryStepRequest(DEFINITION.replace("preconditionStepId: shape",
                "preconditonStepId: shape"), "classify", SAMPLE, "render"), ADMIN))
                .extracting("kind").isEqualTo(TryStepException.Kind.INVALID);
    }

    @Test
    void aTemplateThatCannotBeRenderedFailsTheTry() {
        var broken = DEFINITION.replace("\"${count(stays)}\"", "\"${missing.count}\"");
        var result = service(List.of()).tryStep(new TryStepRequest(broken, "shape", SAMPLE, "render"), ADMIN);
        assertThat(result.outcome()).isEqualTo(Outcome.FAILED);
        assertThat(result.error()).contains("nights");
    }

    @Test
    void acceptsTheDefinitionAsAJsonObjectToo() throws Exception {
        var tree = new com.fasterxml.jackson.dataformat.yaml.YAMLMapper().readValue(DEFINITION, Map.class);
        @SuppressWarnings("unchecked")
        var result = service(List.of()).tryStep(new TryStepRequest(tree, "triage", SAMPLE, "render"), ADMIN);
        assertThat(result.outcome()).isEqualTo(Outcome.RENDERED);
    }

    static final String POLLING = DEFINITION + """
            triggers:
              - id: complaints
                poll:
                  every: PT5M
                  http:
                    method: GET
                    url: "https://desk.example.com/tickets"
                    query: { updatedSince: "${cursor}" }
                    auth: { type: bearer, token: "${secret:DESK_TOKEN}" }
                  items: body.tickets
                  itemId: "${item.id}"
                  cursor: "${max(map(items, i -> i.updatedAt))}"
              - { destination: guest-relations, type: com.acme.guest.complaint-received }
            """;

    @Test
    void aPollingTriggersCallIsRenderedAndExecutedThroughTheHttpPollTask() {
        var poll = runner("http-poll@1", TaskTrialOutcome.completed(
                List.of(new io.mateu.workflow.dtos.Variable("__pollResult", "{\"items\":[],\"cursor\":\"c\"}")), Map.of()));
        var service = service(List.of(poll));

        var rendered = service.tryPoll(new TryStepService.TryPollRequest(POLLING, "complaints", "2026-12-01", null), ADMIN);
        assertThat(rendered.outcome()).isEqualTo(Outcome.RENDERED);
        assertThat(rendered.stepType()).isEqualTo("POLL");
        @SuppressWarnings("unchecked")
        var request = (Map<String, Object>) rendered.rendered().get("request");
        assertThat(request.get("query")).isEqualTo(Map.of("updatedSince", "2026-12-01"));
        assertThat(request.get("retryOn")).isEqualTo(List.of());
        assertThat(rendered.rendered()).containsEntry("items", "body.tickets").containsEntry("previousCursor", "2026-12-01");
        assertThat(ran).isEmpty();

        var executed = service.tryPoll(new TryStepService.TryPollRequest(POLLING, "complaints", null, "execute"), ADMIN);
        assertThat(executed.outcome()).isEqualTo(Outcome.COMPLETED);
        assertThat(ran).singleElement().satisfies(task -> {
            assertThat(task.taskId()).isEqualTo("http-poll@1");
            assertThat(task.stepId()).isEqualTo("complaints");
        });

        assertThatThrownBy(() -> service.tryPoll(new TryStepService.TryPollRequest(POLLING, "nope", null, null), ADMIN))
                .extracting("kind").isEqualTo(TryStepException.Kind.INVALID);
        assertThatThrownBy(() -> service.tryPoll(new TryStepService.TryPollRequest(POLLING.replace("- id: complaints",
                "- id: complaints-x").replace("- { destination", "- { id: inbound, destination"), "inbound", null, null), ADMIN))
                .extracting("kind").isEqualTo(TryStepException.Kind.UNSUPPORTED);
        assertThatThrownBy(() -> service(false, List.of("ADMIN"), true, 0, List.of())
                .tryPoll(new TryStepService.TryPollRequest(POLLING, "complaints", null, null), ADMIN))
                .extracting("kind").isEqualTo(TryStepException.Kind.DISABLED);
    }

    static io.mateu.workflow.domain.aggregates.HttpCall v2(io.mateu.workflow.domain.aggregates.HttpCall h) {
        return new io.mateu.workflow.domain.aggregates.HttpCall(h.connection(), h.method(),
                "https://pms.example.com/v2/bookings/${bookingId}", h.path(), h.query(), h.headers(), h.body(),
                h.bodyTemplate(), h.successStatus(), h.output(), h.auth(), h.retryOn(), h.errorWhen(), h.errors(),
                h.operation(), h.operationTitle(), h.input());
    }

    @Test
    void theDefinitionIsExpandedAsAnImportExpandsIt() {
        io.mateu.workflow.application.out.WorkflowDefinitionExpander expander = definition -> definition.withSteps(
                definition.steps().stream().map(step -> "lookup".equals(step.id())
                        ? step.withHttp(v2(step.http())) : step).toList());
        var service = new TryStepService(new WorkflowDefinitionValidator(), List::of, () -> List.of(expander),
                new EventDestinationsProperties(), false, true, List.of("ADMIN"), false, 0, Clock.systemUTC());

        var rendered = service.tryStep(request("lookup", "render"), ADMIN);

        assertThat(rendered.rendered()).containsEntry("url", "https://pms.example.com/v2/bookings/B-42");
    }

    /** What a trial shows is what the process holds: text that starts with a JSON value is shown whole. */
    @Test
    void aValueIsShownAsStructureOnlyWhenAllOfItIsJson() {
        assertThat(TryStepService.parsedOrText("{\"a\": [1, 2]}")).isEqualTo(Map.of("a", List.of(1, 2)));
        assertThat(TryStepService.parsedOrText("[4711] Login fails on Safari")).isEqualTo("[4711] Login fails on Safari");
        assertThat(TryStepService.parsedOrText("{\"a\":1} <- sample")).isEqualTo("{\"a\":1} <- sample");
    }
}
