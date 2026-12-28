package io.mateu.workflow.infra.out.mongo;

import org.junit.jupiter.api.parallel.Isolated;

import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import io.mateu.workflow.application.flowcontrol.FlowControlStore;
import io.mateu.workflow.application.out.InvocationRepository;
import io.mateu.workflow.application.out.LockService;
import io.mateu.workflow.application.out.ProcessUpdateRepository;
import io.mateu.workflow.application.ratelimit.RateLimitStore;
import io.mateu.workflow.application.sync.Invocation;
import io.mateu.workflow.application.updates.ProcessUpdate;
import io.mateu.workflow.domain.aggregates.AiUsageRecord;
import io.mateu.workflow.domain.aggregates.CronFileSchedule;
import io.mateu.workflow.domain.aggregates.CronSchedule;
import io.mateu.workflow.domain.aggregates.Schedule;
import io.mateu.workflow.domain.aggregates.SchedulePause;
import io.mateu.workflow.domain.aggregates.TriggerPause;
import io.mateu.workflow.domain.batch.BatchOperation;
import io.mateu.workflow.domain.batch.BatchOperationStatus;
import io.mateu.workflow.dtos.TraceContext;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The Mongo stores the end-to-end suite drives only indirectly, held here to the rules of their memory
 * twins: uniqueness, ordering, first-write-wins, cancel-beats-progress, FIFO lock hand-over, rollback.
 */
// Changes JVM-wide state (the engine clock, system properties or logging), so it runs with no other test class.
@Isolated
@Execution(ExecutionMode.CONCURRENT)
@ResourceLock("db-mongo")
class MongoStoresTest {

    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 17, 10, 0);

    @Test
    void locksAreReentrantQueueFifoAndHandOverOnRelease() {
        var locks = new MongoLockService(MongoTestDatabase.fresh());
        locks.init();
        assertThat(locks.acquire("room", "101", "p1", "s1")).isEqualTo(LockService.Outcome.ACQUIRED);
        assertThat(locks.acquire("room", "101", "p1", "s1")).isEqualTo(LockService.Outcome.ACQUIRED);
        assertThat(locks.acquire("room", "101", "p2", "s2")).isEqualTo(LockService.Outcome.ENQUEUED);
        assertThat(locks.acquire("room", "101", "p2", "s2")).isEqualTo(LockService.Outcome.ENQUEUED);
        assertThat(locks.acquire("room", "101", "p3", "s3")).isEqualTo(LockService.Outcome.ENQUEUED);
        assertThat(locks.tryAcquire("room", "101", "p4")).isEqualTo(LockService.Outcome.BUSY);
        assertThat(locks.holdsOrAwaitsAny(List.of("p3"))).isTrue();

        assertThat(locks.release("room", "101", "p9")).isEmpty();
        assertThat(locks.release("room", "101", "p1"))
                .contains(new LockService.Grant("room", "101", "p2", "s2"));
        assertThat(locks.releaseAll("p2")).containsExactly(new LockService.Grant("room", "101", "p3", "s3"));
        locks.woken(new LockService.Grant("room", "101", "p3", "s3"));
        assertThat(locks.expireLeases(LocalDateTime.now().plusDays(1))).isEmpty();
        assertThat(locks.holdsOrAwaitsAny(List.of("p3"))).isFalse();
        assertThat(locks.tryAcquire("room", "101", "p4")).isEqualTo(LockService.Outcome.ACQUIRED);
    }

    @Test
    void aMessageDeliveryIsTakenOnceAndForgottenPastItsRetention() {
        var deliveries = new MongoMessageDeliveryRepository(MongoTestDatabase.fresh());
        var now = java.time.Instant.now();
        assertThat(deliveries.takenBy("d")).isEmpty();
        deliveries.take("d", List.of("s1", "s2"), now);
        assertThat(deliveries.takenBy("d")).contains(List.of("s1", "s2"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> deliveries.take("d", List.of("s3"), now))
                .isInstanceOf(io.mateu.workflow.application.out.ConcurrentProcessAccessException.class);
        assertThat(deliveries.purgeTakenBefore(now.minusSeconds(60))).isZero();
        assertThat(deliveries.purgeTakenBefore(now.plusSeconds(60))).isEqualTo(1);
        assertThat(deliveries.takenBy("d")).isEmpty();
    }

    @Test
    void aMutexKeepsASecondHolderOutUntilTheFirstIsDone() throws Exception {
        var mongo = MongoTestDatabase.fresh();
        var first = new MongoMutex(mongo, "m", 60_000);
        var second = new MongoMutex(mongo, "m", 60_000); // another node
        var inside = new CountDownLatch(1);
        var leave = new CountDownLatch(1);
        var thread = new Thread(() -> first.with("x", () -> {
            inside.countDown();
            try {
                leave.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        }));
        thread.start();
        assertThat(inside.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(second.tryWith("x", 100, TimeUnit.MILLISECONDS, () -> "no")).isNull();
        leave.countDown();
        thread.join();
        assertThat(second.tryWith("x", 5, TimeUnit.SECONDS, () -> "yes").value()).isEqualTo("yes");
        assertThat(first.with("x", () -> first.with("x", () -> "reentrant"))).isEqualTo("reentrant");
    }

    @Test
    void theProcessLockRunsTheActionAndRefusesWhileAnotherNodeHoldsIt() {
        var mongo = MongoTestDatabase.fresh();
        var lock = new MongoProcessLockService(mongo);
        lock.lockTimeoutSeconds = 1;
        lock.init();
        var ran = new AtomicBoolean();
        assertThat(lock.runExclusively("p1", () -> ran.set(true))).isTrue();
        assertThat(ran).isTrue();
        var other = new MongoProcessLockService(mongo);
        other.lockTimeoutSeconds = 1;
        other.init();
        assertThat(lock.runExclusively("p1", () -> assertThat(other.runExclusively("p1", () -> {
        })).isFalse())).isTrue();
    }

    @Test
    void flowControlRollsBackWhatAFailedActionWrote() {
        var store = new MongoFlowControlStore(MongoTestDatabase.fresh());
        store.init();
        store.withKey("k1", "scope", "fk", tx -> {
            tx.saveState(tx.state().withWindow(T0, 1));
            tx.savePending(new FlowControlStore.Pending("a", "k1", FlowControlStore.Kind.THROTTLE, "wf", "{}", T0, T0, 0));
            return null;
        });
        assertThatThrownBy(() -> store.withKey("k1", "scope", "fk", tx -> {
            tx.saveState(tx.state().withWindow(T0, 5));
            tx.deletePending("a");
            tx.savePending(new FlowControlStore.Pending("b", "k1", FlowControlStore.Kind.DEBOUNCE, "wf", "{}", T0, T0, 2));
            throw new IllegalStateException("boom");
        })).hasMessage("boom");
        store.withKey("k1", "scope", "fk", tx -> {
            assertThat(tx.state().windowCount()).isEqualTo(1);
            assertThat(tx.queued()).extracting(FlowControlStore.Pending::id).containsExactly("a");
            assertThat(tx.debounce()).isEmpty();
            return null;
        });
        assertThat(store.dueKeys(T0.plusSeconds(1), 10)).containsExactly("k1");
        assertThat(store.nextDueAt()).contains(T0);
        assertThat(store.pending(FlowControlStore.Kind.THROTTLE)).isEqualTo(1);
    }

    @Test
    void aRateWindowHandsOutItsPermitsOnlyAndDeferredTasksAreClaimedOnce() {
        var store = new MongoRateLimitStore(MongoTestDatabase.fresh());
        var period = Duration.ofMinutes(1);
        assertThat(store.tryAcquire("t", 2, period, T0)).isTrue();
        assertThat(store.tryAcquire("t", 2, period, T0.plusSeconds(1))).isTrue();
        assertThat(store.tryAcquire("t", 2, period, T0.plusSeconds(2))).isFalse();
        assertThat(store.windowEnd("t", period)).contains(T0.plus(period));
        assertThat(store.tryAcquire("t", 2, period, T0.plus(period))).isTrue();

        store.defer(new RateLimitStore.Deferred("s1", "p1", "t", 0, T0));
        store.defer(new RateLimitStore.Deferred("s2", "p2", "t", 5, T0.plusSeconds(1)));
        store.defer(new RateLimitStore.Deferred("s1", "p1", "t", 9, T0));
        assertThat(store.hasDeferred("t")).isTrue();
        assertThat(store.deferredTopics()).containsExactly("t");
        assertThat(store.deferred("t", 10)).extracting(RateLimitStore.Deferred::stepExecutionId).containsExactly("s2", "s1");
        assertThat(store.claim("s2")).isTrue();
        assertThat(store.claim("s2")).isFalse();
        assertThat(store.deferredCount()).isEqualTo(1);
    }

    /** No transaction holds the claim and the dispatch together: a node may die between the two. */
    @Test
    void aTaskClaimedByANodeThatDiedBeforeDispatchingItWaitsAgain() {
        var store = new MongoRateLimitStore(MongoTestDatabase.fresh());
        store.claimLeaseMs = -1; // the claimer's time is up at once
        store.defer(new RateLimitStore.Deferred("s1", "p1", "t", 0, T0));
        assertThat(store.claim("s1")).isTrue();
        assertThat(store.deferred("t", 10)).extracting(RateLimitStore.Deferred::stepExecutionId).containsExactly("s1");

        assertThat(store.claim("s1")).isTrue();
        store.dispatched("s1");
        assertThat(store.hasDeferred("t")).isFalse();
    }

    /** With an embedded worker the dispatch is the work. */
    @Test
    void aTaskStillBeingDispatchedIsNotAnotherNodesHoweverLongItTakes() throws Exception {
        var mongo = MongoTestDatabase.fresh();
        var store = new MongoRateLimitStore(mongo);
        store.claimLeaseMs = 300;
        store.defer(new RateLimitStore.Deferred("s1", "p1", "t", 0, T0));
        assertThat(store.claim("s1")).isTrue();
        Thread.sleep(1_000);
        assertThat(new MongoRateLimitStore(mongo).claim("s1")).isFalse();
        store.dispatched("s1");
        assertThat(store.hasDeferred("t")).isFalse();
    }

    @Test
    void aClaimedTaskWhoseDispatchFailedWaitsAgainAtOnce() {
        var store = new MongoRateLimitStore(MongoTestDatabase.fresh());
        var task = new RateLimitStore.Deferred("s1", "p1", "t", 0, T0);
        store.defer(task);
        assertThat(store.claim("s1")).isTrue();
        assertThat(store.hasDeferred("t")).isFalse();
        store.defer(task);
        assertThat(store.hasDeferred("t")).isTrue();
    }

    @Test
    void aWaiterHandedTheLockIsOfferedForWakingUntilItIsWoken() {
        var locks = new MongoLockService(MongoTestDatabase.fresh());
        locks.init();
        var grant = new LockService.Grant("room", "101", "p2", "s2");
        locks.acquire("room", "101", "p1", "s1");
        locks.acquire("room", "101", "p2", "s2");
        locks.acquire("room", "101", "p3", "s3");
        var later = LocalDateTime.now().plusDays(1);
        locks.expireLeases(later, holder -> false, g -> {
            assertThat(g).isEqualTo(grant);
            throw new org.springframework.dao.DataAccessResourceFailureException("gone");
        });

        // It never ran, so its lease does not count, however late it is.
        assertThat(locks.expireLeases(later)).containsExactly(grant);
        // Woken: from now on it is a holder like any other.
        assertThat(locks.expireLeases(LocalDateTime.now())).isEmpty();
        assertThat(locks.expireLeases(later)).containsExactly(new LockService.Grant("room", "101", "p3", "s3"));
    }

    @Test
    void aWaiterThatCanNeverBeWokenDoesNotKeepTheLockForEver() {
        var locks = new MongoLockService(MongoTestDatabase.fresh());
        locks.init();
        locks.acquire("room", "101", "p1", "s1");
        locks.acquire("room", "101", "p2", "gone");
        var later = LocalDateTime.now().plusDays(1);
        locks.expireLeases(later, holder -> false, g -> {
            throw new IllegalArgumentException("no such step");
        });
        assertThat(locks.expireLeases(later)).isEmpty();
        assertThat(locks.tryAcquire("room", "101", "p9")).isEqualTo(LockService.Outcome.ACQUIRED);
    }

    /** Two nodes, and a pass that takes longer than the lease. */
    @Test
    void oneNodeRunsAJobAtATimeHoweverLongItTakes() throws Exception {
        var mongo = MongoTestDatabase.fresh();
        var first = new MongoSchedulerLock(mongo, 300);
        var second = new MongoSchedulerLock(mongo, 300);
        var inside = new CountDownLatch(1);
        var leave = new CountDownLatch(1);
        var thread = new Thread(() -> first.runExclusively(7, () -> {
            inside.countDown();
            try {
                leave.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        thread.start();
        assertThat(inside.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(1_000);

        assertThat(second.runExclusively(7, () -> { })).isFalse();
        assertThat(second.runExclusively(8, () -> { })).as("another job").isTrue();
        leave.countDown();
        thread.join(5_000);
        assertThat(second.runExclusively(7, () -> { })).isTrue();
    }

    @Test
    void aCancelWinsOverTheProgressSavedAfterIt() {
        var store = new MongoBatchOperationRepository(MongoTestDatabase.fresh());
        var op = batch("b1", BatchOperationStatus.RUNNING, T0);
        store.create(op);
        store.create(batch("b0", BatchOperationStatus.CREATED, T0.minusMinutes(1)));
        assertThat(store.findNextActive()).map(BatchOperation::id).contains("b1");
        assertThat(store.findRecent(5)).extracting(BatchOperation::id).containsExactly("b1", "b0");
        assertThat(store.saveProgress(op)).isEqualTo(BatchOperationStatus.RUNNING);
        assertThat(store.cancel("b1", T0.plusMinutes(1))).isTrue();
        assertThat(store.cancel("b1", T0.plusMinutes(2))).isFalse();
        assertThat(store.saveProgress(op)).isEqualTo(BatchOperationStatus.CANCELLED);
        assertThat(store.findById("b1")).map(BatchOperation::status).contains(BatchOperationStatus.CANCELLED);
    }

    @Test
    void anIdempotencyKeyIsTakenOnceAndAFailedCreationGivesItBack() {
        var mongo = MongoTestDatabase.fresh();
        var invocations = new MongoInvocationRepository(mongo);
        var invocation = new Invocation("i1", "wf", "key", "h", "p1", T0, T0, T0.plusHours(1), null);
        invocations.createWith(invocation, () -> {
        });
        assertThatThrownBy(() -> invocations.createWith(
                new Invocation("i2", "wf", "key", "h", "p2", T0, T0, T0.plusHours(1), null), () -> {
                }))
                .isInstanceOf(InvocationRepository.DuplicateInvocationException.class);
        assertThatThrownBy(() -> invocations.createWith(
                new Invocation("i3", "wf", "other", "h", "p3", T0, T0, T0.plusHours(1), null), () -> {
                    throw new IllegalStateException("no");
                })).hasMessage("no");
        assertThat(invocations.findByKey("wf", "other")).isEmpty();
        assertThat(invocations.findByKey("wf", "key")).contains(invocation);
        assertThat(invocations.findByProcessId("p1")).contains(invocation);
        assertThat(invocations.findById("i1")).contains(invocation);
        assertThat(invocations.purgeExpired(T0.plusHours(2))).isEqualTo(1);
        assertThat(invocations.deleteByProcessIds(List.of("p1"))).isZero();

        var updates = new MongoProcessUpdateRepository(mongo);
        var update = new ProcessUpdate("u1", "p1", "wf", "add", "k", "h", "{}", ProcessUpdate.Status.values()[0], null, null,
                "me", false, T0, null, T0.plusHours(1));
        updates.insert(update);
        assertThatThrownBy(() -> updates.insert(new ProcessUpdate("u2", "p1", "wf", "add", "k", "h", "{}",
                ProcessUpdate.Status.values()[0], null, null, "me", false, T0, null, T0.plusHours(1))))
                .isInstanceOf(ProcessUpdateRepository.DuplicateUpdateException.class);
        updates.inTransaction(() -> updates.save(update));
        assertThat(updates.findByKey("p1", "k")).contains(update);
        assertThat(updates.findByProcessId("p1")).containsExactly(update);
        assertThat(updates.findById("u1")).contains(update);
        assertThat(updates.findFinishedAmong(List.of("u1"))).hasSize(update.isFinal() ? 1 : 0);
        assertThat(updates.expireKeys(T0.plusHours(2))).isEqualTo(1);
        assertThat(updates.findByKey("p1", "k")).isEmpty();
        assertThat(updates.deleteByProcessIds(List.of("p1"))).isEqualTo(1);
    }

    @Test
    void receiptsPausesSchedulesTracesAndUsageKeepTheirMemoryRules() {
        MongoTemplate mongo = MongoTestDatabase.fresh();
        var receipts = new MongoEventReceiptRepository(mongo);
        assertThat(receipts.recent(5, null)).isEmpty();
        assertThat(receipts.exists("r1")).isFalse();
        assertThat(receipts.purgeReceivedBefore(Instant.now())).isZero();

        var pauses = new MongoSchedulePauseRepository(mongo);
        pauses.save(new SchedulePause("c1", Instant.parse("2026-12-17T10:00:00Z"), "me"));
        pauses.save(new SchedulePause("c1", Instant.parse("2026-12-17T11:00:00Z"), "you"));
        assertThat(pauses.findAll().get("c1").pausedBy()).isEqualTo("me");
        pauses.deleteAll(List.of("c1"));
        assertThat(pauses.findAll()).isEmpty();

        var triggerPauses = new MongoTriggerPauseRepository(mongo);
        triggerPauses.save(new TriggerPause("t1", Instant.parse("2026-12-17T10:00:00Z"), "me"));
        assertThat(triggerPauses.findAll()).containsKey("t1");
        triggerPauses.delete("t1");
        assertThat(triggerPauses.findAll()).isEmpty();

        var crons = new MongoCronScheduleRepository(mongo);
        var fromFile = new CronFileSchedule("git:a", 0, "wf", new CronSchedule("nightly", "0 0 * * *", null, Map.of()));
        crons.replace("git:a", List.of(fromFile));
        crons.save(new CronFileSchedule(Schedule.API_SOURCE, 0, "wf", new CronSchedule("api-1", "0 1 * * *", null, Map.of())));
        crons.save(new CronFileSchedule(Schedule.API_SOURCE, 0, "wf", new CronSchedule("api-1", "0 2 * * *", null, Map.of())));
        assertThat(crons.findAll()).hasSize(2);
        assertThatThrownBy(() -> crons.replace(Schedule.API_SOURCE, List.of())).isInstanceOf(IllegalArgumentException.class);
        crons.deleteApiSchedules(List.of("api-1"));
        crons.replace("git:a", List.of());
        assertThat(crons.findAll()).isEmpty();

        var traces = new MongoProcessTraceContextRepository(mongo);
        traces.save("p1", TraceContext.of("00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01", null, null));
        assertThat(traces.findByProcessId("p1")).isPresent();
        traces.deleteAllByProcessId(List.of("p1"));
        assertThat(traces.findByProcessId("p1")).isEmpty();

        var usage = new MongoAiUsageRepository(mongo);
        var record = new AiUsageRecord("u1", "p1", "wf", "s1", "ask", "LLM_CALL", 1, "ok", "anthropic", "m",
                10L, 5L, 15L, null, new BigDecimal("0.01"), "USD", "table", T0);
        assertThat(usage.saveIfAbsent(record)).isTrue();
        assertThat(usage.saveIfAbsent(record)).isFalse();
        assertThat(usage.findByProcessId("p1")).containsExactly(record);
        assertThat(usage.summarize("wf", T0.minusDays(1), T0.plusDays(1))).singleElement()
                .satisfies(row -> assertThat(row.calls()).isEqualTo(1));
        usage.deleteByProcessIds(List.of("p1"));
        assertThat(usage.findByProcessId("p1")).isEmpty();
    }

    private static BatchOperation batch(String id, BatchOperationStatus status, LocalDateTime created) {
        return new BatchOperation(id, null, null, Map.of(), status, 0, 0, 0, 0, Map.of(), null, List.of(), null,
                created, null, null, created, null);
    }

    /** MongoDB undoes what fails, not what dies half way: the start was deleted first, and never made. */
    @Test
    void aWaitingStartSurvivesTheNodeDyingWhileItIsReleased() {
        var store = new MongoFlowControlStore(MongoTestDatabase.fresh());
        store.init();
        try {
            io.mateu.workflow.application.flowcontrol.FlowControlServiceTest.aStartSurvivesTheNodeDyingWhileItIsReleased(store);
        } finally {
            io.mateu.workflow.time.EngineClock.reset();
        }
    }

    /** The key was taken before the process was made: a retry was told "not yet" for a process nobody would make. */
    @Test
    void anIdempotencyKeyWhoseNodeDiedBeforeItsProcessWasMadeIsFreeAgain() {
        var mongo = MongoTestDatabase.fresh();
        var invocations = new MongoInvocationRepository(mongo);
        class Crash extends Error {
        }
        var orphan = new Invocation("i1", "wf", "key", "h", "p1", T0, T0, T0.plusHours(1), null);
        assertThatThrownBy(() -> invocations.createWith(orphan, () -> {
            throw new Crash();
        })).isInstanceOf(Crash.class);
        assertThat(invocations.findByKey("wf", "key")).as("it may still be at it").contains(orphan);

        mongo.getCollection(MongoInvocationRepository.COLLECTION).updateOne(new org.bson.Document("_id", "i1"),
                new org.bson.Document("$set", new org.bson.Document(MongoInvocationRepository.CREATING,
                        new java.util.Date(System.currentTimeMillis() - 2 * MongoInvocationRepository.CREATION_MS))));
        assertThat(invocations.findByKey("wf", "key")).isEmpty();
        var retry = new Invocation("i2", "wf", "key", "h", "p2", T0, T0, T0.plusHours(1), null);
        invocations.createWith(retry, () -> {
        });
        assertThat(invocations.findByKey("wf", "key")).contains(retry);
    }

    /** One document read, changed and written back: two nodes at once, and one's schedules were gone. */
    @Test
    void schedulesSavedByTwoNodesAtOnceAreAllKept() throws Exception {
        var mongo = MongoTestDatabase.fresh();
        var nodes = List.of(new MongoCronScheduleRepository(mongo), new MongoCronScheduleRepository(mongo));
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var saving = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int n = 0; n < 2; n++) {
                int node = n;
                saving.add(pool.submit(() -> {
                    for (int i = 0; i < 30; i++) {
                        nodes.get(node).save(new CronFileSchedule(Schedule.API_SOURCE, 0, "wf",
                                new CronSchedule("n" + node + "-" + i, "0 1 * * *", null, Map.of())));
                    }
                }));
            }
            for (var one : saving) {
                one.get(60, TimeUnit.SECONDS);
            }
        }
        assertThat(nodes.getFirst().findAll()).hasSize(60);
    }

    @Test
    void aWaitingStartIsSetAsideAndComesBack() {
        var store = new MongoFlowControlStore(MongoTestDatabase.fresh());
        store.init();
        store.withKey("k7", "start:wf", "a", tx -> {
            tx.savePending(new FlowControlStore.Pending("k7-001", "k7", FlowControlStore.Kind.THROTTLE, "wf", "{}", T0, T0, 1));
            tx.savePending(tx.queued().getFirst().withKind(FlowControlStore.Kind.THROTTLE_ASIDE).withDueAt(T0.plusMinutes(5)));
            tx.savePending(new FlowControlStore.Pending("k7-d1", "k7", FlowControlStore.Kind.DEBOUNCE_ASIDE, "wf", "{}",
                    T0.plusMinutes(5), T0, 3));
            return null;
        });
        store.withKey("k7", null, null, tx -> {
            assertThat(tx.queued()).isEmpty();
            assertThat(tx.debounce()).isEmpty();
            assertThat(tx.setAside()).extracting(FlowControlStore.Pending::id).containsExactlyInAnyOrder("k7-001", "k7-d1");
            tx.savePending(tx.setAside().stream().filter(p -> p.id().equals("k7-001")).findFirst().orElseThrow().withKind(FlowControlStore.Kind.THROTTLE));
            return null;
        });
        assertThat(store.dueKeys(T0.plusMinutes(5), 10)).containsExactly("k7");
        assertThat(store.pending(FlowControlStore.Kind.THROTTLE)).isEqualTo(1);
        assertThat(store.pending(FlowControlStore.Kind.DEBOUNCE_ASIDE)).isEqualTo(1);
    }

    /** What a failed process gives up: its places in the queues, not what it has. */
    @Test
    void leavingTheQueuesKeepsWhatIsHeld() {
        var locks = new MongoLockService(MongoTestDatabase.fresh());
        locks.init();
        locks.acquire("booking", "B-1", "p1", null);
        locks.acquire("room", "101", "p2", null);
        locks.acquire("booking", "B-1", "p2", "s2");
        locks.acquire("booking", "B-1", "p3", null);
        assertThat(locks.heldBy("p2")).containsExactly(new LockService.Held("room", "101"));

        locks.leaveQueues("p2");

        assertThat(locks.heldBy("p2")).containsExactly(new LockService.Held("room", "101"));
        assertThat(locks.release("booking", "B-1", "p1")).map(LockService.Grant::processId).contains("p3");
        assertThat(locks.heldBy("p1")).isEmpty();
    }
}
