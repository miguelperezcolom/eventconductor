package io.mateu.workflow.worker.remote;

import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.worker.FailureMarkers;
import io.mateu.workflow.worker.api.TaskDispatcher;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import io.mateu.workflow.worker.api.TaskRegistry;
import io.mateu.workflow.worker.api.TaskTracing;
import io.mateu.workflow.worker.remote.RemoteTaskTransport.LeaseStatus;
import io.mateu.workflow.worker.remote.RemoteTaskTransport.ReplyOutcome;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class RemoteWorkerTest {

    public record In(String name) {
    }

    public record Out(String greeting) {
    }

    /** An in-memory transport: tasks to hand out, scripted failures, and every call recorded. */
    static final class FakeTransport implements RemoteTaskTransport {
        final Queue<RemoteTask> pending = new ConcurrentLinkedQueue<>();
        final Map<String, List<Variable>> completed = new ConcurrentHashMap<>();
        final Map<String, String> failed = new ConcurrentHashMap<>();
        final List<Integer> asked = new CopyOnWriteArrayList<>();
        final List<String> extended = new CopyOnWriteArrayList<>();
        final AtomicInteger receiveFailures = new AtomicInteger();
        final AtomicInteger replyFailures = new AtomicInteger();
        volatile RemoteTransportException receiveError;
        volatile RemoteTransportException replyError;
        volatile RemoteTransportException extendError;
        volatile Function<RemoteTask, LeaseStatus> lease = task -> LeaseStatus.ACTIVE;
        volatile ReplyOutcome outcome = ReplyOutcome.ACCEPTED;
        final AtomicInteger replies = new AtomicInteger();
        final AtomicBoolean closed = new AtomicBoolean();
        volatile CancellationListener listener;
        volatile boolean overDeliver;
        /** Like a long-poll the engine holds: receive waits until deactivate, then answers {@code onDeactivate}. */
        volatile boolean holdUntilDeactivated;
        final List<RemoteTask> onDeactivate = new CopyOnWriteArrayList<>();
        final CountDownLatch deactivated = new CountDownLatch(1);
        final List<String> released = new CopyOnWriteArrayList<>();

        @Override
        public void start(CancellationListener cancellations) {
            listener = cancellations;
        }

        @Override
        public List<RemoteTask> receive(List<String> topics, int max, Duration lease, Duration wait)
                throws RemoteTransportException, InterruptedException {
            asked.add(max);
            if (holdUntilDeactivated) {
                if (deactivated.await(wait.toMillis(), TimeUnit.MILLISECONDS)) {
                    holdUntilDeactivated = false;
                    return new ArrayList<>(onDeactivate);
                }
                return List.of();
            }
            if (receiveFailures.get() > 0) {
                receiveFailures.decrementAndGet();
                throw receiveError;
            }
            var out = new ArrayList<RemoteTask>();
            var limit = overDeliver ? max + 1 : max;
            RemoteTask task;
            while (out.size() < limit && (task = pending.poll()) != null) {
                out.add(task);
            }
            if (out.isEmpty()) {
                Thread.sleep(Math.min(20, wait.toMillis()));
            }
            return out;
        }

        @Override
        public ReplyOutcome complete(RemoteTask task, List<Variable> variables) throws RemoteTransportException {
            replies.incrementAndGet();
            if (replyFailures.get() > 0) {
                replyFailures.decrementAndGet();
                throw replyError;
            }
            completed.put(task.id(), variables);
            return outcome;
        }

        @Override
        public ReplyOutcome fail(RemoteTask task, String reason) throws RemoteTransportException {
            replies.incrementAndGet();
            if (replyFailures.get() > 0) {
                replyFailures.decrementAndGet();
                throw replyError;
            }
            failed.put(task.id(), reason);
            return outcome;
        }

        @Override
        public LeaseStatus extend(RemoteTask task, Duration extension) throws RemoteTransportException {
            extended.add(task.id());
            if (extendError != null) {
                throw extendError;
            }
            return lease.apply(task);
        }

        @Override
        public void deactivate() {
            deactivated.countDown();
        }

        @Override
        public void release(RemoteTask task) {
            released.add(task.id());
        }

        @Override
        public String describe() {
            return "fake";
        }

        @Override
        public void close() {
            closed.set(true);
        }
    }

    final FakeTransport transport = new FakeTransport();
    final List<RemoteWorker> workers = new ArrayList<>();

    @AfterEach
    void stopAll() {
        workers.forEach(RemoteWorker::stop);
    }

    static RemoteTask task(String id) {
        return new RemoteTask(id, "p-" + id, "wf", "greet", "greet@1", "greetings",
                List.of(new Variable("name", "Ana")), 1, 1, "lease-" + id, null);
    }

    static RemoteWorker.Settings settings(int concurrency, Duration heartbeat, Duration grace) {
        return new RemoteWorker.Settings("w-test", List.of("greetings"), concurrency, Duration.ofMillis(50),
                Duration.ofSeconds(3), heartbeat, Duration.ofMillis(10), Duration.ofMillis(40), 3, grace);
    }

    RemoteWorker worker(TaskHandler<In, Out> handler) {
        return worker(handler, settings(2, null, Duration.ofSeconds(5)));
    }

    RemoteWorker worker(TaskHandler<In, Out> handler, RemoteWorker.Settings settings) {
        var registry = new TaskRegistry(List.of(new TaskRegistration<>("greet", 1, "greetings", In.class, Out.class,
                handler)));
        var worker = new RemoteWorker(transport, settings, (sink, cancellations) ->
                new TaskDispatcher(registry, sink, cancellations, true, TaskTracing.NOOP));
        workers.add(worker);
        worker.start();
        return worker;
    }

    @Test
    void aTaskIsRunByItsHandlerAndCompletedWithItsOutput() {
        var worker = worker((input, context) -> new Out("Hello, " + input.name() + " (" + context.processId() + ")"));
        transport.pending.add(task("t1"));

        await().atMost(Duration.ofSeconds(5)).until(() -> transport.completed.containsKey("t1"));
        assertThat(transport.completed.get("t1")).containsExactly(new Variable("greeting", "Hello, Ana (p-t1)"));
        assertThat(transport.listener).isNotNull();
        assertThat(worker.isRunning()).isTrue();
        assertThat(worker.settings().heartbeatInterval()).isEqualTo(Duration.ofSeconds(1));
        await().until(() -> worker.inFlight() == 0);
    }

    @Test
    void aHandlerExceptionFailsTheTaskRetryablyAndATaskFailureAsItsCode() {
        worker((input, context) -> {
            if (context.taskExecutionId().equals("boom")) {
                throw new IllegalStateException("database down");
            }
            if (context.taskExecutionId().equals("declined")) {
                throw new TaskFailure("CARD_DECLINED", "insufficient funds");
            }
            throw new TaskFailure("CARD_INVALID", "wrong number", false);
        });
        transport.pending.addAll(List.of(task("boom"), task("declined"), task("invalid")));

        await().atMost(Duration.ofSeconds(5)).until(() -> transport.failed.size() == 3);
        assertThat(transport.failed.get("boom")).isEqualTo("java.lang.IllegalStateException: database down");
        assertThat(transport.failed.get("declined")).isEqualTo("CARD_DECLINED: insufficient funds");
        assertThat(FailureMarkers.isNonRetryable(transport.failed.get("declined"))).isFalse();
        assertThat(transport.failed.get("invalid")).isEqualTo(FailureMarkers.nonRetryable("CARD_INVALID: wrong number"));
        assertThat(transport.completed).isEmpty();
    }

    @Test
    void neverRunsMoreTasksThanItsConcurrencyNorAsksForMore() throws Exception {
        var running = new AtomicInteger();
        var peak = new AtomicInteger();
        var release = new CountDownLatch(1);
        worker((input, context) -> {
            peak.accumulateAndGet(running.incrementAndGet(), Math::max);
            release.await(5, TimeUnit.SECONDS);
            running.decrementAndGet();
            return new Out("ok");
        });
        for (var i = 0; i < 5; i++) {
            transport.pending.add(task("c" + i));
        }

        await().atMost(Duration.ofSeconds(5)).until(() -> running.get() == 2);
        Thread.sleep(200);
        assertThat(running.get()).isEqualTo(2);
        assertThat(transport.pending).hasSize(3);
        release.countDown();
        await().atMost(Duration.ofSeconds(5)).until(() -> transport.completed.size() == 5);
        assertThat(peak.get()).isEqualTo(2);
        assertThat(transport.asked).allSatisfy(max -> assertThat(max).isBetween(1, 2));
        assertThat(transport.asked).contains(2);
    }

    @Test
    void extraTasksATransportShouldNotHaveSentAreGivenBack() {
        transport.overDeliver = true;
        var worker = worker((input, context) -> new Out("ok"), settings(1, null, Duration.ofSeconds(5)));
        transport.pending.addAll(List.of(task("a"), task("b")));
        await().atMost(Duration.ofSeconds(5)).until(() -> transport.completed.size() == 1);
        assertThat(transport.completed).containsKey("a");
        assertThat(worker.inFlight()).isZero();
        assertThat(transport.released).containsExactly("b");
    }

    @Test
    void longTasksHaveTheirLeasesExtendedAndProgressBeatsAtOnce() {
        var release = new CountDownLatch(1);
        worker((input, context) -> {
            context.progress("half way");
            release.await(5, TimeUnit.SECONDS);
            return new Out("done");
        }, settings(1, Duration.ofMillis(100), Duration.ofSeconds(5)));
        transport.pending.add(task("long"));

        await().atMost(Duration.ofSeconds(5)).until(() -> transport.extended.size() >= 4);
        release.countDown();
        await().atMost(Duration.ofSeconds(5)).until(() -> transport.completed.containsKey("long"));
        var beats = transport.extended.size();
        await().pollDelay(Duration.ofMillis(300)).until(() -> true);
        assertThat(transport.extended.size()).as("no heartbeats once the task is done").isLessThanOrEqualTo(beats + 1);
    }

    @Test
    void aTaskTheEngineCancelsIsToldToTheHandlerAndNotReported() {
        var sawCancelled = new AtomicBoolean();
        transport.lease = task -> LeaseStatus.CANCELLED;
        worker((input, context) -> {
            await().atMost(Duration.ofSeconds(5)).until(context::isCancelled);
            sawCancelled.set(true);
            return new Out("too late");
        }, settings(1, Duration.ofMillis(50), Duration.ofSeconds(5)));
        transport.pending.add(task("cancel-me"));

        await().atMost(Duration.ofSeconds(5)).untilTrue(sawCancelled);
        await().pollDelay(Duration.ofMillis(200)).until(() -> true);
        assertThat(transport.completed).isEmpty();
        assertThat(transport.failed).isEmpty();
        assertThat(transport.replies.get()).isZero();
    }

    @Test
    void aLostLeaseStopsTheReplyAndAPushedCancellationToo() {
        transport.lease = task -> task.id().equals("lost") ? LeaseStatus.LOST : LeaseStatus.ACTIVE;
        var pushed = new CountDownLatch(1);
        worker((input, context) -> {
            if (context.taskExecutionId().equals("pushed")) {
                transport.listener.cancelled("pushed");
                transport.listener.cancelled("not-running");
                pushed.countDown();
            } else {
                await().atMost(Duration.ofSeconds(5)).until(context::isCancelled);
            }
            return new Out("x");
        }, settings(2, Duration.ofMillis(50), Duration.ofSeconds(5)));
        transport.pending.addAll(List.of(task("lost"), task("pushed")));

        await().atMost(Duration.ofSeconds(5)).until(() -> transport.extended.contains("lost"));
        await().pollDelay(Duration.ofMillis(300)).until(() -> true);
        assertThat(transport.replies.get()).isZero();
    }

    @Test
    void aReplyIsRetriedWhileTheEngineIsUnavailableAndDroppedWhenItIsNoLongerWanted() {
        transport.replyError = new RemoteTransportException("503", true, Duration.ofMillis(5), 503, null);
        transport.replyFailures.set(2);
        worker((input, context) -> new Out("ok"));
        transport.pending.add(task("retry"));
        await().atMost(Duration.ofSeconds(5)).until(() -> transport.completed.containsKey("retry"));
        assertThat(transport.replies.get()).isEqualTo(3);

        transport.outcome = ReplyOutcome.GONE;
        transport.pending.add(task("gone"));
        await().atMost(Duration.ofSeconds(5)).until(() -> transport.replies.get() == 4);
    }

    /**
     * A completion the engine refuses for what it carries (an output over its input limits) is refused again on
     * every delivery: left to its lease, the handler ran again and again. The task is reported failed, finally.
     */
    @Test
    void aCompletionRefusedForItsContentFailsTheTaskInsteadOfBeingLeftToTheLease() {
        transport.replyError = RemoteTransportException.invalid("the engine answered reply with HTTP 422: "
                + "a worker reply carries variable 'blob' with 1100000 characters, over the 1048576 character limit", 422);
        transport.replyFailures.set(1);
        var worker = worker((input, context) -> new Out("ok"));
        transport.pending.add(task("oversized"));

        await().atMost(Duration.ofSeconds(5)).until(() -> transport.failed.containsKey("oversized"));
        await().atMost(Duration.ofSeconds(5)).until(() -> worker.inFlight() == 0);
        assertThat(transport.replies.get()).as("the completion, once, then the failure").isEqualTo(2);
        assertThat(transport.completed).isEmpty();
        assertThat(transport.failed.get("oversized"))
                .startsWith("[non-retryable] WORKER_REPLY_REJECTED: ").contains("variable 'blob'");
    }

    @Test
    void theFailureThatReplacesARefusedCompletionQuotesABoundedRefusal() {
        var reason = RemoteWorker.refusedCompletionReason("x".repeat(5_000_000));

        assertThat(reason).startsWith("[non-retryable] WORKER_REPLY_REJECTED: ").hasSizeLessThan(2_300);
    }

    @Test
    void aReplyThatNeverGetsThroughIsLeftToTheLease() {
        transport.replyError = new RemoteTransportException("down", true);
        transport.replyFailures.set(100);
        var worker = worker((input, context) -> new Out("ok"));
        transport.pending.add(task("never"));
        await().atMost(Duration.ofSeconds(5)).until(() -> transport.replies.get() == 3);
        await().atMost(Duration.ofSeconds(5)).until(() -> worker.inFlight() == 0);

        transport.replyError = new RemoteTransportException("401", false);
        transport.pending.add(task("refused"));
        await().atMost(Duration.ofSeconds(5)).until(() -> transport.replies.get() == 4);
        await().pollDelay(Duration.ofMillis(200)).until(() -> true);
        assertThat(transport.replies.get()).as("a refusal is not retried").isEqualTo(4);
    }

    @Test
    void anEngineThatIsDownIsRetriedWithBackoffUntilItComesBack() {
        transport.receiveError = new RemoteTransportException("ConnectException", true);
        transport.receiveFailures.set(25);
        var worker = worker((input, context) -> new Out("ok"));
        await().atMost(Duration.ofSeconds(5)).until(worker::engineUnavailable);
        transport.pending.add(task("after"));

        await().atMost(Duration.ofSeconds(10)).until(() -> transport.completed.containsKey("after"));
        assertThat(worker.engineUnavailable()).isFalse();
        assertThat(transport.asked.size()).isGreaterThan(25);
    }

    @Test
    void aRefusedCredentialKeepsTheWorkerTryingAndAnEngineRetryAfterIsHonoured() {
        transport.receiveError = new RemoteTransportException("HTTP 401", false);
        transport.receiveFailures.set(2);
        var worker = worker((input, context) -> new Out("ok"));
        await().atMost(Duration.ofSeconds(5)).until(() -> transport.receiveFailures.get() == 0);
        transport.receiveError = new RemoteTransportException("HTTP 429", true, Duration.ofMillis(30), 429, null);
        transport.receiveFailures.set(1);
        transport.pending.add(task("eventually"));
        await().atMost(Duration.ofSeconds(5)).until(() -> transport.completed.containsKey("eventually"));
        assertThat(worker.engineUnavailable()).isFalse();
    }

    @Test
    void stoppingLetsRunningTasksFinishAndClosesTheTransport() {
        var started = new CountDownLatch(1);
        var worker = worker((input, context) -> {
            started.countDown();
            Thread.sleep(300);
            return new Out("finished");
        });
        transport.pending.add(task("finish"));
        await().atMost(Duration.ofSeconds(5)).until(() -> started.getCount() == 0);

        worker.stop();

        assertThat(transport.completed).containsKey("finish");
        assertThat(transport.closed).isTrue();
        assertThat(worker.isRunning()).isFalse();
        worker.stop();
    }

    @Test
    void aTaskStillRunningAfterTheGraceIsInterruptedAndNotReported() {
        var started = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        var worker = worker((input, context) -> {
            started.countDown();
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException e) {
                interrupted.set(true);
                throw e;
            }
            return new Out("never");
        }, settings(1, Duration.ofMillis(100), Duration.ofMillis(200)));
        transport.pending.add(task("slow"));
        await().atMost(Duration.ofSeconds(5)).until(() -> started.getCount() == 0);

        worker.stop();

        await().atMost(Duration.ofSeconds(2)).untilTrue(interrupted);
        await().pollDelay(Duration.ofMillis(200)).until(() -> true);
        assertThat(transport.completed).isEmpty();
        assertThat(transport.failed).as("an unfinished task is not acknowledged, not even as a failure").isEmpty();
        assertThat(transport.replies.get()).isZero();
    }

    @Test
    void stoppingEndsTheLongPollOnTheEngineAndRunsWhatItWasHandedInTheSameInstant() {
        var settings = new RemoteWorker.Settings("w-test", List.of("greetings"), 2, Duration.ofSeconds(20),
                Duration.ofSeconds(3), null, Duration.ofMillis(10), Duration.ofMillis(40), 3, Duration.ofSeconds(5));
        transport.holdUntilDeactivated = true;
        transport.onDeactivate.add(task("last-minute"));
        var worker = worker((input, context) -> new Out("Hello, " + input.name()), settings);
        await().atMost(Duration.ofSeconds(2)).until(() -> transport.asked.size() == 1);

        var started = System.nanoTime();
        worker.stop();

        assertThat(transport.deactivated.getCount()).as("the engine was told").isZero();
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).as("not the 20 s wait").isLessThan(3_000);
        assertThat(transport.completed).as("leased just before: run, not left to its lease").containsKey("last-minute");
        assertThat(transport.released).isEmpty();
    }

    @Test
    void aBusyWorkerHasNoLongPollToEndAndStopsAtOnce() {
        var release = new CountDownLatch(1);
        var worker = worker((input, context) -> {
            release.await(5, TimeUnit.SECONDS);
            return new Out("ok");
        }, settings(1, null, Duration.ofSeconds(5)));
        transport.pending.add(task("busy"));
        await().atMost(Duration.ofSeconds(2)).until(() -> worker.inFlight() == 1);
        release.countDown();
        worker.stop();
        assertThat(transport.deactivated.getCount()).as("no request open: nothing to end").isOne();
        assertThat(transport.completed).containsKey("busy");
    }

    @Test
    void heartbeatFailuresAreToleratedTheLeaseHasSlack() {
        transport.extendError = new RemoteTransportException("timeout", true);
        var release = new CountDownLatch(1);
        worker((input, context) -> {
            release.await(5, TimeUnit.SECONDS);
            return new Out("ok");
        }, settings(1, Duration.ofMillis(50), Duration.ofSeconds(5)));
        transport.pending.add(task("flaky"));
        await().atMost(Duration.ofSeconds(5)).until(() -> transport.extended.size() >= 2);
        transport.extendError = null;
        release.countDown();
        await().atMost(Duration.ofSeconds(5)).until(() -> transport.completed.containsKey("flaky"));
    }

    @Test
    void aTaskNoHandlerServesIsFailedWhenStrict() {
        var registry = new TaskRegistry(List.of(new TaskRegistration<>("other", 1, "greetings", In.class, Out.class,
                (TaskHandler<In, Out>) (input, context) -> new Out("x"))));
        var worker = new RemoteWorker(transport, settings(1, null, Duration.ofSeconds(1)), (sink, cancellations) ->
                new TaskDispatcher(registry, sink, cancellations, true, TaskTracing.NOOP));
        workers.add(worker);
        worker.start();
        worker.start();
        transport.pending.add(task("orphan"));
        await().atMost(Duration.ofSeconds(5)).until(() -> transport.failed.containsKey("orphan"));
        assertThat(transport.failed.get("orphan")).contains("No task handler registered for task 'greet@1'");
    }

    @Test
    void anUnexpectedErrorInTheDispatcherLeavesTheTaskToItsLease() {
        var worker = new RemoteWorker(transport, settings(1, null, Duration.ofSeconds(1)), (sink, cancellations) ->
                new TaskDispatcher(new TaskRegistry(List.of()), sink, cancellations, false,
                        (task, context, work) -> {
                            throw new IllegalStateException("tracing broke");
                        }));
        workers.add(worker);
        worker.start();
        transport.pending.add(task("broken"));
        await().atMost(Duration.ofSeconds(5)).until(() -> transport.pending.isEmpty() && worker.inFlight() == 0);
        assertThat(transport.replies.get()).isZero();
    }

    @Test
    void backoffGrowsWithJitterUpToItsCeiling() {
        var worker = new RemoteWorker(transport, new RemoteWorker.Settings("w", List.of("t"), 1, Duration.ofSeconds(1),
                Duration.ofSeconds(3), null, Duration.ofMillis(100), Duration.ofSeconds(1), 0, Duration.ofSeconds(1)),
                (sink, cancellations) -> new TaskDispatcher(new TaskRegistry(List.of()), sink, cancellations, false,
                        TaskTracing.NOOP));
        assertThat(worker.backoff(1).toMillis()).isBetween(50L, 100L);
        assertThat(worker.backoff(3).toMillis()).isBetween(200L, 400L);
        assertThat(worker.backoff(50).toMillis()).isBetween(500L, 1000L);
        assertThat(worker.settings().replyAttempts()).isEqualTo(1);
        worker.stop();
    }

    @Test
    void settingsAreValidated() {
        assertThatThrownBy(() -> new RemoteWorker.Settings("w", List.of(), 1, Duration.ofSeconds(1),
                Duration.ofSeconds(3), null, Duration.ofMillis(1), Duration.ofMillis(1), 1, Duration.ZERO))
                .hasMessageContaining("at least one topic");
        assertThatThrownBy(() -> new RemoteWorker.Settings("w", List.of("t"), 0, Duration.ofSeconds(1),
                Duration.ofSeconds(3), null, Duration.ofMillis(1), Duration.ofMillis(1), 1, Duration.ZERO))
                .hasMessageContaining("concurrency");
        assertThatThrownBy(() -> new RemoteWorker.Settings("w", List.of("t"), 1, Duration.ofSeconds(1),
                Duration.ofMillis(10), null, Duration.ofMillis(1), Duration.ofMillis(1), 1, Duration.ZERO))
                .hasMessageContaining("lease");
        assertThatThrownBy(() -> new RemoteWorker.Settings("w", List.of("t"), 1, Duration.ofSeconds(1),
                Duration.ofSeconds(3), Duration.ofSeconds(3), Duration.ofMillis(1), Duration.ofMillis(1), 1,
                Duration.ZERO)).hasMessageContaining("heartbeat-interval");
        assertThat(new RemoteWorker.Settings("w", List.of("t"), 1, Duration.ofSeconds(1), Duration.ofSeconds(3),
                Duration.ZERO, Duration.ofMillis(1), Duration.ofMillis(1), 1, Duration.ZERO).heartbeatInterval())
                .isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    void aRemoteTaskBecomesTheDispatchersTaskAndDescribesItself() {
        var task = new RemoteTask("id", "p", "wf", "charge", null, "payments", null, 2, 3, "l", "d");
        assertThat(task.variables()).isEmpty();
        assertThat(task.describe()).isEqualTo("charge (id) [delivery 3]");
        var requested = task.toRequested();
        assertThat(requested.taskExecutionId()).isEqualTo("id");
        assertThat(requested.stepId()).isEqualTo("charge");
        assertThat(requested.attempt()).isEqualTo(2);
        assertThat(task("x").describe()).isEqualTo("greet@1 (x)");
    }
}
