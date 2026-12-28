package io.mateu.workflow.infra.out.async;

import io.mateu.workflow.application.services.EventFailures;
import io.mateu.workflow.crypto.UnknownEncryptionKeyException;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.infra.in.async.OrchestratorKafkaConsumerConfig;
import io.mateu.workflow.infra.in.scheduler.SchedulerLock;
import io.mateu.workflow.infra.in.scheduler.SchedulerPass;
import io.mateu.workflow.infra.out.persistence.OutboxMessageEntity;
import io.mateu.workflow.infra.out.persistence.OutboxMessageStatus;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Tries again the {@link EventsWaitingForTheirKey}, oldest first and in the order of each process, through the
 * consumer that set them aside. One node at a time, and each remembers by itself what it cannot open
 * ({@link OutboxHolds}): the first one that has the key goes on with everything.
 */
@Component
@ConditionalOnProperty(name = "workflow.mode", havingValue = "kafka")
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "jpa")
@RequiredArgsConstructor
@Slf4j
public class WaitingEventsPass implements SchedulerPass {

    // Advisory lock ids in use: see LockLeaseReaper. Keep them distinct.
    static final long LOCK_ID = 999111222L;

    static final long INTERVAL_MS = OutboxHolds.FIRST_MS;
    static final int BATCH = 100;
    /** Enough to try everything a node can hold once; then other nodes get their turn. */
    static final int MAX_BATCHES = OutboxHolds.MAX_HELD / BATCH;

    static final int RACES = 5;

    final EventsWaitingForTheirKey events;
    final OrchestratorKafkaConsumerConfig consumers;
    final SchedulerLock lock;

    @Value("${" + BACKGROUND_PROPERTY + ":true}")
    boolean background = true;

    private final Map<String, OutboxHolds> holds = Map.of(
            "outbox", new OutboxHolds(), "upstream", new OutboxHolds(), "messages", new OutboxHolds());

    private volatile boolean running = true;
    private Thread thread;
    private final CountDownLatch stopping = new CountDownLatch(1);

    private ShutdownGrace shutdownGrace = new ShutdownGrace(10_000);

    @Autowired(required = false)
    void shutdownGrace(ShutdownGrace shutdownGrace) {
        this.shutdownGrace = shutdownGrace;
    }

    @PostConstruct
    public void start() {
        if (!background || !events.active()) {
            return;
        }
        thread = new Thread(() -> {
            try {
                while (running) {
                    try {
                        runOnce();
                    } catch (Throwable e) {
                        if (running) {
                            log.error("Error trying again the events that wait for an encryption key", e);
                        }
                    }
                    stopping.await(INTERVAL_MS, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "workflow-waiting-events");
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public int runOnce() {
        var settled = new int[1];
        lock.runExclusively(LOCK_ID, () -> holds.forEach((source, held) -> settled[0] += pass(source, held)));
        return settled[0];
    }

    /** The event in hand is finished first; the rest is for whichever node runs next. */
    @PreDestroy
    public void stop() {
        running = false;
        stopping.countDown();
        if (thread != null) {
            shutdownGrace.await(log, thread);
        }
    }

    private int pass(String source, OutboxHolds held) {
        int settled = 0;
        for (int batch = 0; batch < MAX_BATCHES && running; batch++) {
            var rows = events.oldest(source, held, BATCH);
            for (var row : rows) {
                if (!running) {
                    return settled;
                }
                if (held.holds(row)) {
                    continue; // behind one of its process that could not be opened just now
                }
                try {
                    if (again(source, held, row)) {
                        settled++;
                    }
                } catch (RuntimeException e) {
                    if (!EventFailures.isRetryable(e)) {
                        throw e;
                    }
                    log.warn("Event {} waited for its encryption key and could not be handled now; it is tried again: {}",
                            row.getId(), e.toString());
                    return settled;
                }
            }
            if (rows.size() < BATCH) {
                break;
            }
        }
        return settled;
    }

    /** Whether the row is done with. */
    private boolean again(String source, OutboxHolds held, OutboxMessageEntity row) {
        DomainEvent event;
        try {
            event = EventsWaitingForTheirKey.eventOf(row);
        } catch (Exception e) {
            log.error("Event {} that waited for its encryption key cannot be read, marking as Error", row.getId(), e);
            events.settle(row, OutboxMessageStatus.Error);
            return true;
        }
        try {
            handle(event, source);
        } catch (RuntimeException e) {
            var missing = UnknownEncryptionKeyException.behind(e);
            if (missing == null) {
                throw e;
            }
            held.holdIfKeyMissing(log, row, missing);
            return false;
        }
        events.settle(row, OutboxMessageStatus.Sent);
        held.delivered(row);
        return true;
    }

    /** The worker's answers for these processes come in at the same time: losing a race is no reason to stop the pass. */
    private void handle(DomainEvent event, String source) {
        for (int attempt = 1; ; attempt++) {
            try {
                consumers.handleAgain(event, source);
                return;
            } catch (RuntimeException e) {
                if (attempt == RACES || !EventFailures.lostARace(e)) {
                    throw e;
                }
            }
        }
    }
}
