package io.mateu.workflow.infra.out.async;

import io.mateu.workflow.application.services.EventFailures;
import io.mateu.workflow.application.services.UnreadableProcesses;
import io.mateu.workflow.application.services.VariableProtection;
import io.mateu.workflow.crypto.UnknownEncryptionKeyException;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.infra.out.persistence.OutboxMessageEntity;
import io.mateu.workflow.infra.out.persistence.OutboxMessageEntityRepository;
import io.mateu.workflow.infra.out.persistence.OutboxMessageStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import static io.mateu.core.infra.JsonSerializer.pojoFromJson;

/**
 * The events a Kafka consumer could not handle because their process does not open without a missing key, kept in the outbox table as
 * {@link OutboxMessageStatus#WaitingForKey} until it is back. Their record is committed, so nothing else of the
 * partition waits; the later events of the same process on the same topic are kept behind them, in their order.
 *
 * <p>In the table and not in memory: whichever node gets the key first goes on with them, and it does not matter how
 * many there are. Not as {@code Pending}: the relay can often open such a row (it is the process that does not open),
 * so it would publish it again at once, and again. The topic an event came from is in {@code claimed_by}.
 *
 * <p>In Kafka mode nothing locks a process: that one consumer has its partition is what keeps two writers off it
 * ({@code PartitionOwnedProcessLockService}). This keeps it so: while a process has a row here the consumer of that topic
 * only adds to them, and a row leaves once it has been handled, so {@link WaitingEventsPass} does not work on a process
 * at the same time as that consumer.
 */
@Component
@ConditionalOnProperty(name = "workflow.mode", havingValue = "kafka")
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "jpa")
@RequiredArgsConstructor
@Slf4j
public class EventsWaitingForTheirKey {

    private static final String WAITING = "WHERE status = '" + OutboxMessageStatus.WaitingForKey + "'";

    /** The width of its column. */
    private static final int MAX_KEY_LENGTH = 255;

    final OutboxMessageEntityRepository repository;
    final JdbcTemplate jdbcTemplate;
    final TransactionTemplate transactionTemplate;
    final VariableProtection protection;
    final UnreadableProcesses unreadable;

    /** @param place its record, the same whoever is handed it again; null when it is not known */
    public record Arrived(DomainEvent event, String place) {
    }

    /** Without keys there is nothing to wait for: such an engine does not start over stored sensitive variables. */
    public boolean active() {
        return protection.policies().encryption().enabled();
    }

    /**
     * Whether the outbox table can hold {@code key} as it is. What arrives has not been checked yet when it is looked
     * for here, and a database refuses such a key, or keeps another in its place.
     */
    public static boolean storable(String key) {
        return key != null && !key.isEmpty() && key.length() <= MAX_KEY_LENGTH && key.indexOf('\0') < 0
                && StandardCharsets.UTF_8.newEncoder().canEncode(key);
    }

    /**
     * Which of these partition keys have events of {@code source} waiting. A key the database refuses has none: its
     * event is handled, and refused, like any other that is defective.
     */
    public Set<String> waiting(String source, Collection<String> partitionKeys) {
        var keys = partitionKeys.stream().filter(EventsWaitingForTheirKey::storable).toList();
        try {
            return found(source, keys);
        } catch (RuntimeException e) {
            if (EventFailures.isRetryable(e)) {
                throw e;
            }
            if (keys.size() > 1) {
                var each = new HashSet<String>();
                keys.forEach(key -> each.addAll(waiting(source, List.of(key))));
                return each;
            }
            log.warn("Whether an event from {} has others of its process waiting could not be asked; it goes on: {}", source,
                    e.toString());
            return Set.of();
        }
    }

    private Set<String> found(String source, List<String> keys) {
        var found = new HashSet<String>();
        for (int from = 0; from < keys.size(); from += OutboxKeyOrder.MAX_KEYS_PER_STATEMENT) {
            var some = keys.subList(from, Math.min(keys.size(), from + OutboxKeyOrder.MAX_KEYS_PER_STATEMENT));
            var parameters = new ArrayList<Object>(some);
            parameters.add(source);
            found.addAll(jdbcTemplate.queryForList("SELECT DISTINCT partition_key FROM outbox_message_entity " + WAITING
                    + " AND partition_key IN (" + String.join(", ", Collections.nCopies(some.size(), "?"))
                    + ") AND claimed_by = ?", String.class, parameters.toArray()));
        }
        // A collation can take two keys for the same (MariaDB: with and without spaces at the end) and answer with either.
        var exactly = new HashSet<>(keys);
        if (exactly.containsAll(found)) {
            return found;
        }
        exactly.removeIf(key -> !found.contains(key) && !jdbcTemplate.queryForList("SELECT partition_key FROM outbox_message_entity "
                + WAITING + " AND partition_key = ? AND claimed_by = ?", String.class, key, source).contains(key));
        return exactly;
    }

    /**
     * Whether the process {@code event} is for does not open here now. Asked of an event that does not open by itself:
     * when its process does, nothing waits for it, and it is defective like any other.
     */
    public boolean itsProcessIsClosed(DomainEvent event) {
        if (!storable(event.partitionKey())) {
            return false;
        }
        try {
            unreadable.require(event.partitionKey());
            return false;
        } catch (RuntimeException e) {
            if (UnknownEncryptionKeyException.behind(e) != null) {
                return true;
            }
            if (EventFailures.isRetryable(e)) {
                throw e;
            }
            return false;
        }
    }

    /** Keeps these events of one process, in this order and behind those of it that wait already. */
    public void add(String source, List<Arrived> events) {
        transactionTemplate.executeWithoutResult(status -> {
            var at = LocalDateTime.now().truncatedTo(ChronoUnit.MICROS);
            var last = lastOf(source, events.getFirst().event().partitionKey());
            if (last != null && !at.isAfter(last)) {
                at = last.plus(1, ChronoUnit.MICROS); // another node's clock is ahead
            }
            for (var arrived : events) {
                var id = arrived.place() == null ? UUID.randomUUID()
                        : UUID.nameUUIDFromBytes((source + " " + arrived.place()).getBytes(StandardCharsets.UTF_8));
                if (repository.existsById(id.toString())) {
                    continue; // delivered twice
                }
                var row = new OutboxMessageEntity(protection.sealEventAsReceived(arrived.event()));
                row.setId(id.toString());
                row.setTimestamp(at);
                row.setStatus(OutboxMessageStatus.WaitingForKey.name());
                row.setClaimedBy(source);
                repository.save(row);
                at = at.plus(1, ChronoUnit.MICROS);
            }
        });
    }

    private LocalDateTime lastOf(String source, String partitionKey) {
        if (partitionKey == null) {
            return null;
        }
        var last = jdbcTemplate.queryForObject("SELECT MAX(timestamp) FROM outbox_message_entity " + WAITING
                + " AND partition_key = ? AND claimed_by = ?", Timestamp.class, partitionKey, source);
        return last == null ? null : last.toLocalDateTime();
    }

    /** The oldest of {@code source}, without what {@code holds} leaves alone for now. */
    List<OutboxMessageEntity> oldest(String source, OutboxHolds holds, int count) {
        var excluded = holds.excluded();
        var ids = jdbcTemplate.query(connection -> {
            var statement = connection.prepareStatement(excluded.leftOutOf("SELECT id FROM outbox_message_entity "
                    + WAITING + " AND claimed_by = ? ORDER BY timestamp, id", WAITING));
            statement.setMaxRows(count);
            statement.setString(excluded.bind(statement), source);
            return statement;
        }, (rs, row) -> rs.getString(1));
        if (ids.isEmpty()) {
            return List.of();
        }
        var byId = new HashMap<String, OutboxMessageEntity>();
        repository.findAllById(ids).forEach(row -> byId.put(row.getId(), row));
        return ids.stream().map((Function<String, OutboxMessageEntity>) byId::get).filter(Objects::nonNull).toList();
    }

    /** The event as it arrived: what came sealed is still sealed. */
    static DomainEvent eventOf(OutboxMessageEntity row) throws ClassNotFoundException {
        return (DomainEvent) pojoFromJson(row.getPayload(), OutboxMessages.messageClass(row.getMessageType()));
    }

    void settle(OutboxMessageEntity row, OutboxMessageStatus status) {
        row.setStatus(status.name());
        row.setClaimedBy(null);
        repository.save(row);
    }
}
