package io.mateu.workflow.integration.polling;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Poll state in the engine's database ({@code poll_trigger_state}, {@code poll_trigger_seen}). Every node sees
 * the same rows: a run is claimed by a conditional {@code UPDATE} (due, nothing in flight), so one node runs a
 * given poll; its outcome is written only by the holder of the run.
 */
public final class JdbcPollStateRepository implements PollStateRepository {

    private static final String COLUMNS = "workflow_id, trigger_id, cursor_value, initialized, next_run_at, last_run_at,"
            + " last_outcome, last_error, last_found, last_started, consecutive_failures, run_id, lease_until, last_run_id,"
            + " refused_cursor, refused_at, refused_by";
    private static final int MAX_ERROR = 2000;
    private static final int MAX_CURSOR = 4000;

    private final JdbcTemplate jdbc;

    public JdbcPollStateRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    private final RowMapper<PollState> mapper = (rs, row) -> new PollState(rs.getString("workflow_id"),
            rs.getString("trigger_id"), rs.getString("cursor_value"), rs.getBoolean("initialized"),
            instant(rs.getTimestamp("next_run_at")), instant(rs.getTimestamp("last_run_at")),
            rs.getString("last_outcome") == null ? null : PollState.Outcome.valueOf(rs.getString("last_outcome")),
            rs.getString("last_error"), (Integer) rs.getObject("last_found", Integer.class),
            (Integer) rs.getObject("last_started", Integer.class), rs.getInt("consecutive_failures"),
            rs.getString("run_id"), instant(rs.getTimestamp("lease_until")), rs.getString("last_run_id"),
            rs.getTimestamp("refused_at") == null ? null : new PollState.Refused(rs.getString("refused_cursor"),
                    instant(rs.getTimestamp("refused_at")), rs.getString("refused_by")));

    @Override
    public Optional<PollState> find(String workflowId, String triggerId) {
        return jdbc.query("SELECT " + COLUMNS + " FROM poll_trigger_state WHERE workflow_id = ? AND trigger_id = ?",
                mapper, workflowId, triggerId).stream().findFirst();
    }

    @Override
    public Optional<PollState> findByRun(String runId) {
        var inFlight = jdbc.query("SELECT " + COLUMNS + " FROM poll_trigger_state WHERE run_id = ?", mapper, runId);
        if (!inFlight.isEmpty()) {
            return Optional.of(inFlight.getFirst());
        }
        return jdbc.query("SELECT " + COLUMNS + " FROM poll_trigger_state WHERE last_run_id = ?", mapper, runId)
                .stream().findFirst();
    }

    @Override
    public List<PollState> findAll() {
        return jdbc.query("SELECT " + COLUMNS + " FROM poll_trigger_state ORDER BY workflow_id, trigger_id", mapper);
    }

    @Override
    public void createIfAbsent(String workflowId, String triggerId, Instant nextRunAt) {
        if (find(workflowId, triggerId).isPresent()) {
            return;
        }
        try {
            jdbc.update("INSERT INTO poll_trigger_state (workflow_id, trigger_id, initialized, next_run_at,"
                    + " consecutive_failures, updated_at) VALUES (?, ?, ?, ?, 0, ?)", workflowId, triggerId, false,
                    ts(nextRunAt), ts(nextRunAt));
        } catch (DuplicateKeyException createdMeanwhile) {
            // another node got there first: the same row
        }
    }

    @Override
    public boolean claim(String workflowId, String triggerId, String runId, Instant now, Instant leaseUntil) {
        return jdbc.update("UPDATE poll_trigger_state SET run_id = ?, lease_until = ?, updated_at = ?"
                        + " WHERE workflow_id = ? AND trigger_id = ? AND run_id IS NULL AND next_run_at <= ?",
                runId, ts(leaseUntil), ts(now), workflowId, triggerId, ts(now)) == 1;
    }

    @Override
    public boolean finish(String runId, PollState o) {
        return jdbc.update("UPDATE poll_trigger_state SET cursor_value = ?, initialized = ?, next_run_at = ?,"
                        + " last_run_at = ?, last_outcome = ?, last_error = ?, last_found = ?, last_started = ?,"
                        + " consecutive_failures = ?, run_id = NULL, lease_until = NULL, last_run_id = ?, updated_at = ?,"
                        + " refused_cursor = ?, refused_at = ?, refused_by = ?"
                        + " WHERE workflow_id = ? AND trigger_id = ? AND run_id = ?",
                cut(o.cursor(), MAX_CURSOR), o.initialized(), ts(o.nextRunAt()), ts(o.lastRunAt()),
                o.lastOutcome() == null ? null : o.lastOutcome().name(), cut(o.lastError(), MAX_ERROR), o.lastFound(),
                o.lastStarted(), o.consecutiveFailures(), runId, ts(o.lastRunAt() == null ? Instant.now() : o.lastRunAt()),
                o.refused() == null ? null : cut(o.refused().cursor(), MAX_CURSOR),
                o.refused() == null ? null : ts(o.refused().since()), o.refused() == null ? null : o.refused().by(),
                o.workflowId(), o.triggerId(), runId) == 1;
    }

    @Override
    public void readAgainFrom(String runId, String cursor) {
        jdbc.update("UPDATE poll_trigger_state SET cursor_value = ?, refused_cursor = NULL, refused_at = NULL,"
                + " refused_by = NULL WHERE run_id = ?", cut(cursor, MAX_CURSOR), runId);
    }

    @Override
    public void recordError(String runId, String error) {
        jdbc.update("UPDATE poll_trigger_state SET last_error = ? WHERE run_id = ? OR last_run_id = ?",
                cut(error, MAX_ERROR), runId, runId);
    }

    @Override
    public boolean dueNow(String workflowId, String triggerId, Instant now) {
        return jdbc.update("UPDATE poll_trigger_state SET next_run_at = ?, updated_at = ? WHERE workflow_id = ?"
                + " AND trigger_id = ?", ts(now), ts(now), workflowId, triggerId) == 1;
    }

    @Override
    public Set<String> seen(String workflowId, String triggerId, Collection<String> itemKeys) {
        var found = new HashSet<String>();
        var keys = new ArrayList<>(itemKeys);
        for (int from = 0; from < keys.size(); from += 500) {
            var chunk = keys.subList(from, Math.min(keys.size(), from + 500));
            var marks = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            var args = new ArrayList<Object>();
            args.add(workflowId);
            args.add(triggerId);
            args.addAll(chunk);
            found.addAll(jdbc.queryForList("SELECT item_key FROM poll_trigger_seen WHERE workflow_id = ? AND trigger_id = ?"
                    + " AND item_key IN (" + marks + ")", String.class, args.toArray()));
        }
        return found;
    }

    @Override
    public void markSeen(String workflowId, String triggerId, Collection<String> itemKeys, Instant now) {
        var already = seen(workflowId, triggerId, itemKeys);
        var refresh = new ArrayList<Object[]>();
        var insert = new ArrayList<Object[]>();
        for (var itemKey : new java.util.LinkedHashSet<>(itemKeys)) {
            if (already.contains(itemKey)) {
                refresh.add(new Object[]{ts(now), workflowId, triggerId, itemKey});
            } else {
                insert.add(new Object[]{workflowId, triggerId, itemKey, ts(now), ts(now)});
            }
        }
        if (!refresh.isEmpty()) {
            jdbc.batchUpdate("UPDATE poll_trigger_seen SET last_seen_at = ? WHERE workflow_id = ? AND trigger_id = ?"
                    + " AND item_key = ?", refresh);
        }
        for (var row : insert) {
            try {
                jdbc.update("INSERT INTO poll_trigger_seen (workflow_id, trigger_id, item_key, first_seen_at, last_seen_at)"
                        + " VALUES (?, ?, ?, ?, ?)", row);
            } catch (DuplicateKeyException seenMeanwhile) {
                // recorded by a concurrent run: the same fact
            }
        }
    }

    @Override
    public int purgeSeenBefore(Instant cutoff) {
        return jdbc.update("DELETE FROM poll_trigger_seen WHERE last_seen_at < ?", ts(cutoff));
    }

    /**
     * Truncated to microseconds — what a TIMESTAMP column keeps. Left to the database, nanoseconds (Linux clocks
     * have them) are ROUNDED, sometimes up: a trigger made due "now" would read back as due a fraction of a
     * microsecond later than the same {@code now}, and be skipped.
     */
    private static Timestamp ts(Instant instant) {
        return instant == null ? null : Timestamp.from(instant.truncatedTo(java.time.temporal.ChronoUnit.MICROS));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static String cut(String text, int max) {
        return text == null || text.length() <= max ? text : text.substring(0, max - 1) + "…";
    }
}
