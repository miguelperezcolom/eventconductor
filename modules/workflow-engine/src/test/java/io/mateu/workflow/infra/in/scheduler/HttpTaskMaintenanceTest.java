package io.mateu.workflow.infra.in.scheduler;

import org.junit.jupiter.api.parallel.Isolated;

import io.mateu.workflow.application.httpworkers.HttpTask;
import io.mateu.workflow.application.httpworkers.HttpTaskService;
import io.mateu.workflow.application.httpworkers.HttpTaskSignal;
import io.mateu.workflow.application.httpworkers.HttpWorkerMetrics;
import io.mateu.workflow.infra.out.memory.InMemoryHttpTaskQueue;
import io.mateu.workflow.time.EngineClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** The HTTP worker queue's scheduler pass: purges, gauges, and the wake-up — on demand and in the background. */
// Changes JVM-wide state (the engine clock, system properties or logging), so it runs with no other test class.
@Isolated
class HttpTaskMaintenanceTest {

    final InMemoryHttpTaskQueue queue = new InMemoryHttpTaskQueue();
    final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    final HttpWorkerMetrics metrics = new HttpWorkerMetrics(() -> registry);
    final AtomicInteger raised = new AtomicInteger();
    final HttpTaskSignal signal = new HttpTaskSignal() {
        @Override
        public void raise() {
            raised.incrementAndGet();
        }
    };
    final HttpTaskService service = new HttpTaskService(queue, event -> { }, metrics, Clock.systemUTC());

    @AfterEach
    void resetClock() {
        EngineClock.reset();
    }

    /** The step executions that finished (or are gone): what the engine's repository answers in production. */
    final Set<String> finished = new HashSet<>();

    private HttpTaskMaintenance maintenance(boolean background) {
        return new HttpTaskMaintenance(queue, service, signal, metrics, Duration.ofMillis(20), Duration.ofDays(7),
                background, task -> finished.contains(task.id()));
    }

    private void queue(String id, LocalDateTime createdAt) {
        queue.offer(HttpTask.queued(id, "p", "wd", "s", "", "payments", List.of(), 1, createdAt));
    }

    private static void tenDaysLater() {
        // The test kit's move: business time jumps ten days; leases (wall time) are untouched.
        EngineClock.set(Clock.fixed(Instant.now().plus(Duration.ofDays(10)), ZoneId.systemDefault()));
    }

    @Test
    void orphansArePurgedOnceBusinessTimePassesTheirRetention() {
        queue("old", EngineClock.now());
        queue("new", EngineClock.now().plusDays(6));
        finished.addAll(List.of("old", "new"));
        var pass = maintenance(false);

        assertThat(pass.runOnce()).isZero();
        tenDaysLater();

        assertThat(pass.runOnce()).isEqualTo(1);
        assertThat(queue.find("old")).isEmpty();
        assertThat(queue.find("new")).isPresent();
    }

    @Test
    void anOldTaskWhoseStepStillWaitsForItIsNotAnOrphan() {
        // Nobody served the topic for ten days; another task has been held, heartbeating, as long.
        queue("old-waiting", EngineClock.now());
        queue("old-running", EngineClock.now().plusSeconds(1));
        queue("old-finished", EngineClock.now().plusSeconds(2));
        var held = service.claim("w1", List.of("payments"), 2, Duration.ofSeconds(60)).stream()
                .filter(task -> task.id().equals("old-running")).findFirst().orElseThrow();
        queue.release("old-waiting", queue.find("old-waiting").orElseThrow().leaseToken());
        finished.add("old-finished");
        tenDaysLater();

        assertThat(maintenance(false).runOnce()).isEqualTo(1);

        assertThat(queue.find("old-finished")).isEmpty();
        assertThat(queue.find("old-waiting")).isPresent();
        assertThat(service.heartbeat("old-running", held.leaseToken(), Duration.ofSeconds(60)).cancelled()).isFalse();
        service.complete("old-running", queue.find("old-running").orElseThrow().leaseToken(), 1, java.util.Map.of("paid", "true"));
        assertThat(queue.find("old-running")).isEmpty();
    }

    @Test
    void withNothingToTellAnOrphanByNoTaskIsPurgedForItsAge() {
        queue("old", EngineClock.now());
        tenDaysLater();

        var pass = new HttpTaskMaintenance(queue, service, signal, metrics, Duration.ofMillis(20), Duration.ofDays(7),
                false);

        assertThat(pass.runOnce()).isZero();
        assertThat(queue.find("old")).isPresent();
    }

    @Test
    void aDispatchQueuedWhileItsPredecessorWasJudgedIsKept() {
        queue("retried", EngineClock.now());
        tenDaysLater();
        var pass = new HttpTaskMaintenance(queue, service, signal, metrics, Duration.ofMillis(20), Duration.ofDays(7),
                false, task -> {
                    // The step's first dispatch had failed; it is retried just as the pass looks at it.
                    queue.offer(HttpTask.queued("retried", "p", "wd", "s", "", "payments", List.of(), 2,
                            EngineClock.now()));
                    return true;
                });

        assertThat(pass.runOnce()).isZero();
        assertThat(queue.find("retried").orElseThrow().attempt()).isEqualTo(2);
    }

    @Test
    void oldTasksStillOwedDoNotHideTheOrphansBehindThem() {
        int live = HttpTaskMaintenance.ORPHAN_BATCH + 50;
        for (int i = 0; i < live; i++) {
            queue(String.format("a-live-%04d", i), EngineClock.now());
        }
        queue("z-orphan", EngineClock.now());
        finished.add("z-orphan");
        tenDaysLater();
        var pass = maintenance(false);

        assertThat(pass.runOnce()).isZero();          // the first batch: all still owed
        assertThat(pass.runOnce()).isEqualTo(1);      // the next one carries on and reaches the orphan
        assertThat(queue.find("z-orphan")).isEmpty();
        assertThat(queue.counts(service.now()).available()).isEqualTo(live);
        assertThat(pass.runOnce()).isZero();          // and the walk starts over
    }

    @Test
    void theGaugesAreRefreshedAndWaitersWokenWhenSomethingIsAvailable() {
        queue("a", EngineClock.now());
        queue("b", EngineClock.now());
        service.claim("w1", List.of("payments"), 1, Duration.ofSeconds(60));

        maintenance(false).runOnce();

        assertThat(registry.find("eventconductor.workers.http.queued").tag("state", "available").gauge().value())
                .isEqualTo(1);
        assertThat(registry.find("eventconductor.workers.http.queued").tag("state", "leased").gauge().value())
                .isEqualTo(1);
        assertThat(raised.get()).isEqualTo(1);
    }

    @Test
    void inTheBackgroundItRunsByItselfAndSurvivesAFailingPass() {
        var failing = new HttpTaskMaintenance(new InMemoryHttpTaskQueue() {
            @Override
            public synchronized int purge(LocalDateTime now) {
                throw new IllegalStateException("db down");
            }
        }, service, signal, metrics, Duration.ofMillis(20), Duration.ofDays(7), true);
        failing.start();
        failing.stop();

        queue("a", EngineClock.now());
        var pass = maintenance(true);
        pass.start();
        try {
            await().atMost(Duration.ofSeconds(5)).until(() -> raised.get() > 0);
        } finally {
            pass.stop();
        }
        var idle = maintenance(false);
        idle.start();
        idle.stop();
    }
}
