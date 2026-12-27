package io.mateu.workflow.infra.out.async;

import org.slf4j.Logger;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * How long a stopping engine waits for what its background threads have in hand
 * ({@code workflow.embedded.worker-shutdown-grace-ms}): with no worker pool, an embedded task runs on them, and one
 * abandoned half way is run again by the next node. The time is for all of them together, counted from the first
 * that stops, so that their number does not lengthen the shutdown. A thread with nothing in hand is not waited for.
 */
@Component
public class ShutdownGrace {

    private final long graceMs;
    private long deadline;

    public ShutdownGrace(@Value("${workflow.embedded.worker-shutdown-grace-ms:10000}") long graceMs) {
        this.graceMs = Math.max(0, graceMs);
    }

    private synchronized long remainingMs() {
        var now = System.nanoTime() / 1_000_000;
        if (deadline == 0) {
            deadline = now + graceMs;
        }
        return Math.max(0, deadline - now);
    }

    /** Waits for a thread already told to end; interrupts it when its time is over. */
    public void await(Logger log, Thread thread) {
        try {
            var remaining = remainingMs();
            if (remaining > 0) {
                thread.join(remaining);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (thread.isAlive()) {
            log.warn("What {} was doing did not end within {} ms and is abandoned", thread.getName(), graceMs);
            thread.interrupt();
        }
    }

    /** Lets an executor end what it is doing, starting nothing else; interrupts it when its time is over. */
    public void shutdown(Logger log, ExecutorService executor, String name) {
        executor.shutdown();
        try {
            if (executor.awaitTermination(remainingMs(), TimeUnit.MILLISECONDS)) {
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        log.warn("What {} was doing did not end within {} ms and is abandoned", name, graceMs);
        executor.shutdownNow();
    }
}
