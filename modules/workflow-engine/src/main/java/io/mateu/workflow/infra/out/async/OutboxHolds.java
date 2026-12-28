package io.mateu.workflow.infra.out.async;

import io.mateu.workflow.crypto.UnknownEncryptionKeyException;
import io.mateu.workflow.infra.out.persistence.OutboxMessageEntity;
import org.slf4j.Logger;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * The pending outbox rows this node leaves alone for a while because the key that sealed them (or their process)
 * is not configured here. Such a row is not defective: it stays Pending and is tried again, at first after a few
 * seconds and then every half minute, until the key is back. Meanwhile it is kept out of what a relay reads, so
 * that however many there are they do not fill its batches; and so are the later events of the same process, which
 * would otherwise overtake it.
 *
 * <p>In this node's memory on purpose: during a rolling restart the node that already has the key delivers the row
 * at once, whatever the others think of it.
 */
final class OutboxHolds {

    static final long FIRST_MS = 2_000;
    static final long MAX_MS = 30_000;

    /** What one statement may leave out: beyond it the rows held longest are simply looked at more often. */
    static final int MAX_HELD = 10_000;

    private static final class Hold {
        long waitMs;
        long until;
    }

    private final LongSupplier millis;
    private final Map<String, Hold> keys = bounded();
    private final Map<String, Hold> rows = bounded();

    OutboxHolds() {
        this(() -> System.nanoTime() / 1_000_000);
    }

    OutboxHolds(LongSupplier millis) {
        this.millis = millis;
    }

    private static Map<String, Hold> bounded() {
        return new LinkedHashMap<>() {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Hold> eldest) {
                return size() > MAX_HELD;
            }
        };
    }

    /**
     * Holds {@code message}, and what follows it for its process, when {@code failure} comes from a key this node
     * does not have; false for any other failure, which is not this class's business.
     */
    synchronized boolean holdIfKeyMissing(Logger log, OutboxMessageEntity message, Throwable failure) {
        var missing = UnknownEncryptionKeyException.behind(failure);
        if (missing == null) {
            return false;
        }
        var hold = of(message).computeIfAbsent(name(message), k -> new Hold());
        hold.waitMs = hold.waitMs == 0 ? FIRST_MS : Math.min(MAX_MS, hold.waitMs * 2);
        hold.until = millis.getAsLong() + hold.waitMs;
        io.mateu.workflow.application.services.MissingKeyWarnings.warn(log, message.getPartitionKey() == null
                ? "Outbox message " + message.getId()
                : "Outbox message " + message.getId() + " of process " + message.getPartitionKey(), missing);
        return true;
    }

    synchronized boolean holds(OutboxMessageEntity message) {
        var hold = of(message).get(name(message));
        return hold != null && hold.until > millis.getAsLong();
    }

    synchronized void delivered(OutboxMessageEntity message) {
        if (!keys.isEmpty() || !rows.isEmpty()) {
            of(message).remove(name(message));
        }
    }

    private Map<String, Hold> of(OutboxMessageEntity message) {
        return message.getPartitionKey() == null ? rows : keys;
    }

    private static String name(OutboxMessageEntity message) {
        return message.getPartitionKey() == null ? message.getId() : message.getPartitionKey();
    }

    /** What is held now, to be left out of one read. */
    synchronized Excluded excluded() {
        return new Excluded(heldNow(keys), heldNow(rows));
    }

    private List<String> heldNow(Map<String, Hold> holds) {
        if (holds.isEmpty()) {
            return List.of();
        }
        var now = millis.getAsLong();
        return holds.entrySet().stream().filter(e -> e.getValue().until > now).map(Map.Entry::getKey).toList();
    }

    record Excluded(List<String> keys, List<String> rows) {

        private static final String PENDING = "WHERE status = 'Pending'";

        boolean isEmpty() {
            return keys.isEmpty() && rows.isEmpty();
        }

        /** {@code sql}, a read of the pending rows, without the held ones; its first parameters are {@link #bind}'s. */
        String leftOutOf(String sql) {
            return leftOutOf(sql, PENDING);
        }

        /** The same for a read of the rows that {@code where} selects. */
        String leftOutOf(String sql, String where) {
            if (isEmpty()) {
                return sql;
            }
            if (!sql.contains(where)) {
                throw new IllegalStateException("Not a read of the outbox rows " + where + ": " + sql);
            }
            var condition = new StringBuilder(where);
            if (!keys.isEmpty()) {
                condition.append(" AND (partition_key IS NULL OR (").append(notIn("partition_key", keys.size())).append("))");
            }
            if (!rows.isEmpty()) {
                condition.append(" AND ").append(notIn("id", rows.size()));
            }
            return sql.replace(where, condition);
        }

        private static String notIn(String column, int count) {
            var lists = new ArrayList<String>();
            for (int from = 0; from < count; from += OutboxKeyOrder.MAX_KEYS_PER_STATEMENT) {
                lists.add(column + " NOT IN (" + String.join(", ", Collections.nCopies(
                        Math.min(count - from, OutboxKeyOrder.MAX_KEYS_PER_STATEMENT), "?")) + ")");
            }
            return String.join(" AND ", lists);
        }

        /** Sets the held ones; returns the index of the next parameter. */
        int bind(PreparedStatement statement) throws SQLException {
            int index = 1;
            for (var key : keys) {
                statement.setString(index++, key);
            }
            for (var row : rows) {
                statement.setString(index++, row);
            }
            return index;
        }
    }
}
