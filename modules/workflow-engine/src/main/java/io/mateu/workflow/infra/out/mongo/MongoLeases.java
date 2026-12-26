package io.mateu.workflow.infra.out.mongo;

import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Keeps the leases of this node while what they cover goes on. A lease is how long a node that died is waited for, not
 * how long the work may take: without this, work longer than its lease was taken for abandoned and done twice at once.
 */
@Slf4j
final class MongoLeases {

    private static final ScheduledThreadPoolExecutor UPKEEP = new ScheduledThreadPoolExecutor(1, runnable -> {
        var thread = new Thread(runnable, "workflow-mongo-leases");
        thread.setDaemon(true);
        return thread;
    });

    static {
        UPKEEP.setRemoveOnCancelPolicy(true); // nearly all the work ends long before its first renewal
    }

    private MongoLeases() {
    }

    /** Runs {@code renew} every third of the lease until the result is cancelled. A renewal that fails is tried again. */
    static ScheduledFuture<?> renewing(long leaseMillis, String what, Runnable renew) {
        long every = Math.max(10, leaseMillis / 3);
        return UPKEEP.scheduleWithFixedDelay(() -> {
            try {
                renew.run();
            } catch (RuntimeException e) {
                log.warn("Could not renew the lease on {}; will try again: {}", what, e.toString());
            }
        }, every, every, TimeUnit.MILLISECONDS);
    }

    /** Runs {@code release} every second until it does not fail, or the lease has run out anyway. */
    static void releaseLater(long leaseMillis, String what, Runnable release) {
        releaseLater(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(leaseMillis), what, release, 1_000);
    }

    private static void releaseLater(long until, String what, Runnable release, long delay) {
        UPKEEP.schedule(() -> {
            try {
                release.run();
            } catch (RuntimeException e) {
                if (System.nanoTime() - until < 0) {
                    releaseLater(until, what, release, delay);
                } else {
                    log.warn("The lease on {} could not be given back and has run out: {}", what, e.toString());
                }
            }
        }, delay, TimeUnit.MILLISECONDS);
    }
}
