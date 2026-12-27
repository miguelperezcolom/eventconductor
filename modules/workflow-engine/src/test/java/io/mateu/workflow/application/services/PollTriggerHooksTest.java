package io.mateu.workflow.application.services;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.application.detached.DetachedTaskHandler;
import io.mateu.workflow.application.detached.DetachedTaskReplies;
import io.mateu.workflow.application.detached.DetachedTaskReply;
import io.mateu.workflow.application.detached.DetachedTasks;
import io.mateu.workflow.application.out.TriggerHealthProvider;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.domain.aggregates.EventReceipt;
import io.mateu.workflow.domain.aggregates.EventTrigger;
import io.mateu.workflow.domain.aggregates.InboundEvent;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.TriggerPause;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.infra.config.EventDestinationsProperties;
import io.mateu.workflow.infra.in.ui.pages.events.EventFormats;
import io.mateu.workflow.infra.out.memory.InMemoryEventReceiptRepository;
import io.mateu.workflow.infra.out.memory.InMemoryEventTriggerRepository;
import io.mateu.workflow.infra.out.memory.InMemoryTriggerPauseRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The engine's generic hooks a polling trigger uses: the poll in the definition model and its validation, an
 * event handed to one trigger only ({@link InboundEventService#receiveForTrigger}), the replies of detached tasks
 * and the health a trigger that runs on its own shows on the Events page.
 */
class PollTriggerHooksTest {

    static final String DEFINITION = """
            id: guest-rows
            name: Guest rows
            triggers:
              - id: new-rows
                poll:
                  every: PT5M
                  http:
                    connection: sheets
                    path: /rows
                    query: { since: "${cursor}" }
                    auth: { credential: sheets-acme }
                  items: body.values
                  itemId: "${item[0]}"
                  cursor: "${max(map(items, i -> i[2]))}"
                businessKey: "guest-${data[0]}"
                variables:
                  bookingId: "${data[0]}"
                  guest: "${data[1]}"
              - id: on-created
                destination: bookings
                type: com.acme.booking.created
            steps:
              - id: start
                name: Start
                type: START
            """;

    final WorkflowDefinitionRepository definitions = mock(WorkflowDefinitionRepository.class);
    final IngressRouter ingress = mock(IngressRouter.class);
    final InMemoryTriggerPauseRepository pauses = new InMemoryTriggerPauseRepository();
    InboundEventService inbound;
    WorkflowDefinition definition;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        definition = new YAMLMapper().readValue(DEFINITION, WorkflowDefinition.class);
        when(definitions.findAll()).thenAnswer(i -> List.of(definition));
        when(definitions.findById("guest-rows")).thenAnswer(i -> Optional.of(definition));
        inbound = new InboundEventService(definitions, new InMemoryEventTriggerRepository(), new InMemoryEventReceiptRepository(),
                pauses, ingress, mock(MessageDispatcher.class), mock(ObjectProvider.class), null);
    }

    static InboundEvent item(String id, String json) {
        return new InboundEvent("poll", id, "poll://guest-rows/new-rows", "eventconductor.poll.item", null, null, id,
                "application/json", json, Map.of());
    }

    @Test
    void aPollTriggerIsReadIntoTheModelAndChecked() throws Exception {
        var poll = definition.triggers().getFirst();
        assertThat(poll.polls()).isTrue();
        assertThat(poll.destination()).isNull();
        assertThat(poll.poll().interval()).hasMinutes(5);
        assertThat(poll.poll().http().connection()).isEqualTo("sheets");
        assertThat(poll.poll().startsBacklog()).isFalse();
        assertThat(definition.triggers().get(1).polls()).isFalse();
        definition.checkInvariants();
        // It survives the JSON round trip the database repository does.
        var json = io.mateu.core.infra.JsonSerializer.toJson(definition.triggers());
        assertThat(json).contains("\"poll\"").contains("\"itemId\"");

        var bad = new YAMLMapper().readValue(DEFINITION.replace("every: PT5M", "every: PT1S")
                .replace("itemId: \"${item[0]}\"", "itemId: \"${item[0]\""), WorkflowDefinition.class);
        assertThatThrownBy(bad::checkInvariants).hasMessageContaining("shorter than PT10S")
                .hasMessageContaining("triggers[0] poll.itemId");
        var both = new EventTrigger("t", "bookings", "x", null, null, null, null, poll.poll());
        assertThat(WorkflowDefinition.pollProblems(both, "triggers[0]"))
                .anyMatch(p -> p.contains("takes no destination or type"));
    }

    @Test
    void anEventHandedToOneTriggerStartsOnlyThroughItOnceAndNotWhenPaused() {
        var first = inbound.receiveForTrigger("guest-rows", "new-rows", item("B-1", "[\"B-1\",\"Ana\",\"2026-12-01\"]"));
        assertThat(first.started()).isEqualTo(1);
        var started = org.mockito.ArgumentCaptor.forClass(ProcessCreationRequested.class);
        verify(ingress).route(started.capture());
        assertThat(started.getValue().businessKey()).isEqualTo("guest-B-1");
        assertThat(started.getValue().variables()).extracting("name", "value")
                .containsExactly(org.assertj.core.groups.Tuple.tuple("bookingId", "B-1"),
                        org.assertj.core.groups.Tuple.tuple("guest", "Ana"));

        var again = inbound.receiveForTrigger("guest-rows", "new-rows", item("B-1", "[\"B-1\",\"Ana\",\"2026-12-01\"]"));
        assertThat(again.started()).isZero();
        assertThat(again.duplicates()).containsExactly("trigger:guest-rows/new-rows");

        pauses.save(new TriggerPause(TriggerPause.keyOf("guest-rows", "new-rows"), Instant.now(), "ops"));
        assertThat(inbound.receiveForTrigger("guest-rows", "new-rows", item("B-2", "[\"B-2\",\"Bo\"]")))
                .satisfies(r -> assertThat(r.receipts()).isEmpty()).satisfies(r -> assertThat(r.held()).isTrue());
        assertThat(inbound.receiveForTrigger("guest-rows", "new-rows", item("B-1", "[\"B-1\",\"Ana\"]")))
                .as("used before the pause: nothing is left for when it is resumed")
                .satisfies(r -> assertThat(r.held()).isFalse()).satisfies(r -> assertThat(r.taken()).isTrue());

        assertThat(inbound.receiveForTrigger("guest-rows", "gone", item("B-3", "[]")))
                .satisfies(r -> assertThat(r.receipts()).isEmpty()).satisfies(r -> assertThat(r.held()).isTrue());
        assertThatThrownBy(() -> inbound.receiveForTrigger("guest-rows", "new-rows", item(null, "[]")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void aPollItemIsNotADestinationEventAndADestinationEventDoesNotReachAPoll() {
        var result = inbound.receive(new InboundEvent("bookings", "e-1", "pms", "com.acme.booking.created", null, null, null,
                "application/json", "{\"bookingId\":\"B-9\"}", Map.of()));
        assertThat(result.receipts()).extracting(EventReceipt::triggerId).containsExactly("on-created");
    }

    @Test
    void detachedRepliesAndLogLinesGoToTheirOwnerAndNothingElse() {
        var replies = new ArrayList<DetachedTaskReply>();
        var logs = new ArrayList<String>();
        DetachedTaskHandler handler = new DetachedTaskHandler() {
            public String owner() {
                return "poll";
            }

            public void onReply(DetachedTaskReply reply) {
                replies.add(reply);
            }

            public void onLog(String id, MessageType type, String message) {
                logs.add(type + ":" + message);
            }
        };
        var factory = new DefaultListableBeanFactory();
        factory.registerSingleton("poll", handler);
        var routing = new DetachedTaskReplies(factory.getBeanProvider(DetachedTaskHandler.class));

        var id = DetachedTasks.id("poll", "run-1");
        assertThat(id).isEqualTo("detached:poll:run-1");
        assertThat(DetachedTasks.isDetached(id)).isTrue();
        assertThat(DetachedTasks.isDetached("a-step-execution")).isFalse();
        assertThat(DetachedTasks.ownerOf(id)).isEqualTo("poll");
        assertThat(DetachedTasks.keyOf("detached:poll:a:b")).isEqualTo("a:b");
        assertThatThrownBy(() -> DetachedTasks.id("po:ll", "x")).isInstanceOf(IllegalArgumentException.class);

        routing.route(new UpdateStepExecutionCommand(id, List.of(new Variable("__pollResult", "{}")), "",
                StepExecutionStatus.COMPLETED));
        routing.routeLog(id, MessageType.Error, "HTTP_503");
        routing.route(new UpdateStepExecutionCommand(DetachedTasks.id("other", "x"), List.of(), "boom",
                StepExecutionStatus.ERROR));
        assertThat(replies).singleElement().satisfies(reply -> {
            assertThat(reply.key()).isEqualTo("run-1");
            assertThat(reply.variable("__pollResult")).isEqualTo("{}");
            assertThat(reply.reason()).isNull();
        });
        assertThat(logs).containsExactly("Error:HTTP_503");

        // The use cases hand them over before looking for a step execution.
        var stepExecutions = mock(io.mateu.workflow.application.out.StepExecutionRepository.class);
        var update = new io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase(
                stepExecutions, null, null, null, null, null, null);
        update.setDetachedTaskReplies(routing);
        update.handle(new UpdateStepExecutionCommand(id, List.of(), "HTTP_503: down", StepExecutionStatus.ERROR));
        assertThat(replies).last().extracting(DetachedTaskReply::reason).isEqualTo("HTTP_503: down");
        var register = new io.mateu.workflow.application.usecases.stepexecution.update.RegisterLogMessageUseCase(
                stepExecutions, null, null);
        register.setDetachedTaskReplies(routing);
        register.handle(new io.mateu.workflow.application.usecases.stepexecution.update.RegisterLogMessageCommand(
                id, MessageType.Error, "HTTP_FORBIDDEN_HOST"));
        assertThat(logs).last().isEqualTo("Error:HTTP_FORBIDDEN_HOST");
        verify(stepExecutions, never()).findById(any());
    }

    @Test
    void theEventsPageShowsAPollsIntervalAndHealthAndAFailingOneAsAnIncident() {
        var service = new EventTriggerService(definitions, pauses, new InMemoryEventReceiptRepository(),
                new EventDestinationsProperties(), new InMemoryEventTriggerRepository());
        var withoutModule = service.list("guest-rows", null).getFirst();
        assertThat(EventFormats.destination(withoutModule)).isEqualTo("poll every PT5M (runs where integration-polling is installed)");
        assertThat(EventFormats.status(withoutModule).message()).isEqualTo("Active");
        assertThat(service.exportYaml("guest-rows", "new-rows")).contains("declared in the definition");

        var factory = new DefaultListableBeanFactory();
        factory.registerSingleton("health", (TriggerHealthProvider) (workflowId, triggerId) -> "new-rows".equals(triggerId)
                ? Optional.of(new TriggerHealthProvider.TriggerHealth(true, "FAILING 5× (last …): HTTP_503"))
                : Optional.empty());
        service.healthProviders = factory.getBeanProvider(TriggerHealthProvider.class);
        var views = service.list("guest-rows", null);
        assertThat(EventFormats.destination(views.getFirst())).isEqualTo("poll every PT5M — FAILING 5× (last …): HTTP_503");
        assertThat(EventFormats.status(views.getFirst()).message()).isEqualTo("Failing");
        assertThat(views.get(1).health()).isNull();
        assertThat(EventFormats.status(views.get(1)).message()).isEqualTo("Active");
    }

    /** Over the engine's input limits: said in a receipt, as for a template that fails, and tried again if it comes again. */
    @Test
    void anEventTheEngineRefusesIsAnErrorReceipt() {
        org.mockito.Mockito.doThrow(new io.mateu.workflow.input.InputLimits.InputRejectedException("businessKey is too long"))
                .doNothing().when(ingress).route(org.mockito.ArgumentMatchers.any());
        var refused = inbound.receiveForTrigger("guest-rows", "new-rows", item("B-1", "[\"B-1\",\"Ana\"]"));
        assertThat(refused.receipts()).singleElement().satisfies(r -> {
            assertThat(r.outcome()).isEqualTo(EventReceipt.Outcome.ERROR);
            assertThat(r.detail()).isEqualTo("businessKey is too long");
        });
        assertThat(refused.refused()).isTrue();
        assertThat(refused.held()).isFalse();
        assertThat(inbound.receiveForTrigger("guest-rows", "new-rows", item("B-1", "[\"B-1\",\"Ana\"]")).started()).isEqualTo(1);
    }

    @Test
    void whatAPausedTriggerLeavesIsNotPartOfTheApisAnswer() throws Exception {
        assertThat(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(
                new InboundEventService.Result("d", "e", "s", java.util.List.of(), java.util.List.of(), true)))
                .isEqualTo("{\"destination\":\"d\",\"eventId\":\"e\",\"eventSource\":\"s\",\"receipts\":[],\"duplicates\":[]}");
    }
}
