package io.mateu.workflow.application.httpworkers;

import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.infra.out.memory.InMemoryHttpTaskQueue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** Task streams: leased as activations are, flow-controlled by maxTasks, kept alive, and given back on hang-up. */
class HttpTaskStreamsTest {

    final InMemoryHttpTaskQueue queue = new InMemoryHttpTaskQueue();
    final HttpTaskSignal signal = new HttpTaskSignal();
    final HttpTaskInbox inbox = new HttpTaskInbox(queue, signal, HttpWorkerMetrics.none(), Clock.systemUTC());
    final HttpTaskService service = new HttpTaskService(queue, event -> { }, HttpWorkerMetrics.none(), Clock.systemUTC());
    HttpTaskWaiters waiters;
    HttpTaskStreams streams;

    @BeforeEach
    void setUp() {
        waiters = new HttpTaskWaiters(service, signal, HttpWorkerMetrics.none(),
                new HttpTaskWaiters.Settings(10, Duration.ofMillis(100)));
        waiters.start();
        streams = streams(Duration.ofSeconds(30), 3);
    }

    private HttpTaskStreams streams(Duration keepalive, int maxStreams) {
        return new HttpTaskStreams(service, waiters, queue, signal, new HttpTaskStreams.Settings(keepalive, maxStreams,
                Duration.ofSeconds(2), Duration.ofMillis(100), Duration.ofMillis(100)));
    }

    @AfterEach
    void tearDown() {
        streams.stop();
        waiters.stop();
    }

    private void dispatch(String id) {
        inbox.dispatched(new TaskExecutionRequested(id, "p-" + id, "wd", "charge", "charge@1",
                List.of(new Variable("amount", "1")), 1), "payments");
    }

    /** What a stream pushed. */
    static class Recorder implements HttpTaskStreams.Outlet {
        final List<HttpTask> tasks = new CopyOnWriteArrayList<>();
        final AtomicInteger pings = new AtomicInteger();
        final AtomicBoolean closed = new AtomicBoolean();
        volatile boolean broken;

        @Override
        public void task(HttpTask task) throws IOException {
            if (broken) {
                throw new IOException("broken pipe");
            }
            tasks.add(task);
        }

        @Override
        public void ping() throws IOException {
            if (broken) {
                throw new IOException("broken pipe");
            }
            pings.incrementAndGet();
        }

        @Override
        public void close() {
            closed.set(true);
        }
    }

    @Test
    void aStreamIsPushedTheTasksLeasedToItsWorker() {
        var outlet = new Recorder();
        streams.open("w1", Set.of("payments"), 5, Duration.ofSeconds(30), outlet);

        dispatch("se-1");
        dispatch("se-2");

        await().atMost(Duration.ofSeconds(5)).until(() -> outlet.tasks.size() == 2);
        var task = outlet.tasks.get(0);
        assertThat(task.workerId()).isEqualTo("w1");
        assertThat(task.leaseToken()).isNotBlank();
        assertThat(task.deliveries()).isEqualTo(1);
        assertThat(queue.find("se-1").orElseThrow().leaseToken()).isEqualTo(task.leaseToken());
    }

    @Test
    void neverMoreThanMaxTasksUnansweredAndAnAnswerFreesTheSlotAtOnce() throws Exception {
        var outlet = new Recorder();
        var stream = streams.open("w1", Set.of("payments"), 1, Duration.ofSeconds(30), outlet);
        dispatch("se-1");
        dispatch("se-2");

        await().atMost(Duration.ofSeconds(5)).until(() -> outlet.tasks.size() == 1);
        Thread.sleep(500);
        assertThat(outlet.tasks).hasSize(1);
        assertThat(stream.inFlight()).isEqualTo(1);

        var first = outlet.tasks.get(0);
        service.complete(first.id(), first.leaseToken(), first.attempt(), java.util.Map.of());

        await().atMost(Duration.ofSeconds(5)).until(() -> outlet.tasks.size() == 2);
        assertThat(outlet.tasks.get(1).id()).isNotEqualTo(first.id());
    }

    @Test
    void aTaskAnsweredElsewhereOrWhoseLeaseExpiredStopsCountingOnTheNextCheck() {
        var outlet = new Recorder();
        streams.open("w1", Set.of("payments"), 1, Duration.ofSeconds(1), outlet);
        dispatch("se-1");
        await().atMost(Duration.ofSeconds(5)).until(() -> outlet.tasks.size() == 1);
        dispatch("se-2");

        // Removed behind the stream's back (another node's answer): no local notification.
        queue.remove("se-1", null);

        await().atMost(Duration.ofSeconds(5)).until(() -> outlet.tasks.size() == 2);
        assertThat(outlet.tasks.get(1).id()).isEqualTo("se-2");

        // Never answered: once its 1s lease expires the stream has room again — and gets it redelivered.
        await().atMost(Duration.ofSeconds(8)).until(() -> outlet.tasks.size() == 3);
        assertThat(outlet.tasks.get(2).id()).isEqualTo("se-2");
        assertThat(outlet.tasks.get(2).deliveries()).isEqualTo(2);
    }

    @Test
    void anIdleStreamPingsAndAHangUpFoundByAPingClosesIt() {
        streams.stop();
        streams = streams(Duration.ofMillis(100), 3);
        var outlet = new Recorder();
        var stream = streams.open("w1", Set.of("payments"), 1, Duration.ofSeconds(30), outlet);

        await().atMost(Duration.ofSeconds(5)).until(() -> outlet.pings.get() >= 2);
        outlet.broken = true;

        await().atMost(Duration.ofSeconds(5)).until(outlet.closed::get);
        assertThat(stream.isOpen()).isFalse();
        await().atMost(Duration.ofSeconds(5)).until(() -> streams.openCount() == 0);
        await().atMost(Duration.ofSeconds(5)).until(() -> waiters.waitingCount() == 0);
    }

    @Test
    void aTaskThatCouldNotBePushedIsGivenBackForAnotherWorker() {
        var broken = new Recorder();
        broken.broken = true;
        streams.open("w1", Set.of("payments"), 1, Duration.ofSeconds(30), broken);
        dispatch("se-1");
        await().atMost(Duration.ofSeconds(5)).until(broken.closed::get);

        var healthy = new Recorder();
        streams.open("w2", Set.of("payments"), 1, Duration.ofSeconds(30), healthy);

        await().atMost(Duration.ofSeconds(5)).until(() -> healthy.tasks.size() == 1);
        assertThat(healthy.tasks.get(0).id()).isEqualTo("se-1");
        assertThat(healthy.tasks.get(0).workerId()).isEqualTo("w2");
    }

    @Test
    void closingAStreamStopsLeasingAndKeepsTheLeasesItPushed() throws Exception {
        var outlet = new Recorder();
        var stream = streams.open("w1", Set.of("payments"), 2, Duration.ofSeconds(30), outlet);
        dispatch("se-1");
        await().atMost(Duration.ofSeconds(5)).until(() -> outlet.tasks.size() == 1);

        stream.close();
        await().atMost(Duration.ofSeconds(5)).until(outlet.closed::get);
        dispatch("se-2");
        Thread.sleep(300);

        assertThat(outlet.tasks).hasSize(1);
        assertThat(queue.find("se-1").orElseThrow().leasedAt(service.now())).isTrue();
        assertThat(queue.find("se-2").orElseThrow().leaseUntil()).isNull();
    }

    @Test
    void pastMaxStreamsANewOneIsRefusedAndAfterStopEveryOneIs() {
        for (var i = 0; i < 3; i++) {
            streams.open("w" + i, Set.of("payments"), 1, Duration.ofSeconds(30), new Recorder());
        }
        assertThatThrownBy(() -> streams.open("w4", Set.of("payments"), 1, Duration.ofSeconds(30), new Recorder()))
                .isInstanceOf(HttpTaskException.class).extracting("reason").isEqualTo(HttpTaskException.Reason.OVERLOADED);

        streams.stop();
        assertThat(streams.openCount()).isZero();
        assertThatThrownBy(() -> streams.open("w5", Set.of("payments"), 1, Duration.ofSeconds(30), new Recorder()))
                .isInstanceOf(HttpTaskException.class).extracting("reason").isEqualTo(HttpTaskException.Reason.UNAVAILABLE);
    }

    @Test
    void whenTheNodesWaitingSlotsAreTakenTheStreamRetriesAndGetsItsTasksLater() throws Exception {
        waiters.stop();
        waiters = new HttpTaskWaiters(service, signal, HttpWorkerMetrics.none(),
                new HttpTaskWaiters.Settings(1, Duration.ofMillis(100)));
        waiters.start();
        streams.stop();
        streams = streams(Duration.ofSeconds(30), 3);
        var blocker = waiters.activate("long-poll", Set.of("other"), 1, Duration.ofSeconds(5), Duration.ofSeconds(1));
        var outlet = new Recorder();
        streams.open("w1", Set.of("payments"), 1, Duration.ofSeconds(30), outlet);
        dispatch("se-1");

        assertThat(blocker.get(5, java.util.concurrent.TimeUnit.SECONDS)).isEmpty();
        await().atMost(Duration.ofSeconds(5)).until(() -> outlet.tasks.size() == 1);
    }
}
