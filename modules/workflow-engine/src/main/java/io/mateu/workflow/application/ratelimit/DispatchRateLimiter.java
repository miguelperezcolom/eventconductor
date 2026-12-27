package io.mateu.workflow.application.ratelimit;

import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.infra.config.WorkerRateLimitProperties;
import io.mateu.workflow.time.EngineClock;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Worker rate limits per topic ({@code workflow.workers.rate-limits.<topic>}, FLOW-CONTROL-PLAN.md §3): asked by
 * the dispatch before a task leaves for its worker, it either takes a permit or defers the task; the
 * {@code RateLimitedDispatchPass} then dispatches deferred tasks as permits free up — higher priority first,
 * and within a priority one task per process in turn, so a process with a thousand items cannot starve the rest.
 */
@Service
@Slf4j
public class DispatchRateLimiter {

    private final WorkerRateLimitProperties properties;
    private final RateLimitStore store;
    private final WorkflowMetrics metrics;

    public DispatchRateLimiter(WorkerRateLimitProperties properties, RateLimitStore store, WorkflowMetrics metrics) {
        this.properties = properties;
        this.store = store;
        this.metrics = metrics;
    }

    /** Whether {@code topic} has a rate limit at all. */
    public boolean limits(String topic) {
        return properties.limitOf(topic).isPresent();
    }

    /**
     * Takes a permit for a task about to be dispatched on {@code topic}, or defers it. A task never jumps the
     * topic's waiting tasks: while any wait, a new one waits behind them.
     *
     * @return true when it may be dispatched now
     */
    public boolean admitOrDefer(String stepExecutionId, String processId, String topic, int priority) {
        var limit = properties.limitOf(topic).orElse(null);
        if (limit == null) {
            return true;
        }
        var now = EngineClock.now();
        if (!store.hasDeferred(topic) && store.tryAcquire(topic, limit.getPermits(), limit.getPeriod(), now)) {
            return true;
        }
        store.defer(new RateLimitStore.Deferred(stepExecutionId, processId, topic, priority, now));
        metrics.rateLimited(topic, "deferred");
        log.debug("Task {} of process {} waits for a permit of topic '{}' ({} per {})", stepExecutionId, processId,
                topic, limit.getPermits(), limit.getPeriod());
        return false;
    }

    /** How a waiting task leaves: claimed and dispatched as one unit of work. */
    @FunctionalInterface
    public interface HeldBackDispatch {

        /**
         * Claims the task with {@code claim} and, if the claim is this caller's, dispatches it — both in one
         * transaction where there is one, so a dispatch that does not commit leaves the task waiting.
         *
         * @return whether the task was dispatched; false when another pod had claimed it
         */
        boolean dispatch(String stepExecutionId, java.util.function.BooleanSupplier claim);
    }

    /** {@link #dispatchDue} claiming each task right before {@code dispatch}, with no transaction around the two. */
    public int releaseDue(Consumer<String> dispatch) {
        return dispatchDue((stepExecutionId, claim) -> {
            if (!claim.getAsBoolean()) {
                return false;
            }
            dispatch.accept(stepExecutionId);
            return true;
        });
    }

    /**
     * Dispatches deferred tasks while permits last, through {@code dispatch}, in the store's fair order.
     *
     * <p>The claim is the dispatch's to make ({@link HeldBackDispatch}): made here, before the dispatch and
     * outside its transaction, a pod that died between the two left a task that was neither waiting nor
     * dispatched — its step PENDING for ever, with no deadline to rescue it. A permit is taken before the waiting
     * tasks are even read, so a topic whose window is full costs one statement per pass, not a read of its queue.
     *
     * @return how many were dispatched
     */
    public int dispatchDue(HeldBackDispatch dispatch) {
        int released = 0;
        for (var topic : store.deferredTopics()) {
            var limit = properties.limitOf(topic).orElse(null);
            // A topic that lost its limit needs no permit: its waiting tasks simply leave.
            var permit = limit == null || store.tryAcquire(topic, limit.getPermits(), limit.getPeriod(), EngineClock.now());
            if (!permit) {
                continue;
            }
            for (var task : store.deferred(topic, Math.max(50, limit == null ? 500 : limit.getPermits() * 4))) {
                if (!permit && !store.tryAcquire(topic, limit.getPermits(), limit.getPeriod(), EngineClock.now())) {
                    break;
                }
                permit = true;
                boolean dispatched;
                try {
                    dispatched = dispatch.dispatch(task.stepExecutionId(), () -> store.claim(task.stepExecutionId()));
                } catch (Throwable e) {
                    // Not dispatched — an Error included: back in line (its place by deferredAt) for the next
                    // pass. With a transaction the claim was rolled back and this finds the task still there.
                    store.defer(task);
                    var missing = io.mateu.workflow.crypto.UnknownEncryptionKeyException.behind(e);
                    if (missing != null) {
                        io.mateu.workflow.application.services.MissingKeyWarnings.warn(log, "Process " + task.processId(), missing);
                        continue;   // it waits for its key; the permit goes to the next task
                    }
                    throw e;
                }
                if (!dispatched) {
                    continue;   // another pod dispatched it; the permit goes to the next task
                }
                store.dispatched(task.stepExecutionId());
                permit = limit == null;
                metrics.rateLimited(topic, "released");
                released++;
            }
        }
        return released;
    }

    /** When the next window of a topic with waiting tasks opens. */
    public Optional<LocalDateTime> nextDueAt() {
        LocalDateTime next = null;
        for (var topic : store.deferredTopics()) {
            var limit = properties.limitOf(topic).orElse(null);
            var end = limit == null ? Optional.of(EngineClock.now()) : store.windowEnd(topic, limit.getPeriod());
            if (end.isPresent() && (next == null || end.get().isBefore(next))) {
                next = end.get();
            }
        }
        return Optional.ofNullable(next);
    }

    /** {@link RateLimitStore#fairOrder}: the order waiting tasks are dispatched in. */
    static List<RateLimitStore.Deferred> fairOrder(List<RateLimitStore.Deferred> tasks) {
        return RateLimitStore.fairOrder(tasks);
    }
}
