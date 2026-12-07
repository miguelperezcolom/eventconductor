package io.mateu.workflow.integration.polling;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.application.detached.DetachedTaskReply;
import io.mateu.workflow.application.detached.DetachedTasks;
import io.mateu.workflow.application.out.DownstreamEventPublisher;
import io.mateu.workflow.application.out.TriggerPauseRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.InboundEventService;
import io.mateu.workflow.domain.aggregates.EventReceipt;
import io.mateu.workflow.domain.aggregates.InboundEvent;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.TriggerPause;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.time.EngineClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PollTriggersTest {

    static final ObjectMapper JSON = new ObjectMapper();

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
                    query: { since: "${cursor == null ? '1970-01-01' : cursor}" }
                    auth: { credential: sheets-acme }
                  items: body.values
                  itemId: "${item[0]}"
                  cursor: "${max(map(items, i -> i[2]))}"
                  %s
                variables:
                  bookingId: "${data[0]}"
            steps:
              - id: start
                name: Start
                type: START
            """;

    Instant now = Instant.parse("2026-12-06T10:00:00Z");
    final List<TaskExecutionRequested> dispatched = new CopyOnWriteArrayList<>();
    final List<String> topics = new CopyOnWriteArrayList<>();
    final List<InboundEvent> handed = new CopyOnWriteArrayList<>();
    final Map<String, TriggerPause> paused = new HashMap<>();
    Consumer<TaskExecutionRequested> worker = task -> { };
    WorkflowDefinition definition;
    InMemoryPollStateRepository states;
    PollingProperties properties;
    PollTriggers polls;
    InboundEventService inbound;

    @BeforeEach
    void setUp() throws Exception {
        EngineClock.set(Clock.fixed(now, ZoneOffset.UTC));
        definition = definition("");
        var definitions = mock(WorkflowDefinitionRepository.class);
        when(definitions.findAll()).thenAnswer(i -> List.of(definition));
        when(definitions.findById("guest-rows")).thenAnswer(i -> Optional.of(definition));
        var pauses = mock(TriggerPauseRepository.class);
        when(pauses.findAll()).thenAnswer(i -> paused);
        inbound = mock(InboundEventService.class);
        when(inbound.receiveForTrigger(eq("guest-rows"), eq("new-rows"), any())).thenAnswer(i -> {
            InboundEvent event = i.getArgument(2);
            handed.add(event);
            return new InboundEventService.Result(event.destination(), event.id(), event.source(),
                    List.of(receipt(event)), List.of());
        });
        DownstreamEventPublisher publisher = (event, topic) -> {
            dispatched.add((TaskExecutionRequested) event);
            topics.add(topic);
            worker.accept((TaskExecutionRequested) event);
        };
        states = new InMemoryPollStateRepository();
        properties = new PollingProperties();
        polls = new PollTriggers(definitions, pauses, inbound, publisher, states, properties,
                new DefaultListableBeanFactory().getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class));
    }

    @AfterEach
    void tearDown() {
        EngineClock.reset();
    }

    static WorkflowDefinition definition(String extra) throws Exception {
        return new YAMLMapper().readValue(DEFINITION.formatted(extra), WorkflowDefinition.class);
    }

    static EventReceipt receipt(InboundEvent event) {
        return new EventReceipt("k-" + event.id(), "trigger:guest-rows/new-rows", EventReceipt.Kind.TRIGGER,
                event.destination(), event.type(), event.source(), event.id(), EventReceipt.Outcome.STARTED, "guest-rows",
                "new-rows", "bk-" + event.id(), null, null, null, null, Instant.now());
    }

    void advance(Duration duration) {
        now = now.plus(duration);
        EngineClock.set(Clock.fixed(now, ZoneOffset.UTC));
    }

    /** The worker answers with these rows (sheet rows: id, guest, updated). */
    void answer(TaskExecutionRequested task, List<List<String>> rows, String cursor) {
        var items = new ArrayList<Map<String, Object>>();
        rows.forEach(row -> items.add(Map.of("id", row.getFirst(), "data", row)));
        var result = new HashMap<String, Object>();
        result.put("status", 200);
        result.put("items", items);
        result.put("cursor", cursor);
        result.put("found", rows.size());
        result.put("truncated", false);
        try {
            polls.onReply(new DetachedTaskReply(task.taskExecutionId(), StepExecutionStatus.COMPLETED,
                    List.of(new Variable("__pollResult", JSON.writeValueAsString(result))), null, false));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    void fail(TaskExecutionRequested task, String reason) {
        polls.onReply(new DetachedTaskReply(task.taskExecutionId(), StepExecutionStatus.ERROR, List.of(), reason, false));
    }

    PollState state() {
        return states.find("guest-rows", "new-rows").orElseThrow();
    }

    @Test
    void aDuePollIsDispatchedOnceAsADetachedHttpPollTaskWithItsRequestRendered() throws Exception {
        assertThat(polls.runOnce()).isEqualTo(1);
        assertThat(polls.runOnce()).as("in flight: not dispatched twice").isZero();

        var task = dispatched.getFirst();
        assertThat(DetachedTasks.ownerOf(task.taskExecutionId())).isEqualTo("poll");
        assertThat(task.taskId()).isEqualTo("http-poll@1");
        assertThat(task.stepId()).isEqualTo("new-rows");
        assertThat(task.workflowDefinitionId()).isEqualTo("guest-rows");
        assertThat(task.processId()).isNull();
        assertThat(topics).containsExactly("http-calls");
        var poll = JSON.readTree(task.variables().getFirst().value());
        assertThat(poll.path("request").path("connection").asText()).isEqualTo("sheets");
        assertThat(poll.path("request").path("query").path("since").asText()).isEqualTo("1970-01-01");
        assertThat(poll.path("request").path("auth").path("credential").asText()).isEqualTo("sheets-acme");
        assertThat(poll.path("itemId").asText()).isEqualTo("${item[0]}");
        assertThat(poll.path("maxItems").asInt()).isEqualTo(500);
        assertThat(polls.nextDueAt()).contains(now.plus(properties.getReplyTimeout()));
    }

    @Test
    void theFirstRunSkipsTheBacklogThenOnlyNewItemsStartAndTheCursorFeedsTheNextRequest() throws Exception {
        polls.runOnce();
        answer(dispatched.getLast(), List.of(List.of("B-1", "Ana", "2026-12-01")), "2026-12-01");
        assertThat(handed).isEmpty();
        assertThat(state().initialized()).isTrue();
        assertThat(state().nextRunAt()).isEqualTo(now.plus(Duration.ofMinutes(5)));

        advance(Duration.ofMinutes(4));
        assertThat(polls.runOnce()).as("not due yet").isZero();
        advance(Duration.ofMinutes(1));
        polls.runOnce();
        var second = JSON.readTree(dispatched.getLast().variables().getFirst().value());
        assertThat(second.path("request").path("query").path("since").asText()).isEqualTo("2026-12-01");
        assertThat(second.path("previousCursor").asText()).isEqualTo("2026-12-01");
        answer(dispatched.getLast(), List.of(List.of("B-1", "Ana", "2026-12-01"), List.of("B-2", "Bo", "2026-12-02")),
                "2026-12-02");

        assertThat(handed).extracting(InboundEvent::id).containsExactly("B-2");
        var event = handed.getFirst();
        assertThat(event.source()).isEqualTo("poll://guest-rows/new-rows");
        assertThat(event.type()).isEqualTo(PollTriggers.EVENT_TYPE);
        assertThat(event.data()).isEqualTo("[\"B-2\",\"Bo\",\"2026-12-02\"]");
        assertThat(state().cursor()).isEqualTo("2026-12-02");
        assertThat(state().lastStarted()).isEqualTo(1);
        assertThat(state().lastFound()).isEqualTo(2);

        advance(Duration.ofMinutes(5));
        polls.runOnce();
        answer(dispatched.getLast(), List.of(List.of("B-1", "Ana", "2026-12-01"), List.of("B-2", "Bo", "2026-12-02")),
                "2026-12-02");
        assertThat(handed).as("seen items start nothing").hasSize(1);
    }

    @Test
    void initialStartProcessesTheBacklog() throws Exception {
        definition = definition("initial: start");
        polls.runOnce();
        answer(dispatched.getLast(), List.of(List.of("B-1", "Ana", "2026-12-01"), List.of("B-2", "Bo", "2026-12-02")), null);
        assertThat(handed).extracting(InboundEvent::id).containsExactly("B-1", "B-2");
        assertThat(state().cursor()).isNull();
    }

    @Test
    void failuresBackOffExponentiallyBecomeAnIncidentAndASuccessResetsThem() {
        properties.setFailureThreshold(3);
        var waits = new ArrayList<Duration>();
        for (int i = 0; i < 5; i++) {
            polls.runOnce();
            fail(dispatched.getLast(), "HTTP_503: the sheet service is down");
            waits.add(Duration.between(now, state().nextRunAt()));
            assertThat(polls.failing(state())).isEqualTo(i + 1 >= 3);
            now = state().nextRunAt();
            EngineClock.set(Clock.fixed(now, ZoneOffset.UTC));
        }
        assertThat(waits).containsExactly(Duration.ofMinutes(5), Duration.ofMinutes(10), Duration.ofMinutes(20),
                Duration.ofMinutes(40), Duration.ofMinutes(40));
        assertThat(state().lastError()).isEqualTo("HTTP_503: the sheet service is down");
        assertThat(PollTriggerHealth.summary(state())).contains("FAILING 5×").contains("the sheet service is down");
        assertThat(new PollTriggerHealth(polls).health("guest-rows", "new-rows")).get()
                .extracting(h -> h.failing()).isEqualTo(true);

        polls.runOnce();
        answer(dispatched.getLast(), List.of(), null);
        assertThat(state().consecutiveFailures()).isZero();
        assertThat(state().lastOutcome()).isEqualTo(PollState.Outcome.OK);
        assertThat(polls.failing(state())).isFalse();
        assertThat(PollTriggerHealth.summary(state())).contains("OK: 0 found, 0 started");
    }

    @Test
    void aRunWithoutAnAnswerFailsAfterTheReplyTimeoutAndItsLateReplyIsIgnored() {
        polls.runOnce();
        var lost = dispatched.getLast();
        advance(properties.getReplyTimeout().plusSeconds(1));
        assertThat(polls.runOnce()).isZero();
        assertThat(state().lastOutcome()).isEqualTo(PollState.Outcome.FAILED);
        assertThat(state().lastError()).contains("no answer from an HTTP worker");
        assertThat(state().inFlight()).isFalse();

        answer(lost, List.of(List.of("B-9", "Late", "2026-12-09")), "2026-12-09");
        assertThat(state().cursor()).as("a late reply changes nothing").isNull();
        assertThat(state().consecutiveFailures()).isEqualTo(1);
    }

    @Test
    void theReasonOfAKafkaFailureArrivesAsALogLine() {
        polls.runOnce();
        var task = dispatched.getLast();
        polls.onLog(task.taskExecutionId(), MessageType.Error, "HTTP_FORBIDDEN_HOST: host is not allowed");
        fail(task, null);
        assertThat(state().lastError()).isEqualTo("HTTP_FORBIDDEN_HOST: host is not allowed");
        assertThat(state().consecutiveFailures()).isEqualTo(1);
    }

    @Test
    void aPausedTriggerOrAnInactiveWorkflowIsNotPolled() throws Exception {
        paused.put(TriggerPause.keyOf("guest-rows", "new-rows"), new TriggerPause(TriggerPause.keyOf("guest-rows", "new-rows"), now, "ops"));
        assertThat(polls.runOnce()).isZero();
        paused.clear();
        definition = definition.withDeclaredStatus(io.mateu.workflow.domain.aggregates.WorkflowStatus.DISABLED);
        assertThat(polls.runOnce()).isZero();
        assertThat(dispatched).isEmpty();
    }

    @Test
    void aHandOverThatFailsKeepsWhatWasHandedAndRetriesTheRestOnTheNextRun() throws Exception {
        definition = definition("initial: start");
        when(inbound.receiveForTrigger(eq("guest-rows"), eq("new-rows"), any())).thenAnswer(i -> {
            InboundEvent event = i.getArgument(2);
            if (event.id().equals("B-2")) {
                throw new IllegalStateException("broker down");
            }
            handed.add(event);
            return new InboundEventService.Result(event.destination(), event.id(), event.source(), List.of(receipt(event)), List.of());
        });
        polls.runOnce();
        answer(dispatched.getLast(), List.of(List.of("B-1", "A", "1"), List.of("B-2", "B", "2")), "2");
        assertThat(state().lastOutcome()).isEqualTo(PollState.Outcome.FAILED);
        assertThat(state().cursor()).as("the cursor does not move past what was not handed over").isNull();
        assertThat(states.seen("guest-rows", "new-rows", List.of(PollTriggers.itemKey("B-1"), PollTriggers.itemKey("B-2"))))
                .containsExactly(PollTriggers.itemKey("B-1"));
    }

    @Test
    void aPublishThatThrowsFailsTheRunAndRunNowMakesItDue() {
        DownstreamEventPublisher refusing = (event, topic) -> {
            throw new IllegalStateException("broker unavailable");
        };
        var definitions = mock(WorkflowDefinitionRepository.class);
        when(definitions.findAll()).thenAnswer(i -> List.of(definition));
        var pauses = mock(TriggerPauseRepository.class);
        when(pauses.findAll()).thenReturn(Map.of());
        var refused = new PollTriggers(definitions, pauses, inbound, refusing, states, properties, null);
        refused.runOnce();
        assertThat(state().lastError()).contains("could not dispatch the poll").contains("broker unavailable");
        assertThat(state().nextRunAt()).isAfter(now);

        assertThat(refused.runNow("guest-rows", "new-rows")).isTrue();
        assertThat(state().nextRunAt()).isEqualTo(now);
        assertThat(refused.runNow("guest-rows", "unknown")).isFalse();
    }
}
