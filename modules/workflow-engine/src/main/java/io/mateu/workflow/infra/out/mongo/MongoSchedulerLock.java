package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.infra.in.scheduler.SchedulerLock;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * {@link SchedulerLock} on MongoDB: a lease document per job in {@code ec_scheduler_lock}, so that of the nodes
 * sharing the database one runs each pass. The lease is renewed while the pass works — a page of a batch
 * operation may take longer than any lease worth waiting for — and runs out by itself when the node dies.
 */
@Component
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
@Slf4j
public class MongoSchedulerLock implements SchedulerLock {

    static final long LEASE_MS = 60_000;

    private final MongoMutex mutex;
    private final long leaseMs;
    private final ScheduledExecutorService renewer = Executors.newSingleThreadScheduledExecutor(runnable -> {
        var thread = new Thread(runnable, "workflow-scheduler-lock-renewal");
        thread.setDaemon(true);
        return thread;
    });

    @Autowired
    public MongoSchedulerLock(MongoTemplate mongo) {
        this(mongo, LEASE_MS);
    }

    MongoSchedulerLock(MongoTemplate mongo, long leaseMs) {
        this.mutex = new MongoMutex(mongo, "ec_scheduler_lock", leaseMs);
        this.leaseMs = leaseMs;
    }

    @PreDestroy
    void stop() {
        renewer.shutdownNow();
    }

    @Override
    public boolean runExclusively(long lockId, Runnable work) {
        var name = "job-" + lockId;
        return mutex.tryWith(name, 0, TimeUnit.MILLISECONDS, () -> {
            var renewal = renewer.scheduleWithFixedDelay(() -> renew(name), leaseMs / 3, leaseMs / 3, TimeUnit.MILLISECONDS);
            try {
                work.run();
            } finally {
                renewal.cancel(false);
            }
            return Boolean.TRUE;
        }) != null;
    }

    private void renew(String name) {
        try {
            mutex.renew(name);
        } catch (RuntimeException e) {
            log.warn("Could not renew the lease of {}; will try again: {}", name, e.toString());
        }
    }
}
