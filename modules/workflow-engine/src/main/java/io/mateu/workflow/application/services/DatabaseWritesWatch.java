package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.WorkflowMetrics;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Tells the operator that the database takes no writes. Work that meets it is tried again until it does, so nothing is
 * lost and nothing else says so: the processes just stop, and only somebody at the database can end it.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DatabaseWritesWatch {

    private static final long LOG_EVERY_NANOS = java.time.Duration.ofMinutes(1).toNanos();

    final WorkflowMetrics workflowMetrics;

    private final AtomicLong lastLogged = new AtomicLong(System.nanoTime() - LOG_EVERY_NANOS);

    /** Counts {@code failure}, and logs it once a minute, when it is the database refusing writes; ignores any other. */
    public void observe(Throwable failure) {
        var reason = DatabaseRefusals.writesRefused(failure);
        if (reason == null) {
            return;
        }
        workflowMetrics.databaseWritesRefused(reason.tag());
        var now = System.nanoTime();
        var last = lastLogged.get();
        if (now - last >= LOG_EVERY_NANOS && lastLogged.compareAndSet(last, now)) {
            log.error("The database takes no writes ({}): processes do not advance until it does. Nothing is lost, the"
                    + " work is tried again; {}", reason.tag(), reason == DatabaseRefusals.Reason.NO_SPACE
                    ? "give the engine's database room (disk, tablespace or quota)"
                    : "make the engine's database writable, or point the engine at the one that is");
        }
    }
}
