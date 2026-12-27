package io.mateu.workflow.infra.out.async;

import io.mateu.workflow.infra.in.async.processdomainevent.ProcessDomainEventCommand;
import io.mateu.workflow.infra.in.async.processdomainevent.ProcessDomainEventUseCase;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.infra.out.persistence.DbLockDialect;
import io.mateu.workflow.infra.out.persistence.OutboxMessageEntity;
import io.mateu.workflow.infra.out.persistence.OutboxMessageEntityRepository;
import io.mateu.workflow.infra.out.persistence.OutboxMessageStatus;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Objects;

import static io.mateu.core.infra.JsonSerializer.pojoFromJson;

/**
 * Dispatches committed outbox messages back into the engine, in embedded mode.
 *
 * <p>Unlike the Kafka {@link OutboxRelay}, this one keeps its leader lock on purpose. "Delivery"
 * here is {@code processDomainEventUseCase.handle} — the engine running a step synchronously,
 * taking the process lock and its own connections. Claiming rows with {@code FOR UPDATE SKIP
 * LOCKED} would hold those row locks, and a database transaction, across all of that: long
 * transactions and a plausible deadlock against the work being dispatched. Making embedded
 * dispatch concurrent is a separate change with a different risk profile.
 *
 * <p>What it does take from that work is the bounded fetch: it used to load the entire pending
 * outbox on every cycle.
 */
@Service
@ConditionalOnProperty(name = "workflow.mode", havingValue = "embedded", matchIfMissing = true)
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "jpa")
@ConditionalOnProperty(name = "workflow.outbox.relay-enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
@Slf4j
public class EmbeddedOutboxRelay {

    // Advisory lock ids in use: 222333444 (CronStartScheduler), 444555666 (here),
    // 777888999 (TimeoutScheduler). Keep them distinct.
    private static final long LOCK_ID = 444555666L;

    final OutboxMessageEntityRepository outboxMessageEntityRepository;
    final ProcessDomainEventUseCase processDomainEventUseCase;
    final JdbcTemplate jdbcTemplate;
    final DbLockDialect dbLockDialect;
    final OutboxSignal outboxSignal;

    @org.springframework.beans.factory.annotation.Value("${workflow.outbox-poll-interval-ms:500}")
    long pollIntervalMs;

    /** Opens the sealed variables of a row before it is delivered. */
    io.mateu.workflow.application.services.VariableProtection protection =
            io.mateu.workflow.application.services.VariableProtection.none();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void protection(io.mateu.workflow.application.services.VariableProtection protection) {
        this.protection = protection;
    }

    @org.springframework.beans.factory.annotation.Value("${workflow.outbox.batch-size:100}")
    int batchSize;

    /** Tells the operator when the database takes no writes. Optional: an instance built by hand has none. */
    private io.mateu.workflow.application.services.DatabaseWritesWatch writesWatch;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void writesWatch(io.mateu.workflow.application.services.DatabaseWritesWatch writesWatch) {
        this.writesWatch = writesWatch;
    }

    private void observe(Throwable failure) {
        if (writesWatch != null) {
            writesWatch.observe(failure);
        }
    }

    private volatile boolean running = true;
    Thread thread; // package-private for EmbeddedOutboxRelayStopTest

    @PostConstruct
    public void iterate() {
        thread = new Thread(() -> {
            try {
                while (running) {
                    try {
                        jdbcTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) con -> {
                            if (!dbLockDialect.tryLock(con, LOCK_ID)) return null;
                            try {
                                for (var message : pending()) {
                                    if (!running) {
                                        break;
                                    }
                                    deliver(message);
                                }
                            } finally {
                                dbLockDialect.unlock(con, LOCK_ID);
                            }
                            return null;
                        });
                    } catch (Throwable e) {
                        if (running) {
                            observe(e);
                            log.error("Error processing embedded outbox messages", e);
                        }
                    }
                    // Same as the Kafka relay: woken by this pod's own writes, polling only as
                    // the fallback for rows another pod wrote.
                    outboxSignal.awaitWork(pollIntervalMs);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "embedded-outbox-relay");
        thread.setDaemon(true);
        thread.start();
    }

    /** The oldest pending rows, without those held back for a key that is missing (see {@link OutboxHolds}). */
    private List<OutboxMessageEntity> pending() {
        var excluded = holds.excluded();
        if (excluded.isEmpty()) {
            return outboxMessageEntityRepository.findByStatusOrderByTimestamp(OutboxMessageStatus.Pending.name(),
                    org.springframework.data.domain.PageRequest.of(0, batchSize));
        }
        var ids = jdbcTemplate.query(connection -> {
            var statement = connection.prepareStatement(excluded.leftOutOf(
                    "SELECT id FROM outbox_message_entity WHERE status = 'Pending' ORDER BY timestamp, id"));
            statement.setMaxRows(batchSize);
            excluded.bind(statement);
            return statement;
        }, (rs, row) -> rs.getString(1));
        if (ids.isEmpty()) {
            return List.of();
        }
        var byId = new HashMap<String, OutboxMessageEntity>();
        outboxMessageEntityRepository.findAllById(ids).forEach(message -> byId.put(message.getId(), message));
        return ids.stream().map(byId::get).filter(Objects::nonNull).toList();
    }

    private void deliver(OutboxMessageEntity m) {
        if (holds.holds(m)) {
            return; // behind one of its process that could not be opened just now
        }
        log.debug("Processing embedded outbox message {}", m.getId());
        DomainEvent event;
        try {
            event = (DomainEvent) pojoFromJson(protection.openPayload(m.getPayload()), OutboxMessages.messageClass(m.getMessageType()));
        } catch (Exception e) {
            if (holds.holdIfKeyMissing(log, m, e)) {
                return;
            }
            // Poison message: retrying can never succeed, park it as Error.
            log.error("Outbox message {} cannot be deserialized, marking as Error", m.getId(), e);
            m.setStatus(OutboxMessageStatus.Error.name());
            outboxMessageEntityRepository.save(m);
            return;
        }
        try {
            // Dispatch BEFORE marking as Sent: a crash in between redelivers the
            // message (at-least-once) and handlers deduplicate; marking first
            // would lose the message forever on a crash after the save.
            processDomainEventUseCase.handle(new ProcessDomainEventCommand(event));
            m.setStatus(OutboxMessageStatus.Sent.name());
            outboxMessageEntityRepository.save(m);
            holds.delivered(m);
        } catch (Exception e) {
            if (holds.holdIfKeyMissing(log, m, e)) {
                return;
            }
            if (io.mateu.workflow.application.services.EventFailures.isRetryable(e)) {
                observe(e);
                log.error("Failed to process embedded outbox message {}, will retry next cycle", m.getId(), e);
            } else {
                // Never going to succeed. Park it as Error — the same resting place an undeserializable
                // message gets, and the embedded equivalent of a dead-letter topic: visible in the table,
                // replayable by putting it back to Pending. Left Pending it would be retried every cycle,
                // for ever.
                log.error("Embedded outbox message {} cannot be processed, marking as Error", m.getId(), e);
                m.setStatus(OutboxMessageStatus.Error.name());
                outboxMessageEntityRepository.save(m);
            }
        }
    }

    /** The rows left alone for a while because their key is not configured here. */
    final OutboxHolds holds = new OutboxHolds();

    ShutdownGrace shutdownGrace = new ShutdownGrace(10_000);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void shutdownGrace(ShutdownGrace shutdownGrace) {
        this.shutdownGrace = shutdownGrace;
    }

    /**
     * Stops the loop when the context closes. It used to be {@code while (true)}: a closed context
     * left the thread polling a closed connection pool and logging an error every poll interval,
     * for as long as the JVM lived — every test or tool that closes one engine context and starts
     * another in the same JVM inherited the old relay. A pass in progress finishes its current
     * message, which may be a worker half way through a task, and starts no other; the shutdown waits for it
     * (see {@link ShutdownGrace}) while the database is still there to record how it ended.
     */
    @PreDestroy
    public void stop() {
        running = false;
        if (thread != null) {
            outboxSignal.wake();
            shutdownGrace.await(log, thread);
        }
    }
}
