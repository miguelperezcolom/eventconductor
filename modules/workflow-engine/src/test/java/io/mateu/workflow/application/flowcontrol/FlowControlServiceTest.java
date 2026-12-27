package io.mateu.workflow.application.flowcontrol;

import org.junit.jupiter.api.parallel.Isolated;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.application.services.IngressRouter;
import io.mateu.workflow.application.usecases.process.cancel.CancelProcessCommand;
import io.mateu.workflow.application.usecases.process.cancel.CancelProcessUseCase;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StartPolicy;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.infra.out.memory.InMemoryFlowControlStore;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.time.EngineClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.mateu.workflow.application.flowcontrol.FlowControlService.Outcome.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
// Changes JVM-wide state (the engine clock, system properties or logging), so it runs with no other test class.
@Isolated
public class FlowControlServiceTest {

    static final Instant T0 = Instant.parse("2026-10-19T10:00:00Z");

    InMemoryFlowControlStore store;
    ProcessRepository processes;
    CancelProcessUseCase cancel;
    IngressRouter router;
    WorkflowMetrics metrics;
    FlowControlService service;
    List<FlowStart> started;
    List<ProcessCreationRequested> routed;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        at(T0);
        store = new InMemoryFlowControlStore();
        processes = mock(ProcessRepository.class);
        when(processes.findById(anyString())).thenReturn(Optional.empty());
        when(processes.findByBusinessKey(anyString())).thenReturn(Optional.empty());
        cancel = mock(CancelProcessUseCase.class);
        router = mock(IngressRouter.class);
        routed = new ArrayList<>();
        doAnswer(inv -> routed.add(inv.getArgument(0))).when(router).route(any());
        metrics = mock(WorkflowMetrics.class);
        ObjectProvider<CancelProcessUseCase> cancelProvider = mock(ObjectProvider.class);
        when(cancelProvider.getObject()).thenReturn(cancel);
        ObjectProvider<IngressRouter> routerProvider = mock(ObjectProvider.class);
        when(routerProvider.getObject()).thenReturn(router);
        service = new FlowControlService(store, processes, cancelProvider, routerProvider, metrics);
        started = new ArrayList<>();
    }

    @AfterEach
    void tearDown() {
        EngineClock.reset();
    }

    static void at(Instant instant) {
        EngineClock.set(Clock.fixed(instant, ZoneOffset.UTC));
    }

    FlowStart start(StartPolicy policy, String key, String businessKey, Map<String, String> variables) {
        return new FlowStart(FlowStart.startScope("wf"), key, "wf", businessKey, variables, AuthorizationContext.SYSTEM,
                FlowStart.START, null, policy, false);
    }

    FlowControlService.Decision admit(FlowStart start) {
        return service.admit(start, s -> {
            started.add(s);
            return new FlowControlService.Started("p-" + s.businessKey(), s.businessKey());
        }, FlowControlService.Mode.DEFAULT);
    }

    @Test
    void aDebounceKeepsTheLastStartAndReleasesItAfterTheQuietPeriod() {
        var policy = new StartPolicy("${k}", "PT30S", null, null);
        assertThat(admit(start(policy, "a", "bk-1", Map.of("n", "1"))).outcome()).isEqualTo(DEBOUNCED);
        at(T0.plusSeconds(20));
        var second = admit(start(policy, "a", "bk-2", Map.of("n", "2")));
        assertThat(second.outcome()).isEqualTo(DEBOUNCED);
        assertThat(second.dueAt()).isEqualTo(java.time.LocalDateTime.ofInstant(T0.plusSeconds(50), ZoneOffset.UTC));
        assertThat(store.pending(FlowControlStore.Kind.DEBOUNCE)).isEqualTo(1);
        assertThat(service.nextDueAt()).contains(second.dueAt());

        at(T0.plusSeconds(49));
        assertThat(service.releaseDue()).isZero();
        at(T0.plusSeconds(50));
        assertThat(service.releaseDue()).isEqualTo(1);
        assertThat(routed).singleElement().satisfies(creation -> {
            assertThat(creation.businessKey()).isEqualTo("bk-2");
            assertThat(creation.variables()).extracting(io.mateu.workflow.dtos.Variable::name, io.mateu.workflow.dtos.Variable::value)
                    .containsExactlyInAnyOrder(org.assertj.core.groups.Tuple.tuple("n", "2"),
                            org.assertj.core.groups.Tuple.tuple(FlowStart.FOLDED_STARTS_VARIABLE, "2"),
                            org.assertj.core.groups.Tuple.tuple(FlowStart.FIRST_START_AT_VARIABLE, "2026-10-19T10:00"));
        });
        assertThat(store.pending(FlowControlStore.Kind.DEBOUNCE)).isZero();
        assertThat(started).isEmpty();
    }

    @Test
    void aThrottleQueuesFifoAndReleasesWindowByWindow() {
        var policy = new StartPolicy(null, null, new StartPolicy.Throttle(2, "PT1M", null), null);
        var outcomes = new ArrayList<FlowControlService.Outcome>();
        for (int i = 1; i <= 5; i++) {
            outcomes.add(admit(start(policy, "", "bk-" + i, Map.of())).outcome());
        }
        assertThat(outcomes).containsExactly(STARTED, STARTED, THROTTLED, THROTTLED, THROTTLED);
        assertThat(store.pending(FlowControlStore.Kind.THROTTLE)).isEqualTo(3);

        at(T0.plusSeconds(30));
        assertThat(service.releaseDue()).isZero();
        at(T0.plusSeconds(60));
        assertThat(service.releaseDue()).isEqualTo(2);
        assertThat(routed).extracting(ProcessCreationRequested::businessKey).containsExactly("bk-3", "bk-4");
        // A new start waits behind the one still queued.
        assertThat(admit(start(policy, "", "bk-6", Map.of())).outcome()).isEqualTo(THROTTLED);
        at(T0.plusSeconds(120));
        service.releaseDue();
        assertThat(routed).extracting(ProcessCreationRequested::businessKey).containsExactly("bk-3", "bk-4", "bk-5", "bk-6");
    }

    @Test
    void aThrottleThatDropsAndASynchronousCallerAreNeverQueued() {
        var drop = new StartPolicy(null, null, new StartPolicy.Throttle(1, "PT1M", "drop"), null);
        assertThat(admit(start(drop, "", "a", Map.of())).outcome()).isEqualTo(STARTED);
        var dropped = admit(start(drop, "", "b", Map.of()));
        assertThat(dropped.outcome()).isEqualTo(DROPPED);
        assertThat(dropped.dueAt()).isEqualTo(java.time.LocalDateTime.ofInstant(T0.plusSeconds(60), ZoneOffset.UTC));

        var queue = new StartPolicy("${x}", "PT5S", new StartPolicy.Throttle(1, "PT1M", "queue"), null);
        var first = service.admit(start(queue, "k", "c", Map.of()), s -> new FlowControlService.Started(null, "c"),
                FlowControlService.Mode.IMMEDIATE_ONLY);
        assertThat(first.outcome()).isEqualTo(STARTED);   // no debounce for a synchronous caller
        var second = service.admit(start(queue, "k", "d", Map.of()), s -> new FlowControlService.Started(null, "d"),
                FlowControlService.Mode.IMMEDIATE_ONLY);
        assertThat(second.outcome()).isEqualTo(DROPPED);
        assertThat(store.pending(FlowControlStore.Kind.THROTTLE)).isZero();
    }

    @Test
    void aSingletonSkipsWhileTheLastStartRunsAndReplacesWhenAskedTo() {
        var skip = new StartPolicy("${a}", null, null, "skip");
        var running = Process.builder().id("p-bk-1").businessKey("bk-1").status(ProcessStatus.RUNNING).build();
        when(processes.findById("p-bk-1")).thenReturn(Optional.of(running));
        assertThat(admit(start(skip, "a1", "bk-1", Map.of())).outcome()).isEqualTo(STARTED);
        var skipped = admit(start(skip, "a1", "bk-2", Map.of()));
        assertThat(skipped.outcome()).isEqualTo(SKIPPED);
        assertThat(skipped.processId()).isEqualTo("p-bk-1");
        assertThat(admit(start(skip, "a2", "bk-3", Map.of())).outcome()).isEqualTo(STARTED);

        when(processes.findById("p-bk-1")).thenReturn(Optional.of(running.withStatus(ProcessStatus.COMPLETED)));
        assertThat(admit(start(skip, "a1", "bk-4", Map.of())).outcome()).isEqualTo(STARTED);

        var replace = new StartPolicy("${a}", null, null, "replace");
        var holder = Process.builder().id("p-r-1").businessKey("r-1").status(ProcessStatus.RUNNING).build();
        when(processes.findById("p-r-1")).thenReturn(Optional.of(holder));
        assertThat(admit(start(replace, "s", "r-1", Map.of())).outcome()).isEqualTo(STARTED);
        assertThat(admit(start(replace, "s", "r-2", Map.of())).outcome()).isEqualTo(REPLACED);
        verify(cancel).handle(new CancelProcessCommand("p-r-1"));
    }

    @Test
    void aStartNotCreatedYetCountsAsRunningForItsGrace() {
        var skip = new StartPolicy(null, null, null, "skip");
        service.admit(start(skip, "", "late-1", Map.of()), s -> new FlowControlService.Started(null, "late-1"),
                FlowControlService.Mode.DEFAULT);
        assertThat(admit(start(skip, "", "late-2", Map.of())).outcome()).isEqualTo(SKIPPED);
        at(T0.plus(Duration.ofMinutes(6)));
        assertThat(admit(start(skip, "", "late-3", Map.of())).outcome()).isEqualTo(STARTED);
    }

    @Test
    void aQueuedStartStillHonoursItsSingletonWhenReleased() {
        var policy = new StartPolicy(null, null, new StartPolicy.Throttle(1, "PT1M", null), "skip");
        var running = Process.builder().id("p-q-1").businessKey("q-1").status(ProcessStatus.RUNNING).build();
        when(processes.findById("p-q-1")).thenReturn(Optional.of(running));
        assertThat(admit(start(policy, "", "q-1", Map.of())).outcome()).isEqualTo(STARTED);
        // The singleton is asked first: while q-1 runs, a second start is skipped, not queued.
        assertThat(admit(start(policy, "", "q-2", Map.of())).outcome()).isEqualTo(SKIPPED);
        when(processes.findById("p-q-1")).thenReturn(Optional.of(running.withStatus(ProcessStatus.ERROR)));
        assertThat(admit(start(policy, "", "q-3", Map.of())).outcome()).isEqualTo(THROTTLED);
        at(T0.plusSeconds(60));
        assertThat(service.releaseDue()).isEqualTo(1);
        assertThat(routed).extracting(ProcessCreationRequested::businessKey).containsExactly("q-3");
    }

    @Test
    void aThrottledStartWithoutABusinessKeyGetsOne() {
        var policy = new StartPolicy(null, null, new StartPolicy.Throttle(1, "PT1M", null), null);
        admit(start(policy, "", null, Map.of()));
        var queued = admit(start(policy, "", null, Map.of()));
        assertThat(queued.outcome()).isEqualTo(THROTTLED);
        assertThat(queued.businessKey()).startsWith("wf-flow-");
    }

    @Test
    void keysAreRenderedOverTheVariablesAndRefusedWhenEmpty() {
        var policy = new StartPolicy("${customerId}-${region}", null, null, "skip");
        assertThat(FlowKeys.overVariables(policy, "wf", "bk", Map.of("customerId", "c1", "region", "eu"))).isEqualTo("c1-eu");
        assertThat(FlowKeys.overVariables(new StartPolicy(null, null, null, "skip"), "wf", "bk", Map.of())).isEmpty();
        assertThat(FlowKeys.overVariables(new StartPolicy("${workflowId}/${businessKey}", null, null, "skip"), "wf", "bk",
                null)).isEqualTo("wf/bk");
        assertThatThrownBy(() -> FlowKeys.overVariables(new StartPolicy("${missing}", null, null, "skip"), "wf", "bk", Map.of()))
                .isInstanceOf(FlowKeys.UnrenderableKeyException.class);
        assertThatThrownBy(() -> FlowKeys.render(new StartPolicy("${(}", null, null, "skip"), Map.of()))
                .isInstanceOf(FlowKeys.UnrenderableKeyException.class);
        assertThat(FlowControlService.keyId("start:wf", "a")).hasSize(64).isNotEqualTo(FlowControlService.keyId("start:wf", "b"));
        assertThat(FlowControlService.Outcome.REPLACED.started()).isTrue();
        assertThat(FlowControlService.Outcome.SKIPPED.started()).isFalse();
    }

    @Test
    void maxWaitStopsAKeyThatKeepsChangingFromPostponingItsStartForever() {
        var policy = new StartPolicy("${k}", "PT30S", null, null, "PT1M");
        admit(start(policy, "a", "bk-1", Map.of()));
        at(T0.plusSeconds(25));
        admit(start(policy, "a", "bk-2", Map.of()));
        at(T0.plusSeconds(50));
        var capped = admit(start(policy, "a", "bk-3", Map.of()));
        assertThat(capped.dueAt()).isEqualTo(java.time.LocalDateTime.ofInstant(T0.plusSeconds(60), ZoneOffset.UTC));

        at(T0.plusSeconds(59));
        assertThat(service.releaseDue()).isZero();
        at(T0.plusSeconds(60));
        assertThat(service.releaseDue()).isEqualTo(1);
        assertThat(routed).extracting(ProcessCreationRequested::businessKey).containsExactly("bk-3");
    }

    @Test
    void maxWaitEqualToTheDebounceIsAFixedWindowFromTheFirstStart() {
        var policy = new StartPolicy("${k}", "PT10S", null, null, "PT10S");
        admit(start(policy, "a", "bk-1", Map.of()));
        at(T0.plusSeconds(9));
        var second = admit(start(policy, "a", "bk-2", Map.of()));
        assertThat(second.dueAt()).isEqualTo(java.time.LocalDateTime.ofInstant(T0.plusSeconds(10), ZoneOffset.UTC));
    }

    @Test
    void aStartThatCannotGoOutStaysWaitingAndDoesNotHoldTheOtherKeysBack() {
        var policy = new StartPolicy("${k}", "PT10S", null, null);
        admit(start(policy, "bad", "bk-bad", Map.of()));
        at(T0.plusSeconds(1));
        admit(start(policy, "good", "bk-good", Map.of()));
        doThrow(new io.mateu.workflow.application.out.BrokerUnavailableException("away")).doAnswer(inv -> routed.add(inv.getArgument(0))).when(router).route(any());

        at(T0.plusSeconds(11));
        assertThat(service.releaseDue()).isEqualTo(1);
        assertThat(routed).extracting(ProcessCreationRequested::businessKey).containsExactly("bk-good");
        assertThat(store.pending(FlowControlStore.Kind.DEBOUNCE)).isEqualTo(1);

        assertThat(service.releaseDue()).isEqualTo(1);
        assertThat(routed).extracting(ProcessCreationRequested::businessKey).containsExactly("bk-good", "bk-bad");
        assertThat(store.pending(FlowControlStore.Kind.DEBOUNCE)).isZero();
    }

    @Test
    void aVariableTheStartAlreadyHasIsNotOverwrittenByWhatTheDebounceTellsIt() {
        var policy = new StartPolicy("${k}", "PT10S", null, null);
        admit(start(policy, "a", "bk-1", Map.of(FlowStart.FOLDED_STARTS_VARIABLE, "mine")));
        at(T0.plusSeconds(10));
        service.releaseDue();
        assertThat(routed.getFirst().variables()).filteredOn(v -> FlowStart.FOLDED_STARTS_VARIABLE.equals(v.name()))
                .singleElement().satisfies(v -> assertThat(v.value()).isEqualTo("mine"));
    }

    /** Without a key there was nothing to know the last start by, and the next one started beside it. */
    @Test
    void aSingletonKnowsADebouncedStartThatCameWithoutABusinessKey() {
        var policy = new StartPolicy("${k}", "PT10S", null, "skip");
        assertThat(admit(start(policy, "a", null, Map.of())).businessKey()).startsWith("wf-flow-");
        at(T0.plusSeconds(10));
        service.releaseDue();
        assertThat(routed).hasSize(1);
        var key = routed.getFirst().businessKey();
        when(processes.findByBusinessKey(key)).thenReturn(Optional.of(Process.builder().id("p").businessKey(key)
                .status(ProcessStatus.RUNNING).build()));

        at(T0.plusSeconds(11));
        admit(start(policy, "a", null, Map.of()));
        at(T0.plusSeconds(30));
        service.releaseDue();

        assertThat(routed).as("the first one is still running").hasSize(1);
        verify(metrics).flowControlDecision(any(), any(), eq("skipped"));
    }

    @Test
    void aSingletonFollowsARunThatContinuedAsNew() {
        var skip = new StartPolicy("${a}", null, null, "skip");
        assertThat(admit(start(skip, "a", "bk-1", Map.of())).outcome()).isEqualTo(STARTED);
        var first = Process.builder().id("p-bk-1").businessKey("bk-1").status(ProcessStatus.COMPLETED)
                .continuedAsProcessId("p-2").build();
        when(processes.findById("p-bk-1")).thenReturn(Optional.of(first));
        var next = Process.builder().id("p-2").businessKey("bk-1").status(ProcessStatus.RUNNING).build();
        when(processes.findById("p-2")).thenReturn(Optional.of(next));

        var skipped = admit(start(skip, "a", "bk-2", Map.of()));
        assertThat(skipped.outcome()).isEqualTo(SKIPPED);
        assertThat(skipped.processId()).isEqualTo("p-2");

        when(processes.findById("p-2")).thenReturn(Optional.of(next.withStatus(ProcessStatus.COMPLETED)));
        assertThat(admit(start(skip, "a", "bk-3", Map.of())).outcome()).isEqualTo(STARTED);
    }

    /** A crash is not an exception: nothing is undone. {@code Error} stands for the process dying there. */
    static class Crash extends Error {
    }

    /** What is still waiting when the node dies is what the next one releases. */
    public static void aStartSurvivesTheNodeDyingWhileItIsReleased(FlowControlStore store) {
        at(T0);
        var processes = mock(ProcessRepository.class);
        when(processes.findById(any())).thenReturn(Optional.empty());
        when(processes.findByBusinessKey(any())).thenReturn(Optional.empty());
        var router = mock(IngressRouter.class);
        @SuppressWarnings("unchecked") ObjectProvider<IngressRouter> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(router);
        var service = new FlowControlService(store, processes, null, provider, mock(WorkflowMetrics.class));
        var debounce = new StartPolicy("${k}", "PT10S", null, "skip");
        var throttle = new StartPolicy("${k}", null, new StartPolicy.Throttle(1, "PT10S", null), null);
        FlowControlService.Starter direct = s -> new FlowControlService.Started(null, s.businessKey());
        service.admit(new FlowStart("s", "d", "wf", null, Map.of(), AuthorizationContext.SYSTEM, FlowStart.START, null,
                debounce, false), direct, FlowControlService.Mode.DEFAULT);
        for (var key : List.of("t-1", "t-2")) {
            service.admit(new FlowStart("s", "t", "wf", key, Map.of(), AuthorizationContext.SYSTEM, FlowStart.START, null,
                    throttle, false), direct, FlowControlService.Mode.DEFAULT);
        }
        at(T0.plusSeconds(20));
        doThrow(new Crash()).when(router).route(any());
        for (int i = 0; i < 2; i++) {
            try {
                service.releaseDue();
            } catch (Crash died) {
                // The next node goes on.
            }
        }
        var routed = new ArrayList<ProcessCreationRequested>();
        doAnswer(inv -> routed.add(inv.getArgument(0))).when(router).route(any());
        service.releaseDue();

        assertThat(routed).extracting(ProcessCreationRequested::businessKey).hasSize(2).contains("t-2")
                .anyMatch(key -> key.startsWith("wf-flow-"));
        assertThat(service.releaseDue()).isZero();
        assertThat(store.pending(FlowControlStore.Kind.DEBOUNCE) + store.pending(FlowControlStore.Kind.THROTTLE)).isZero();
    }

    @Test
    void aStartSurvivesTheNodeDyingWhileItIsReleased() {
        aStartSurvivesTheNodeDyingWhileItIsReleased(store);
    }

    /** The values cannot be opened while {@code true}: the key they were sealed with is not configured. */
    private java.util.concurrent.atomic.AtomicBoolean theKeyIsAway() {
        var away = new java.util.concurrent.atomic.AtomicBoolean(true);
        var protection = mock(io.mateu.workflow.application.services.VariableProtection.class, RETURNS_DEEP_STUBS);
        when(protection.sealDtos(any(), any())).thenAnswer(inv -> inv.getArgument(0));
        when(protection.openDtos(any())).thenAnswer(inv -> {
            List<io.mateu.workflow.dtos.Variable> variables = inv.getArgument(0);
            if (away.get() && variables.stream().anyMatch(v -> v.value().equals("sealed"))) {
                throw new IllegalStateException("no key to open it with");
            }
            return variables;
        });
        service.setProtection(protection);
        return away;
    }

    @Test
    void aQueuedStartThatCannotBeReadLeavesTheQueueAndComesBackToItsPlace() {
        var away = theKeyIsAway();
        var policy = new StartPolicy(null, null, new StartPolicy.Throttle(1, "PT1M", null), null);
        admit(start(policy, "", "bk-1", Map.of()));
        assertThat(admit(start(policy, "", "bk-2", Map.of("n", "sealed"))).outcome()).isEqualTo(THROTTLED);
        at(T0.plusSeconds(60));
        assertThat(service.releaseDue()).isZero();
        verify(metrics).flowControlDecision("wf", FlowStart.startScope("wf"), "unreadable");

        // There is room, and nobody in the queue: a caller that cannot wait is started, and so is any other.
        assertThat(service.admit(start(policy, "", "bk-3", Map.of()), s -> new FlowControlService.Started(null, "bk-3"),
                FlowControlService.Mode.IMMEDIATE_ONLY).outcome()).isEqualTo(STARTED);
        at(T0.plusSeconds(125));
        assertThat(admit(start(policy, "", "bk-4", Map.of())).outcome()).isEqualTo(STARTED);
        // The ones queued meanwhile do not take its number.
        assertThat(admit(start(policy, "", "bk-5", Map.of())).outcome()).isEqualTo(THROTTLED);
        assertThat(store.pending(FlowControlStore.Kind.THROTTLE_ASIDE)).isEqualTo(1);

        away.set(false);
        for (int minute = 4; minute < 12; minute++) {
            at(T0.plusSeconds(60 * minute));
            service.releaseDue();
        }
        assertThat(routed).extracting(ProcessCreationRequested::businessKey).containsExactlyInAnyOrder("bk-5", "bk-2");
        assertThat(store.nextDueAt()).isEmpty();
    }

    @Test
    void aStartThatComesBackGoesBeforeTheOnesQueuedAfterIt() {
        var away = theKeyIsAway();
        var policy = new StartPolicy(null, null, new StartPolicy.Throttle(1, "PT10M", null), null);
        admit(start(policy, "", "bk-1", Map.of()));
        admit(start(policy, "", "bk-2", Map.of("n", "sealed")));
        at(T0.plus(Duration.ofMinutes(10)));
        service.releaseDue();
        admit(start(policy, "", "bk-3", Map.of()));
        admit(start(policy, "", "bk-4", Map.of()));
        away.set(false);
        at(T0.plus(Duration.ofMinutes(20)));
        assertThat(service.releaseDue()).isEqualTo(1);
        assertThat(routed).extracting(ProcessCreationRequested::businessKey).containsExactly("bk-2");
        at(T0.plus(Duration.ofMinutes(30)));
        service.releaseDue();
        assertThat(routed).extracting(ProcessCreationRequested::businessKey).containsExactly("bk-2", "bk-4");
    }

    /** A node of an earlier version numbers the next start without counting the one set aside, and saves by that id. */
    @Test
    void aStartSetAsideIsNotOverwrittenByANodeThatDoesNotKnowOfIt() {
        var away = theKeyIsAway();
        var policy = new StartPolicy(null, null, new StartPolicy.Throttle(1, "PT10M", null), null);
        admit(start(policy, "", "bk-1", Map.of()));
        admit(start(policy, "", "bk-2", Map.of("n", "sealed")));
        var key = FlowControlService.keyId(FlowStart.startScope("wf"), "");
        var queued = store.withKey(key, null, null, tx -> tx.queued().getFirst());
        at(T0.plus(Duration.ofMinutes(10)));
        service.releaseDue();
        store.withKey(key, null, null, tx -> {
            assertThat(tx.queued()).isEmpty();
            tx.savePending(new FlowControlStore.Pending(queued.id(), key, FlowControlStore.Kind.THROTTLE, "wf",
                    queued.requestJson().replace("bk-2", "bk-3").replace("sealed", "open"), queued.dueAt(), queued.enqueuedAt(), 1));
            return null;
        });
        away.set(false);
        for (int i = 2; i < 5; i++) {
            at(T0.plus(Duration.ofMinutes(10 * i)));
            service.releaseDue();
        }
        assertThat(routed).extracting(ProcessCreationRequested::businessKey).containsExactlyInAnyOrder("bk-2", "bk-3");
        assertThat(store.nextDueAt()).isEmpty();
    }

    /** Each refusal begins the release again: a pass deals with a few, and leaves the rest of the key for the next one. */
    @Test
    void manyRefusedStartsAreSetAsideAFewAtATimeAndAllComeBack() {
        var refusing = new java.util.concurrent.atomic.AtomicBoolean(true);
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(inv -> {
            asked.incrementAndGet();
            if (refusing.get()) {
                throw new io.mateu.workflow.application.out.UnknownWorkflowDefinitionException("wf");
            }
            return routed.add(inv.getArgument(0));
        }).when(router).route(any());
        var policy = new StartPolicy(null, null, new StartPolicy.Throttle(100, "PT1M", null), null);
        for (int i = 1; i <= 150; i++) {
            admit(start(policy, "", "bk-" + i, Map.of()));
        }
        for (var minutes : List.of(1, 10)) { // the first time, and when all of them are due again at once
            at(T0.plusSeconds(60L * minutes));
            asked.set(0);
            assertThat(service.releaseDue()).isZero();
            assertThat(asked.get()).as("in one pass").isEqualTo(20);
            service.releaseDue();
            service.releaseDue();
            assertThat(store.pending(FlowControlStore.Kind.THROTTLE_ASIDE)).isEqualTo(50);
            assertThat(store.pending(FlowControlStore.Kind.THROTTLE)).isZero();
        }
        refusing.set(false);
        at(T0.plusSeconds(60 * 20));
        for (int pass = 0; pass < 4; pass++) {
            service.releaseDue();
        }
        assertThat(routed).extracting(ProcessCreationRequested::businessKey).containsExactlyElementsOf(
                java.util.stream.IntStream.rangeClosed(101, 150).mapToObj(i -> "bk-" + i).toList());
    }

    /** Its workflow is gone, say: refused at each try, it neither holds the queue nor is lost. */
    @Test
    void aQueuedStartThatIsRefusedLetsTheOthersGoAndIsTriedAgainLater() {
        var refusing = new java.util.concurrent.atomic.AtomicBoolean(true);
        doAnswer(inv -> {
            ProcessCreationRequested creation = inv.getArgument(0);
            if (refusing.get() && creation.businessKey().equals("bk-2")) {
                throw new io.mateu.workflow.application.out.UnknownWorkflowDefinitionException("wf");
            }
            return routed.add(creation);
        }).when(router).route(any());
        var policy = new StartPolicy(null, null, new StartPolicy.Throttle(1, "PT1M", null), null);
        for (int i = 1; i <= 3; i++) {
            admit(start(policy, "", "bk-" + i, Map.of()));
        }
        at(T0.plusSeconds(60));
        assertThat(service.releaseDue()).isEqualTo(1);
        assertThat(routed).extracting(ProcessCreationRequested::businessKey).containsExactly("bk-3");
        assertThat(store.pending(FlowControlStore.Kind.THROTTLE_ASIDE)).isEqualTo(1);
        verify(metrics).flowControlDecision("wf", FlowStart.startScope("wf"), "refused");

        at(T0.plusSeconds(400));
        assertThat(service.releaseDue()).as("refused again").isZero();
        assertThat(store.pending(FlowControlStore.Kind.THROTTLE_ASIDE)).isEqualTo(1);
        refusing.set(false);
        at(T0.plusSeconds(800));
        assertThat(service.releaseDue()).isEqualTo(1);
        assertThat(routed).extracting(ProcessCreationRequested::businessKey).containsExactly("bk-3", "bk-2");
        assertThat(store.nextDueAt()).isEmpty();
    }

    @Test
    void aDebouncedStartThatIsRefusedLeavesTheKeyToTheNext() {
        doThrow(new io.mateu.workflow.application.out.UnknownWorkflowDefinitionException("wf"))
                .doAnswer(inv -> routed.add(inv.getArgument(0))).when(router).route(any());
        var policy = new StartPolicy("${k}", "PT30S", null, null);
        admit(start(policy, "a", "bk-1", Map.of()));
        at(T0.plusSeconds(30));
        assertThat(service.releaseDue()).isZero();
        assertThat(store.pending(FlowControlStore.Kind.DEBOUNCE_ASIDE)).isEqualTo(1);
        admit(start(policy, "a", "bk-2", Map.of()));
        at(T0.plusSeconds(60));
        assertThat(service.releaseDue()).isEqualTo(1);
        at(T0.plusSeconds(330));
        assertThat(service.releaseDue()).isEqualTo(1);
        assertThat(routed).extracting(ProcessCreationRequested::businessKey).containsExactly("bk-2", "bk-1");
    }

    @Test
    void aDebouncedStartThatCannotBeReadIsNotTheOneThatComesNext() {
        var away = theKeyIsAway();
        var policy = new StartPolicy("${k}", "PT30S", null, null, "PT1M");
        admit(start(policy, "a", "bk-1", Map.of("n", "sealed")));
        at(T0.plusSeconds(30));
        assertThat(service.releaseDue()).isZero();

        at(T0.plusSeconds(100));
        var next = admit(start(policy, "a", "bk-2", Map.of("n", "2")));
        assertThat(next.dueAt()).as("a quiet period of its own")
                .isEqualTo(java.time.LocalDateTime.ofInstant(T0.plusSeconds(130), ZoneOffset.UTC));
        at(T0.plusSeconds(130));
        assertThat(service.releaseDue()).isEqualTo(1);
        assertThat(routed).extracting(ProcessCreationRequested::businessKey).containsExactly("bk-2");
        assertThat(routed.getFirst().variables()).contains(new io.mateu.workflow.dtos.Variable(FlowStart.FOLDED_STARTS_VARIABLE, "1"));

        at(T0.plusSeconds(330));
        assertThat(service.releaseDue()).as("still without the key").isZero();
        away.set(false);
        at(T0.plusSeconds(630));
        assertThat(service.releaseDue()).isEqualTo(1);
        assertThat(routed).extracting(ProcessCreationRequested::businessKey).containsExactly("bk-2", "bk-1");
        assertThat(store.nextDueAt()).isEmpty();
    }
}
