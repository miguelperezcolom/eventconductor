package io.mateu.workflow.application.out;

import java.util.List;
import java.util.Optional;

/**
 * A named, per-key mutual-exclusion lock with a FIFO wait queue, created on the fly.
 *
 * <p>A lock is identified by {@code (lockName, lockKey)}: {@code lockName} is the lock domain a
 * definition declares (e.g. {@code "booking"}), {@code lockKey} is the evaluated key (e.g. the
 * {@code bookingId}). The first caller to ask for a key that nobody holds gets it; the rest are
 * enqueued and admitted, one at a time, in the order they arrived. This is what serializes every
 * process (or critical section) that targets the same entity.
 *
 * <p>Two implementations back this port, chosen by {@code workflow.persistence}: an in-heap one for
 * {@code memory} mode and a JDBC one for {@code jpa} mode that coordinates across pods through the
 * database. The engine always drives acquire/release from inside the per-process lock
 * ({@code ProcessLockService}), so within one process these calls are already serial; the JDBC
 * implementation's row lock is what serializes them across processes and pods.
 *
 * <p>See {@code LOCK-SERIALIZATION-PLAN.md} at the repository root for the full design.
 */
public interface LockService {

    /** Whether {@link #acquire} took the lock or parked the caller in the queue. */
    enum Outcome {
        /** The caller now holds the lock (or already held it — acquisition is reentrant). */
        ACQUIRED,
        /** Another process holds the lock; the caller was appended to the FIFO wait queue. */
        ENQUEUED,
        /** Another process holds the lock and the caller was NOT queued ({@link #tryAcquire}). */
        BUSY
    }

    /**
     * A lock handed to a waiter when the previous holder released it. The caller of
     * {@link #release}/{@link #releaseAll} is responsible for waking {@link #processId()} so its
     * step-over runs and the newly-granted holder can proceed.
     */
    record Grant(String lockName, String lockKey, String processId, String stepExecutionId) {}

    /**
     * The longest key this store can lock on. The callers check it first and fail what asked for a longer one, with
     * the reason: refused by the store, in the transaction that moves the process, it left the process RUNNING for good.
     */
    default int maxKeyLength() {
        return Integer.MAX_VALUE;
    }

    /**
     * Try to take {@code (lockName, lockKey)} for {@code processId}. {@code stepExecutionId} is the
     * waiting step for a step-level lock, or {@code null} for a process-level lock.
     *
     * <p>Reentrant: a process re-acquiring a lock it already holds gets {@link Outcome#ACQUIRED}
     * again without perturbing the queue. Enqueuing is idempotent: a process already waiting on the
     * key is not queued twice.
     */
    Outcome acquire(String lockName, String lockKey, String processId, String stepExecutionId);

    /** One lock a process asks for with others; {@code stepExecutionId} as in {@link #acquire}. */
    record Request(String lockName, String lockKey, String stepExecutionId) {}

    /**
     * {@link #acquire} for the locks a process takes at once, with no other process in between: of two that ask for
     * the same ones, one is before the other in the queue of every lock. One by one, each could get the lock the
     * other waits for.
     *
     * @return the outcome of each request, in the order of {@code requests}
     */
    List<Outcome> acquireAll(List<Request> requests, String processId);

    /** The order in which every process asks for locks it takes at once. */
    java.util.Comparator<Request> TOGETHER = java.util.Comparator.comparing(Request::lockName)
            .thenComparing(Request::lockKey);

    /** {@link #acquire} for each, in the order of {@link #TOGETHER}; the outcomes in the order of {@code requests}. */
    default List<Outcome> acquireEach(List<Request> requests, String processId) {
        var outcomes = new java.util.IdentityHashMap<Request, Outcome>();
        requests.stream().sorted(TOGETHER).forEach(request -> outcomes.put(request,
                acquire(request.lockName(), request.lockKey(), processId, request.stepExecutionId())));
        return requests.stream().map(outcomes::get).toList();
    }

    /**
     * Take {@code (lockName, lockKey)} for {@code processId} only if nobody else holds it — never
     * joining the queue. Returns {@link Outcome#ACQUIRED} (reentrant, as {@link #acquire}) or
     * {@link Outcome#BUSY}. For callers that would rather be refused than wait: a synchronous
     * invocation of a definition that says {@code onLockBusy: FAIL}. Joins the caller's transaction
     * where there is one, so a creation that is rolled back gives the lock back with it.
     */
    Outcome tryAcquire(String lockName, String lockKey, String processId);

    /**
     * Release {@code (lockName, lockKey)} if {@code processId} holds it. If a waiter was queued it
     * becomes the new holder and is returned so the caller can wake its process; otherwise the lock
     * is freed and the result is empty. A release by a process that does not hold the lock is a
     * no-op returning empty.
     */
    Optional<Grant> release(String lockName, String lockKey, String processId);

    /**
     * Release every lock {@code processId} holds and drop it from every queue it waits in — the
     * guaranteed cleanup when a process reaches a terminal state. Returns one {@link Grant} per lock
     * that had a waiter admitted, so the caller can wake each of them.
     */
    List<Grant> releaseAll(String processId);

    /** A lock, by its name and key. */
    record Held(String lockName, String lockKey) {}

    /** The locks {@code processId} holds now; not the ones it is queued for. */
    List<Held> heldBy(String processId);

    /** Drops {@code processId} from every queue it waits in; the locks it holds stay. Idempotent. */
    void leaveQueues(String processId);

    /**
     * The locks {@code processId} holds stop having a lease: no reaper takes them away, only the process lets
     * them go. For a process that failed and keeps its locks until an operator settles it
     * ({@code processLock.holdOnError}). Idempotent.
     */
    void pin(String processId);

    /** The pinned locks of {@code processId} get a fresh lease again: the process runs again. Idempotent. */
    void unpin(String processId);

    /**
     * {@link #expireLeases(java.time.LocalDateTime, java.util.function.Predicate, java.util.function.Consumer)}
     * for holders none of which needs its lock any more, returning the grants to wake.
     */
    default List<Grant> expireLeases(java.time.LocalDateTime now) {
        var grants = new java.util.ArrayList<Grant>();
        expireLeases(now, processId -> false, grant -> {
            grants.add(grant);
            woken(grant);
        });
        return grants;
    }

    /**
     * Looks at every held lock whose lease has expired. A holder that still needs it gets another lease,
     * however long it has been: two processes in one critical section is what the lock is there to prevent.
     * Otherwise the lock goes to its next waiter, or is freed. A lock is normally released by its UNLOCK step or
     * when its process ends; this is the backstop for one whose process ended, or was removed, without that.
     *
     * <p>Each new holder is woken as its lock is handed over. A store with transactions does both in one: a waiter whose hand-over is stored but that was never woken
     * is out of the queue, so nothing would admit it again. A lock whose waiter could not be woken because of
     * the environment (the database going away) stays expired, for the next pass; the others go on.
     *
     * @param stillNeedsIt whether the process with this id still needs the locks it holds
     * @param wake         wakes the new holder and says so with {@link #woken}; when it returns without that, the
     *                     holder cannot be woken for now and a store that remembers it offers it again
     */
    void expireLeases(java.time.LocalDateTime now, java.util.function.Predicate<String> stillNeedsIt,
                      java.util.function.Consumer<Grant> wake);

    /**
     * The new holder of {@code grant} has been woken. For a store with no transaction around the hand-over and
     * the wake: it remembers a grant as unwoken until told, and {@link #expireLeases} wakes the ones a fault
     * left so. Waking is idempotent, so one woken and not told of is only woken again.
     */
    default void woken(Grant grant) {
    }
}
