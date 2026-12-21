package io.mateu.workflow.application.httpworkers;

import io.mateu.workflow.application.out.UpstreamEventPublisher;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.StepsInjected;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.dtos.events.integration.TaskLogEmitted;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import io.mateu.workflow.dtos.events.integration.TaskStatusChanged;
import io.mateu.workflow.infra.out.memory.InMemoryHttpTaskQueue;
import io.mateu.workflow.input.InputLimits;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The worker side of the queue: leases, replies turned into the engine's events, and every refusal. */
class HttpTaskServiceTest {

    MutableClock clock = new MutableClock(Instant.parse("2026-10-18T10:00:00Z"));
    InMemoryHttpTaskQueue queue = new InMemoryHttpTaskQueue();
    /** The worker's replies, as the engine gets them. */
    List<DomainEvent> published = new ArrayList<>();
    /** What activations reported (2.49): RUNNING for the holder, and a redelivery's log line before it. */
    List<DomainEvent> reports = new ArrayList<>();
    boolean engineDown;
    UpstreamEventPublisher upstream = event -> {
        if (engineDown) {
            throw new IllegalStateException("engine down");
        }
        (isActivationReport(event) ? reports : published).add(event);
    };

    static boolean isActivationReport(DomainEvent event) {
        return event instanceof TaskStatusChanged changed && changed.status() == TaskStatus.RUNNING
                || event instanceof TaskLogEmitted line && line.message().startsWith("Task redelivered to worker");
    }
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    HttpWorkerMetrics metrics = new HttpWorkerMetrics(() -> registry);
    HttpTaskSignal signal = new HttpTaskSignal();
    HttpTaskInbox inbox = new HttpTaskInbox(queue, signal, metrics, clock);
    HttpTaskService service = new HttpTaskService(queue, upstream, metrics, clock);

    private void dispatch(String id, int attempt) {
        inbox.dispatched(new TaskExecutionRequested(id, "p-" + id, "wd", "charge", "",
                List.of(new Variable("amount", "42")), attempt), "payments");
    }

    private HttpTask lease(String workerId) {
        return service.claim(workerId, List.of("payments"), 1, Duration.ofSeconds(60)).get(0);
    }

    /** The token of the task's current lease: what its holder answers with. */
    private String token(String id) {
        return queue.find(id).map(HttpTask::leaseToken).orElse("none");
    }

    private double counter(String name, String tag, String value) {
        var counter = registry.find("eventconductor.workers.http." + name).tag(tag, value).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    void completingSendsTheEngineACompletionWithTheAttemptAndRemovesTheTask() {
        dispatch("se-1", 3);
        var task = lease("w1");
        assertThat(task.attempt()).isEqualTo(3);

        var variables = new LinkedHashMap<String, Object>();
        variables.put("chargeId", "ch-1");
        variables.put("total", 42.5);
        variables.put("lines", List.of(Map.of("sku", "A")));
        variables.put("none", null);
        service.complete("se-1", token("se-1"), 3, variables);

        assertThat(published).hasSize(1);
        var reply = (TaskStatusChanged) published.get(0);
        assertThat(reply.taskExecutionId()).isEqualTo("se-1");
        assertThat(reply.status()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(reply.processId()).isEqualTo("p-se-1");
        assertThat(reply.attempt()).isEqualTo(3);
        assertThat(reply.nonRetryable()).isFalse();
        assertThat(reply.variables()).containsExactly(new Variable("chargeId", "ch-1"), new Variable("total", "42.5"),
                new Variable("lines", "[{\"sku\":\"A\"}]"), new Variable("none", null));
        assertThat(queue.find("se-1")).isEmpty();
        assertThat(counter("replies", "outcome", "completed")).isEqualTo(1);
        assertThat(counter("enqueued", "topic", "payments")).isEqualTo(1);
        assertThat(counter("activated", "topic", "payments")).isEqualTo(1);
    }

    @Test
    void aReplyForAReplacedDispatchIsRefusedAndNeverReachesTheEngine() {
        dispatch("se-1", 1);
        lease("w1");
        dispatch("se-1", 2); // the step timed out and was retried: a new dispatch

        assertThatThrownBy(() -> service.complete("se-1", token("se-1"), 1, Map.of("late", "yes")))
                .isInstanceOfSatisfying(HttpTaskException.class,
                        e -> assertThat(e.reason()).isEqualTo(HttpTaskException.Reason.STALE_ATTEMPT));
        assertThat(published).isEmpty();
        assertThat(queue.find("se-1").orElseThrow().attempt()).isEqualTo(2);
        assertThat(counter("replies", "outcome", "stale")).isEqualTo(1);
    }

    private static void refused(HttpTaskException.Reason reason, org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOfSatisfying(HttpTaskException.class,
                e -> assertThat(e.reason()).isEqualTo(reason));
    }

    /** A task's id is the step execution's, shown by the process API: knowing it is not holding the task. */
    @Test
    void nobodyButTheHolderOfTheLeaseReportsOnATask() {
        dispatch("se-1", 1);
        var held = lease("w1");

        for (var token : new String[]{"guessed", null, " "}) {
            var reason = "guessed".equals(token) ? HttpTaskException.Reason.LEASE_LOST : HttpTaskException.Reason.INVALID;
            refused(reason, () -> service.complete("se-1", token, 1, Map.of("paid", "true")));
            refused(reason, () -> service.fail("se-1", token, 1, "X", null, false));
            refused(reason, () -> service.inject("se-1", token, 1, "[]"));
            refused(reason, () -> service.log("se-1", token, 1, MessageType.Info, "hello"));
            refused(reason, () -> service.variables("se-1", token, 1, Map.of("paid", "true")));
            refused(reason, () -> service.resource("se-1", token, 1, "r", "https://e.com"));
        }

        assertThat(published).isEmpty();
        service.complete("se-1", held.leaseToken(), 1, Map.of());
        assertThat(published).hasSize(1);
    }

    @Test
    void nobodyButItsHolderHearsThatATaskWasCancelled() {
        dispatch("se-1", 1);
        var held = lease("w1");
        inbox.cancelled("se-1", 1);

        refused(HttpTaskException.Reason.LEASE_LOST,
                () -> service.heartbeat("se-1", "guessed", Duration.ofSeconds(30)));
        refused(HttpTaskException.Reason.LEASE_LOST, () -> service.complete("se-1", "guessed", 1, Map.of()));

        assertThat(service.heartbeat("se-1", held.leaseToken(), Duration.ofSeconds(30)).cancelled()).isTrue();
    }

    @Test
    void aTaskNobodyHoldsYetIsAnsweredByNobody() {
        dispatch("se-1", 1);
        refused(HttpTaskException.Reason.LEASE_LOST, () -> service.complete("se-1", "guessed", 1, Map.of()));
        assertThat(published).isEmpty();
    }

    /** The work was done and nobody else has started it: refusing it would only have it done twice. */
    @Test
    void aLeaseThatRanOutIsStillItsHoldersUntilAnotherWorkerTakesTheTask() {
        dispatch("se-1", 1);
        var held = lease("w1");
        clock.advance(Duration.ofSeconds(61));

        service.complete("se-1", held.leaseToken(), 1, Map.of());

        assertThat(published).hasSize(1);
        assertThat(queue.find("se-1")).isEmpty();
    }

    @Test
    void aLongTaskThatRenewsItsLeaseAnswersWithTheTokenItStartedWith() {
        dispatch("se-1", 1);
        var held = lease("w1");
        for (int i = 0; i < 10; i++) {
            clock.advance(Duration.ofSeconds(50));
            assertThat(service.heartbeat("se-1", held.leaseToken(), Duration.ofSeconds(60)).cancelled()).isFalse();
            assertThat(service.claim("w2", List.of("payments"), 1, Duration.ofSeconds(60))).isEmpty();
        }
        service.complete("se-1", held.leaseToken(), 1, Map.of());
        assertThat(published).hasSize(1);
    }

    @Test
    void whileWorkersAreUpgradedAReplyWithoutATokenCanBeTakenButNeverOneWithAWrongToken() {
        service.acceptUnboundReplies(true);
        dispatch("se-1", 1);
        lease("w1");
        refused(HttpTaskException.Reason.LEASE_LOST, () -> service.complete("se-1", "guessed", 1, Map.of()));

        service.complete("se-1", null, 1, Map.of());

        assertThat(published).hasSize(1);
    }

    @Test
    void afterALeaseExpiresTheTaskIsRedeliveredAndOnlyItsNewHolderAnswersIt() {
        dispatch("se-1", 1);
        var first = lease("w1");
        clock.advance(Duration.ofSeconds(61));
        var second = lease("w2");
        assertThat(second.deliveries()).isEqualTo(2);
        assertThat(counter("redelivered", "topic", "payments")).isEqualTo(1);

        // The slow first worker finishes after all: the task is somebody else's now.
        refused(HttpTaskException.Reason.LEASE_LOST,
                () -> service.complete("se-1", first.leaseToken(), first.attempt(), Map.of("by", "w1")));
        refused(HttpTaskException.Reason.LEASE_LOST,
                () -> service.fail("se-1", first.leaseToken(), first.attempt(), "LATE", null, false));
        assertThat(published).isEmpty();
        assertThat(counter("replies", "outcome", "lease-lost")).isEqualTo(2);

        service.complete("se-1", second.leaseToken(), second.attempt(), Map.of("by", "w2"));
        // The same reply again (its answer was lost on the way) finds the task gone, and changes nothing.
        refused(HttpTaskException.Reason.NOT_FOUND,
                () -> service.complete("se-1", second.leaseToken(), second.attempt(), Map.of("by", "w2")));
        assertThat(published).singleElement().isInstanceOfSatisfying(TaskStatusChanged.class,
                reply -> assertThat(reply.variables()).containsExactly(new Variable("by", "w2")));
        // And its heartbeat says the task is gone too.
        assertThatThrownBy(() -> service.heartbeat("se-1", second.leaseToken(), Duration.ofSeconds(30)))
                .isInstanceOfSatisfying(HttpTaskException.class,
                        e -> assertThat(e.reason()).isEqualTo(HttpTaskException.Reason.NOT_FOUND));
        assertThat(counter("replies", "outcome", "gone")).isEqualTo(1);
    }

    @Test
    void aHeartbeatExtendsTheLeaseOnlyForItsHolder() {
        dispatch("se-1", 1);
        var first = lease("w1");
        clock.advance(Duration.ofSeconds(50));

        var beat = service.heartbeat("se-1", first.leaseToken(), Duration.ofSeconds(120));
        assertThat(beat.cancelled()).isFalse();
        assertThat(beat.leaseUntil()).isEqualTo(service.now().plusSeconds(120));

        clock.advance(Duration.ofSeconds(100)); // past the original lease, within the extension
        assertThat(service.claim("w2", List.of("payments"), 1, Duration.ofSeconds(60))).isEmpty();

        clock.advance(Duration.ofSeconds(30));
        var second = lease("w2");
        assertThatThrownBy(() -> service.heartbeat("se-1", first.leaseToken(), Duration.ofSeconds(60)))
                .isInstanceOfSatisfying(HttpTaskException.class,
                        e -> assertThat(e.reason()).isEqualTo(HttpTaskException.Reason.LEASE_LOST));
        assertThat(service.heartbeat("se-1", second.leaseToken(), Duration.ofSeconds(60)).cancelled()).isFalse();
        assertThatThrownBy(() -> service.heartbeat("se-1", " ", Duration.ofSeconds(60)))
                .isInstanceOfSatisfying(HttpTaskException.class,
                        e -> assertThat(e.reason()).isEqualTo(HttpTaskException.Reason.INVALID));
    }

    @Test
    void aCancellationReachesTheWorkerThroughItsHeartbeat() {
        dispatch("se-1", 1);
        var task = lease("w1");

        assertThat(inbox.cancelled("se-1")).isTrue();
        var beat = service.heartbeat("se-1", task.leaseToken(), Duration.ofSeconds(30));

        assertThat(beat.cancelled()).isTrue();
        assertThat(queue.find("se-1")).isEmpty();
        assertThat(counter("cancelled", "outcome", "flagged")).isEqualTo(1);
        assertThat(counter("cancelled", "outcome", "delivered")).isEqualTo(1);
    }

    @Test
    void aCancelledTaskNobodyHeldIsSimplyDropped() {
        dispatch("se-1", 1);

        assertThat(inbox.cancelled("se-1")).isTrue();
        assertThat(queue.find("se-1")).isEmpty();
        assertThat(inbox.cancelled("se-1")).isFalse();
        assertThat(counter("cancelled", "outcome", "removed")).isEqualTo(1);
    }

    @Test
    void aReplyToACancelledTaskIsRefused() {
        dispatch("se-1", 1);
        lease("w1");
        inbox.cancelled("se-1");

        assertThatThrownBy(() -> service.complete("se-1", token("se-1"), 1, Map.of()))
                .isInstanceOfSatisfying(HttpTaskException.class,
                        e -> assertThat(e.reason()).isEqualTo(HttpTaskException.Reason.CANCELLED));
        assertThat(published).isEmpty();
        assertThat(queue.find("se-1")).isEmpty();
    }

    @Test
    void aFailureLogsItsReasonThenFailsTheStep() {
        dispatch("se-1", 1);
        lease("w1");

        service.fail("se-1", token("se-1"), 1, "CARD_DECLINED", "insufficient funds", true);

        assertThat(published).hasSize(2);
        var log = (TaskLogEmitted) published.get(0);
        assertThat(log.messageType()).isEqualTo(MessageType.Error);
        assertThat(log.message()).isEqualTo("CARD_DECLINED: insufficient funds");
        var reply = (TaskStatusChanged) published.get(1);
        assertThat(reply.status()).isEqualTo(TaskStatus.ERROR);
        assertThat(reply.nonRetryable()).isFalse();
        assertThat(reply.attempt()).isEqualTo(1);
        assertThat(queue.find("se-1")).isEmpty();
    }

    @Test
    void aNonRetryableFailureIsMarkedSoTheEngineSpendsNoRetries() {
        dispatch("se-1", 1);
        lease("w1");

        service.fail("se-1", token("se-1"), 1, "INVALID_CARD", null, false);

        assertThat(((TaskLogEmitted) published.get(0)).message()).isEqualTo("[non-retryable] INVALID_CARD");
        assertThat(((TaskStatusChanged) published.get(1)).nonRetryable()).isTrue();
    }

    @Test
    void reasonsReadWellWhateverTheWorkerSent() {
        assertThat(HttpTaskService.reasonOf("CODE", "CODE")).isEqualTo("CODE");
        assertThat(HttpTaskService.reasonOf(null, "boom")).isEqualTo("boom");
        assertThat(HttpTaskService.reasonOf(" ", " ")).isEqualTo("The worker reported a failure without a reason");
    }

    @Test
    void anAttemptIsRequiredOnceTheTaskHasOne() {
        dispatch("se-1", 1);
        lease("w1");

        assertThatThrownBy(() -> service.complete("se-1", token("se-1"), null, Map.of()))
                .isInstanceOfSatisfying(HttpTaskException.class,
                        e -> assertThat(e.reason()).isEqualTo(HttpTaskException.Reason.INVALID));
    }

    @Test
    void aReplyTheEngineCannotTakeKeepsTheTaskForTheRetry() {
        dispatch("se-1", 1);
        lease("w1");
        engineDown = true;

        assertThatThrownBy(() -> service.complete("se-1", token("se-1"), 1, Map.of()))
                .isInstanceOfSatisfying(HttpTaskException.class,
                        e -> assertThat(e.reason()).isEqualTo(HttpTaskException.Reason.UNAVAILABLE));
        assertThat(queue.find("se-1")).isPresent();

        engineDown = false;
        service.complete("se-1", token("se-1"), 1, null);
        assertThat(((TaskStatusChanged) published.get(0)).variables()).isEmpty();
    }

    /**
     * A completion over the engine's input limits used to be answered 503 "retry it": refused the same way every
     * time, the worker gave up, the lease expired and the handler ran again, for ever. The engine fails the task
     * itself and says so.
     */
    @Test
    void aCompletionOverTheInputLimitsFailsTheTaskInsteadOfBeingAnsweredRetry() {
        dispatch("se-1", 1);
        lease("w1");
        var blob = "x".repeat(InputLimits.MAX_VALUE_LENGTH + 1);

        assertThatThrownBy(() -> service.complete("se-1", token("se-1"), 1, Map.of("blob", blob)))
                .isInstanceOfSatisfying(HttpTaskException.class, e -> {
                    assertThat(e.reason()).isEqualTo(HttpTaskException.Reason.REJECTED);
                    assertThat(e.getMessage()).contains("variable 'blob'").contains("failed the task")
                            .hasSizeLessThan(1_000);
                });

        assertThat(published).hasSize(2);
        var log = (TaskLogEmitted) published.get(0);
        assertThat(log.messageType()).isEqualTo(MessageType.Error);
        assertThat(log.message()).startsWith("[non-retryable] WORKER_REPLY_REJECTED: ").contains("variable 'blob'");
        var failure = (TaskStatusChanged) published.get(1);
        assertThat(failure.status()).isEqualTo(TaskStatus.ERROR);
        assertThat(failure.nonRetryable()).isTrue();
        assertThat(failure.attempt()).isEqualTo(1);
        assertThat(failure.variables()).isEmpty();
        assertThat(queue.find("se-1")).as("nothing left to redeliver").isEmpty();
        assertThat(counter("replies", "outcome", "rejected")).isEqualTo(1);
    }

    @Test
    void aCompletionWithTooManyVariablesFailsTheTaskToo() {
        dispatch("se-1", 1);
        lease("w1");
        var many = new LinkedHashMap<String, Object>();
        for (int i = 0; i <= InputLimits.MAX_VARIABLES; i++) {
            many.put("v" + i, "1");
        }

        assertThatThrownBy(() -> service.complete("se-1", token("se-1"), 1, many))
                .isInstanceOfSatisfying(HttpTaskException.class,
                        e -> assertThat(e.reason()).isEqualTo(HttpTaskException.Reason.REJECTED));

        assertThat(((TaskStatusChanged) published.get(1)).status()).isEqualTo(TaskStatus.ERROR);
        assertThat(queue.find("se-1")).isEmpty();
    }

    /** While the engine is down the refusal cannot fail the task: 503, the task stays, the worker retries. */
    @Test
    void aRefusedCompletionTheEngineCannotFailRightNowIsRetried() {
        dispatch("se-1", 1);
        lease("w1");
        engineDown = true;

        assertThatThrownBy(() -> service.complete("se-1", token("se-1"), 1, Map.of("blob", "x".repeat(InputLimits.MAX_VALUE_LENGTH + 1))))
                .isInstanceOfSatisfying(HttpTaskException.class,
                        e -> assertThat(e.reason()).isEqualTo(HttpTaskException.Reason.UNAVAILABLE));
        assertThat(queue.find("se-1")).isPresent();
    }

    /** A failure whose message is over the limit could not be reported either: the reason is cut, the failure kept. */
    @Test
    void aFailureReasonOverTheInputLimitsIsCutNotRefused() {
        dispatch("se-1", 1);
        lease("w1");

        service.fail("se-1", token("se-1"), 1, "BOOM", "x".repeat(InputLimits.MAX_VALUE_LENGTH + 500), false);

        var log = (TaskLogEmitted) published.get(0);
        assertThat(log.message()).startsWith("[non-retryable] BOOM: xxx").endsWith("… [truncated]")
                .hasSize(InputLimits.MAX_VALUE_LENGTH);
        assertThat(((TaskStatusChanged) published.get(1)).status()).isEqualTo(TaskStatus.ERROR);
        assertThat(queue.find("se-1")).isEmpty();
    }

    /** A mid-task report or an injection over the limits is the worker's mistake (400), never "retry" (503). */
    @Test
    void anInjectionOverTheInputLimitsIsInvalidAndTheTaskGoesOn() {
        dispatch("se-1", 1);
        lease("w1");

        assertThatThrownBy(() -> service.inject("se-1", token("se-1"), 1, "x".repeat(InputLimits.MAX_VALUE_LENGTH + 1)))
                .isInstanceOfSatisfying(HttpTaskException.class,
                        e -> assertThat(e.reason()).isEqualTo(HttpTaskException.Reason.INVALID));
        assertThat(published).isEmpty();
        assertThat(queue.find("se-1")).isPresent();
    }

    /**
     * A task every worker takes and none answers — each one crashes, or cannot report — used to be redelivered
     * at every lease expiry without end. Past the delivery limit it is failed instead of handed out.
     */
    @Test
    void aTaskDeliveredTooManyTimesWithoutAnAnswerIsFailedInsteadOfDeliveredAgain() {
        service.maxDeliveries(3);
        dispatch("se-1", 1);
        for (int delivery = 1; delivery <= 3; delivery++) {
            assertThat(lease("w" + delivery).deliveries()).isEqualTo(delivery);
            clock.advance(Duration.ofSeconds(61));
        }

        assertThat(service.claim("w4", List.of("payments"), 1, Duration.ofSeconds(60))).isEmpty();

        assertThat(published).hasSize(2);
        assertThat(((TaskLogEmitted) published.get(0)).message())
                .startsWith("[non-retryable] TASK_DELIVERY_LIMIT: the task was delivered to a worker 3 times")
                .contains("workflow.workers.http.max-deliveries=3");
        var failure = (TaskStatusChanged) published.get(1);
        assertThat(failure.status()).isEqualTo(TaskStatus.ERROR);
        assertThat(failure.nonRetryable()).isTrue();
        assertThat(failure.attempt()).isEqualTo(1);
        assertThat(queue.find("se-1")).isEmpty();
        assertThat(reports).as("the fourth delivery was never reported running")
                .filteredOn(e -> e instanceof TaskStatusChanged).hasSize(3);
    }

    @Test
    void aRetryOfTheStepStartsTheDeliveryCountAgainAndZeroMeansNoLimit() {
        service.maxDeliveries(1);
        dispatch("se-1", 1);
        lease("w1");
        clock.advance(Duration.ofSeconds(61));
        dispatch("se-1", 2);   // the step was retried: a new dispatch

        assertThat(lease("w2").attempt()).isEqualTo(2);
        assertThat(published).isEmpty();

        service.maxDeliveries(0);
        for (int delivery = 2; delivery <= 5; delivery++) {
            clock.advance(Duration.ofSeconds(61));
            assertThat(lease("w").deliveries()).isEqualTo(delivery);
        }
        assertThat(published).isEmpty();
    }

    /** The engine is down when the limit is met: the task is given back and failed at a later claim, not lost. */
    @Test
    void aTaskPastItsDeliveryLimitThatCannotBeFailedRightNowIsFailedLater() {
        service.maxDeliveries(1);
        dispatch("se-1", 1);
        lease("w1");
        clock.advance(Duration.ofSeconds(61));
        engineDown = true;

        assertThat(service.claim("w2", List.of("payments"), 1, Duration.ofSeconds(60))).isEmpty();
        assertThat(queue.find("se-1")).isPresent();

        engineDown = false;
        assertThat(service.claim("w2", List.of("payments"), 1, Duration.ofSeconds(60))).isEmpty();
        assertThat(queue.find("se-1")).isEmpty();
        assertThat(((TaskStatusChanged) published.get(1)).status()).isEqualTo(TaskStatus.ERROR);
    }

    @Test
    void aDynamicStepInjectsAndThenCompletes() {
        dispatch("se-1", 1);
        lease("w1");

        service.inject("se-1", token("se-1"), 1, "[{\"id\":\"extra\",\"type\":\"ACTION\"}]");
        assertThat(queue.find("se-1")).isPresent();
        service.complete("se-1", token("se-1"), 1, Map.of());

        var injected = (StepsInjected) published.get(0);
        assertThat(injected.taskExecutionId()).isEqualTo("se-1");
        assertThat(injected.processId()).isEqualTo("p-se-1");
        assertThat(injected.stepsJson()).contains("extra");
        assertThat(published.get(1)).isInstanceOf(TaskStatusChanged.class);
        assertThatThrownBy(() -> service.inject("se-2", token("se-2"), 1, " "))
                .isInstanceOfSatisfying(HttpTaskException.class,
                        e -> assertThat(e.reason()).isEqualTo(HttpTaskException.Reason.INVALID));
    }

    @Test
    void aDuplicateDispatchQueuesNothingNew() {
        dispatch("se-1", 1);
        dispatch("se-1", 1);
        assertThat(counter("enqueued", "topic", "payments")).isEqualTo(1);
    }

    @Test
    void releasedLeasesAreAvailableAgainAndNothingIsClaimedForNothing() {
        dispatch("se-1", 1);
        var task = lease("w1");
        service.release(List.of(task));
        assertThat(lease("w2").workerId()).isEqualTo("w2");
        assertThat(service.claim("w3", List.of(), 5, Duration.ofSeconds(5))).isEmpty();
        assertThat(service.claim("w3", null, 5, Duration.ofSeconds(5))).isEmpty();
        assertThat(service.claim("w3", List.of("payments"), 0, Duration.ofSeconds(5))).isEmpty();
    }

    @Test
    void aFailingReleaseIsOnlyLogged() {
        var failing = new HttpTaskService(new InMemoryHttpTaskQueue() {
            @Override
            public synchronized void release(String id, String leaseToken) {
                throw new IllegalStateException("db down");
            }
        }, upstream, HttpWorkerMetrics.none(), clock);
        failing.release(List.of(HttpTask.queued("x", "p", "wd", "s", "", "payments", List.of(), 1, service.now())));
    }

    // --- 2.49: activation reports the step RUNNING, naming its holder ---

    @Test
    void activatingATaskReportsItRunningForTheWorkerWithTheAttempt() {
        dispatch("se-1", 3);
        lease("w1");

        assertThat(reports).hasSize(1);
        var running = (TaskStatusChanged) reports.get(0);
        assertThat(running.taskExecutionId()).isEqualTo("se-1");
        assertThat(running.status()).isEqualTo(TaskStatus.RUNNING);
        assertThat(running.processId()).as("keyed by process, like any reply").isEqualTo("p-se-1");
        assertThat(running.attempt()).as("so the engine drops it for a replaced dispatch").isEqualTo(3);
        assertThat(running.workerId()).isEqualTo("w1");
        assertThat(running.variables()).isEmpty();
        assertThat(published).as("an activation is no reply").isEmpty();
    }

    @Test
    void aRedeliveryLogsItAndReportsTheNewHolder() {
        dispatch("se-1", 1);
        lease("w1");
        clock.advance(Duration.ofSeconds(61));
        lease("w2");

        assertThat(reports).hasSize(3);
        var line = (TaskLogEmitted) reports.get(1);
        assertThat(line.taskExecutionId()).isEqualTo("se-1");
        assertThat(line.messageType()).isEqualTo(MessageType.Info);
        assertThat(line.message()).isEqualTo("Task redelivered to worker w2 (delivery 2): the previous lease "
                + "expired, or was given back, without an answer");
        assertThat(((TaskStatusChanged) reports.get(2)).workerId()).isEqualTo("w2");
        assertThat(((TaskStatusChanged) reports.get(2)).attempt()).isEqualTo(1);
    }

    @Test
    void anActivationTheEngineCannotHearStillHandsOutTheTask() {
        dispatch("se-1", 1);
        engineDown = true;

        var task = lease("w1");

        assertThat(task.workerId()).isEqualTo("w1");
        assertThat(reports).isEmpty();
        engineDown = false;
        service.complete("se-1", token("se-1"), 1, Map.of());
        assertThat(published).hasSize(1);
    }

    @Test
    void reportsGoThroughTheGivenExecutorAndARefusedOneIsOnlyLogged() {
        var queued = new ArrayList<Runnable>();
        var deferred = new HttpTaskService(queue, upstream, metrics, clock, queued::add);
        dispatch("se-1", 1);
        deferred.claim("w1", List.of("payments"), 1, Duration.ofSeconds(60));
        assertThat(reports).as("nothing reported on the claiming thread").isEmpty();
        queued.forEach(Runnable::run);
        assertThat(((TaskStatusChanged) reports.get(0)).workerId()).isEqualTo("w1");

        var refusing = new HttpTaskService(queue, upstream, metrics, clock, runnable -> {
            throw new java.util.concurrent.RejectedExecutionException("full");
        });
        dispatch("se-2", 1);
        assertThat(refusing.claim("w1", List.of("payments"), 5, Duration.ofSeconds(60))).hasSize(1);
    }

    @Test
    void theReportExecutorRunsReportsInOrderAndStops() throws Exception {
        var executor = HttpTaskService.reportExecutor();
        var owning = new HttpTaskService(queue, upstream, metrics, clock, executor);
        dispatch("se-1", 1);
        owning.claim("w1", List.of("payments"), 1, Duration.ofSeconds(60));
        clock.advance(Duration.ofSeconds(61));
        owning.claim("w2", List.of("payments"), 1, Duration.ofSeconds(60));
        owning.close();
        assertThat(executor.isShutdown()).isTrue();
        synchronized (reports) {
            assertThat(reports).hasSize(3);
            assertThat(((TaskStatusChanged) reports.get(0)).workerId()).isEqualTo("w1");
            assertThat(((TaskStatusChanged) reports.get(2)).workerId()).isEqualTo("w2");
        }
    }

    @Test
    void aDetachedTaskIsNotReported() {
        inbox.dispatched(new TaskExecutionRequested(io.mateu.workflow.application.detached.DetachedTasks.PREFIX
                + "poll:t-1", null, null, "poll", "http-poll@1", List.of(), 1), "payments");
        assertThat(service.claim("w1", List.of("payments"), 1, Duration.ofSeconds(60))).hasSize(1);
        assertThat(reports).isEmpty();
    }

    // -- reports while the task runs (2.50) ---------------------------------------------------------------

    private static HttpTaskException.Reason reasonOf(Throwable e) {
        return ((HttpTaskException) e).reason();
    }

    @Test
    void aLogLineReachesTheEngineAsTheStepsLogAndTheTaskStaysLeased() {
        dispatch("se-1", 2);
        lease("w1");

        service.log("se-1", token("se-1"), 2, MessageType.Warning, "slow gateway");
        service.log("se-1", token("se-1"), 2, null, "x".repeat(io.mateu.workflow.input.TaskReportLimits.MAX_LOG_MESSAGE_LENGTH + 50));

        assertThat(published).hasSize(2);
        var line = (TaskLogEmitted) published.get(0);
        assertThat(line.taskExecutionId()).isEqualTo("se-1");
        assertThat(line.messageType()).isEqualTo(MessageType.Warning);
        assertThat(line.message()).isEqualTo("slow gateway");
        var cut = (TaskLogEmitted) published.get(1);
        assertThat(cut.messageType()).isEqualTo(MessageType.Info);
        assertThat(cut.message()).hasSize(io.mateu.workflow.input.TaskReportLimits.MAX_LOG_MESSAGE_LENGTH);
        assertThat(queue.find("se-1")).isPresent();
        assertThat(counter("replies", "outcome", "completed")).isZero();
        service.complete("se-1", token("se-1"), 2, Map.of());
    }

    @Test
    void aResourceReachesTheEngineAsALink() {
        dispatch("se-1", 1);
        lease("w1");

        service.resource("se-1", token("se-1"), 1, " Receipt ", "https://pay.example.com/r/1");

        var resource = (io.mateu.workflow.dtos.events.integration.TaskResourceCreated) published.get(0);
        assertThat(resource.taskExecutionId()).isEqualTo("se-1");
        assertThat(resource.resourceId()).isNotBlank();
        assertThat(resource.resourceType()).isEqualTo("link");
        assertThat(resource.resourceName()).isEqualTo("Receipt");
        assertThat(resource.resourceUrl()).isEqualTo("https://pay.example.com/r/1");
        assertThat(queue.find("se-1")).isPresent();
    }

    @Test
    void variablesReachTheEngineAsARunningReportCarryingThem() {
        dispatch("se-1", 4);
        lease("w1");
        reports.clear();

        var variables = new LinkedHashMap<String, Object>();
        variables.put("progress", 50);
        variables.put("stage", "two");
        service.variables("se-1", token("se-1"), 4, variables);

        assertThat(reports).singleElement().satisfies(event -> {
            var update = (TaskStatusChanged) event;
            assertThat(update.status()).isEqualTo(TaskStatus.RUNNING);
            assertThat(update.processId()).isEqualTo("p-se-1");
            assertThat(update.attempt()).isEqualTo(4);
            assertThat(update.workerId()).isNull();
            assertThat(update.variables()).containsExactly(new Variable("progress", "50"), new Variable("stage", "two"));
        });
        assertThat(queue.find("se-1")).isPresent();
    }

    @Test
    void reportsAreRefusedLikeACompletion() {
        dispatch("se-1", 1);
        lease("w1");
        dispatch("se-1", 2);

        assertThatThrownBy(() -> service.log("se-1", token("se-1"), 1, MessageType.Info, "late"))
                .satisfies(e -> assertThat(reasonOf(e)).isEqualTo(HttpTaskException.Reason.STALE_ATTEMPT));
        assertThatThrownBy(() -> service.resource("se-1", token("se-1"), null, "r", "https://e.com"))
                .satisfies(e -> assertThat(reasonOf(e)).isEqualTo(HttpTaskException.Reason.INVALID));
        assertThatThrownBy(() -> service.variables("nope", token("nope"), 1, Map.of("a", "1")))
                .satisfies(e -> assertThat(reasonOf(e)).isEqualTo(HttpTaskException.Reason.NOT_FOUND));
        lease("w2");
        inbox.cancelled("se-1");
        assertThatThrownBy(() -> service.log("se-1", token("se-1"), 2, MessageType.Info, "x"))
                .satisfies(e -> assertThat(reasonOf(e)).isEqualTo(HttpTaskException.Reason.CANCELLED));
        assertThat(published).isEmpty();
        // a report is not a reply: the reply outcomes are left alone
        assertThat(counter("replies", "outcome", "stale")).isZero();
    }

    @Test
    void malformedReportsAreInvalid() {
        dispatch("se-1", 1);
        lease("w1");

        assertThatThrownBy(() -> service.log("se-1", token("se-1"), 1, MessageType.Info, " "))
                .satisfies(e -> assertThat(reasonOf(e)).isEqualTo(HttpTaskException.Reason.INVALID));
        for (var url : List.of("javascript:alert(1)", "file:///etc/passwd", "/relative", "https://", "")) {
            assertThatThrownBy(() -> service.resource("se-1", token("se-1"), 1, "r", url))
                    .as(url).satisfies(e -> assertThat(reasonOf(e)).isEqualTo(HttpTaskException.Reason.INVALID));
        }
        assertThatThrownBy(() -> service.resource("se-1", token("se-1"), 1, null, "https://e.com"))
                .satisfies(e -> assertThat(reasonOf(e)).isEqualTo(HttpTaskException.Reason.INVALID));
        assertThatThrownBy(() -> service.variables("se-1", token("se-1"), 1, Map.of()))
                .satisfies(e -> assertThat(reasonOf(e)).isEqualTo(HttpTaskException.Reason.INVALID));
        assertThat(published).isEmpty();
    }

    @Test
    void aTaskAttemptReportsABoundedNumberOfResources() {
        dispatch("se-1", 1);
        lease("w1");
        for (int i = 0; i < io.mateu.workflow.input.TaskReportLimits.MAX_RESOURCES_PER_TASK; i++) {
            service.resource("se-1", token("se-1"), 1, "r" + i, "https://e.com/" + i);
        }

        assertThatThrownBy(() -> service.resource("se-1", token("se-1"), 1, "one more", "https://e.com/x"))
                .satisfies(e -> assertThat(reasonOf(e)).isEqualTo(HttpTaskException.Reason.INVALID))
                .hasMessageContaining("limit");
        // log lines are counted apart
        service.log("se-1", token("se-1"), 1, MessageType.Info, "still fine");
    }

    @Test
    void aReportTheEngineCannotTakeIsUnavailable() {
        dispatch("se-1", 1);
        lease("w1");
        engineDown = true;

        assertThatThrownBy(() -> service.log("se-1", token("se-1"), 1, MessageType.Info, "x"))
                .satisfies(e -> assertThat(reasonOf(e)).isEqualTo(HttpTaskException.Reason.UNAVAILABLE));
    }
}
