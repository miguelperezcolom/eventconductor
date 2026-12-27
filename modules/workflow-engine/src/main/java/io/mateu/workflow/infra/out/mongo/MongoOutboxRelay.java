package io.mateu.workflow.infra.out.mongo;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Redelivers what {@link MongoOutbox} recorded and nobody delivered: rows whose inline delivery died with
 * its JVM, or failed retryably, and events a save staged on its document but could not move to the outbox. Every node runs one; a row is claimed atomically (findAndModify) for a lease,
 * so two nodes never deliver it at once, and a node that dies mid-delivery leaves it to the next lease.
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
@ConditionalOnProperty(name = "workflow.outbox.relay-enabled", havingValue = "true", matchIfMissing = true)
@Slf4j
public class MongoOutboxRelay {

    final MongoOutbox outbox;

    @Value("${workflow.outbox-poll-interval-ms:500}")
    long pollIntervalMs = 500;

    @Value("${workflow.outbox.batch-size:100}")
    int batchSize = 100;

    @Value("${workflow.mongo.outbox.claim-lease-ms:60000}")
    long claimLeaseMs = 60_000;

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        var thread = new Thread(r, "workflow-mongo-outbox-relay");
        thread.setDaemon(true);
        return thread;
    });

    public MongoOutboxRelay(MongoOutbox outbox) {
        this.outbox = outbox;
    }

    @PostConstruct
    void start() {
        executor.scheduleWithFixedDelay(this::pass, pollIntervalMs, pollIntervalMs, TimeUnit.MILLISECONDS);
    }

    io.mateu.workflow.infra.out.async.ShutdownGrace shutdownGrace = new io.mateu.workflow.infra.out.async.ShutdownGrace(10_000);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void shutdownGrace(io.mateu.workflow.infra.out.async.ShutdownGrace shutdownGrace) {
        this.shutdownGrace = shutdownGrace;
    }

    /** Ends the row in hand, which may be a worker half way through a task, and starts no other. */
    @PreDestroy
    void stop() {
        shutdownGrace.shutdown(log, executor, "the outbox relay");
    }

    /**
     * One pass: moves the events documents still stage (see {@link MongoOutbox#STAGED}) to the outbox, then delivers
     * up to a batch of abandoned rows; how many were delivered.
     */
    public int runOnce() {
        outbox.rescueStaged(batchSize);
        int delivered = 0;
        for (int i = 0; i < batchSize && !executor.isShutdown(); i++) {
            var row = outbox.claimNext(claimLeaseMs);
            if (row.isEmpty()) {
                break;
            }
            if (outbox.deliverClaimed(row.get(), claimLeaseMs)) {
                delivered++;
            }
        }
        return delivered;
    }

    private void pass() {
        try {
            runOnce();
        } catch (Throwable e) {
            log.error("Error relaying the Mongo outbox", e);
        }
    }
}
