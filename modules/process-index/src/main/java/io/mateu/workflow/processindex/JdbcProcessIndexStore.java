package io.mateu.workflow.processindex;

import io.mateu.workflow.application.out.ProcessIndexRepository;
import io.mateu.workflow.paging.ServedPage;
import io.mateu.workflow.application.readmodel.ProcessIndexRow;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The process-index read store over plain JDBC, on <b>any</b> data source.
 *
 * <p>Plain JDBC and not JPA, and no Spring beyond a {@link DataSource}, because of who uses it: the
 * standalone projector, whose whole point is to be a small service that is not the engine, and the
 * engine's own <b>remote</b> read adapter, which reads a second database that must not become a
 * second {@code EntityManagerFactory}. {@code ProcessIndexDBRepository} remains the adapter for the
 * embedded case, where the index shares the engine's own persistence unit.
 *
 * <p><b>The upsert is atomic on PostgreSQL.</b> One {@code INSERT … ON CONFLICT … DO UPDATE … WHERE}
 * replaces a read-then-write: half the round-trips, and the staleness guard stops depending on the
 * caller being single-threaded per process. It currently is — the topic is keyed by {@code processId},
 * so all of a process's events land on one partition and therefore one consumer thread — but that is
 * a property of how the channel happens to be partitioned today, and a guard that survives changing
 * it costs one statement. Everything else (H2 in the tests) falls back to the guarded read-then-write,
 * which is correct under that same per-process serialisation.
 */
public class JdbcProcessIndexStore implements ProcessIndexRepository {

    private static final Logger log = LoggerFactory.getLogger(JdbcProcessIndexStore.class);

    private static final String COLUMNS = """
            process_id, business_key, name, workflow_definition_id, workflow_definition_version, status,
            completion_percentage, created, started, finished, updated_at, shard_id""";

    /**
     * The staleness guard lives in the {@code WHERE}: an event older than what is stored updates
     * nothing. {@code IS NULL} on either side means "no ordering information", and the incoming row
     * wins — the same as the read-then-write path, which only skips when both stamps are present.
     */
    private static final String POSTGRES_UPSERT = """
            INSERT INTO process_index (%s) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT (process_id) DO UPDATE SET
                business_key = EXCLUDED.business_key,
                name = EXCLUDED.name,
                workflow_definition_id = EXCLUDED.workflow_definition_id,
                workflow_definition_version = EXCLUDED.workflow_definition_version,
                status = EXCLUDED.status,
                completion_percentage = EXCLUDED.completion_percentage,
                created = EXCLUDED.created,
                started = EXCLUDED.started,
                finished = EXCLUDED.finished,
                updated_at = EXCLUDED.updated_at,
                shard_id = EXCLUDED.shard_id
            WHERE process_index.updated_at IS NULL
               OR EXCLUDED.updated_at IS NULL
               OR EXCLUDED.updated_at >= process_index.updated_at""".formatted(COLUMNS);

    private final DataSource dataSource;
    private final boolean atomicUpsert;
    /** The listing's order and page, as the database writes them: {@code NULLS LAST} and {@code LIMIT} are not everyone's. */
    private final PageSql pageSql;

    public JdbcProcessIndexStore(DataSource dataSource) {
        this.dataSource = dataSource;
        this.atomicUpsert = detectPostgres(dataSource);
        this.pageSql = PageSql.of(dataSource);
    }

    /** Newest first, rows without a creation time last, then one page. */
    /** {@code ||} is OR in MariaDB, so nested CONCAT; coalesce because MariaDB's CONCAT is NULL if any part is. */
    private static final String PORTABLE_TEXT = "lower(CONCAT(CONCAT(coalesce(name,''), ' '), coalesce(business_key,'')))";

    enum PageSql {
        /** PostgreSQL and H2. Binds the size, then the offset. */
        STANDARD(" ORDER BY created DESC NULLS LAST, process_id DESC LIMIT ? OFFSET ?", false, PORTABLE_TEXT),
        /** MariaDB sorts NULL lowest, so DESC already leaves it last; it has no NULLS LAST. */
        MARIADB(" ORDER BY created DESC, process_id DESC LIMIT ? OFFSET ?", false, PORTABLE_TEXT),
        /**
         * Oracle has no LIMIT: the offset is bound first. Its text columns are CLOBs, which {@code coalesce}
         * will not mix with {@code ''}; its {@code ||} already reads NULL as empty.
         */
        ORACLE(" ORDER BY created DESC NULLS LAST, process_id DESC OFFSET ? ROWS FETCH NEXT ? ROWS ONLY", true,
                "lower(name || ' ' || business_key)");

        final String clause;
        final boolean offsetFirst;
        /** The name and business key as one lower-case text, for the listing's text filter. */
        final String text;

        PageSql(String clause, boolean offsetFirst, String text) {
            this.clause = clause;
            this.offsetFirst = offsetFirst;
            this.text = text;
        }

        static PageSql of(DataSource dataSource) {
            try (var connection = dataSource.getConnection()) {
                var meta = connection.getMetaData();
                var product = meta.getDatabaseProductName().toLowerCase();
                if (product.contains("mariadb") || product.contains("mysql")) {
                    return MARIADB;
                }
                return product.contains("oracle") ? ORACLE : STANDARD;
            } catch (SQLException e) {
                return STANDARD;
            }
        }
    }

    private static boolean detectPostgres(DataSource dataSource) {
        try (var connection = dataSource.getConnection()) {
            var product = connection.getMetaData().getDatabaseProductName().toLowerCase();
            var postgres = product.contains("postgres");
            log.info("Process-index store on {}: {} upsert", product,
                    postgres ? "atomic ON CONFLICT" : "guarded read-then-write");
            return postgres;
        } catch (SQLException e) {
            // Not fatal and not worth failing startup over: the fallback is correct everywhere, it
            // just costs a round-trip. The database may simply not be up yet.
            log.warn("Could not identify the read database while choosing the upsert strategy; "
                    + "falling back to the guarded read-then-write ({})", e.getMessage());
            return false;
        }
    }

    @Override
    public void upsert(ProcessIndexRow row) {
        if (atomicUpsert) {
            atomicUpsert(row);
            return;
        }
        guardedUpsert(row);
    }

    private void atomicUpsert(ProcessIndexRow row) {
        withConnection(connection -> {
            int applied;
            try (var statement = connection.prepareStatement(POSTGRES_UPSERT)) {
                bindRow(statement, row);
                applied = statement.executeUpdate();
            }
            // Zero rows: the guard refused a stale event, whose attributes are stale too.
            if (applied > 0) {
                replaceAttributes(connection, row);
            }
            return null;
        });
    }

    /**
     * Replaces a process's search attributes with the row's — when the row carries them: a row from an
     * event that says nothing about them ({@code null}) leaves what is stored. One transaction, so a
     * reader never sees a process with half its attributes.
     */
    private static void replaceAttributes(Connection connection, ProcessIndexRow row) throws SQLException {
        if (row.searchAttributes() == null) {
            return;
        }
        var autoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            try (var delete = connection.prepareStatement(
                    "DELETE FROM process_index_search_attribute WHERE process_id = ?")) {
                delete.setString(1, row.processId());
                delete.executeUpdate();
            }
            if (!row.searchAttributes().isEmpty()) {
                try (var insert = connection.prepareStatement("INSERT INTO process_index_search_attribute"
                        + " (process_id, attr_name, attr_type, keyword_value, number_value, date_value)"
                        + " VALUES (?,?,?,?,?,?)")) {
                    for (var value : row.searchAttributes()) {
                        insert.setString(1, row.processId());
                        insert.setString(2, value.name());
                        insert.setString(3, value.type().keyword());
                        insert.setString(4, value.keyword());
                        if (value.number() == null) {
                            insert.setNull(5, java.sql.Types.DOUBLE);
                        } else {
                            insert.setDouble(5, value.number());
                        }
                        insert.setTimestamp(6, timestamp(value.date()));
                        insert.addBatch();
                    }
                    insert.executeBatch();
                }
            }
            connection.commit();
        } catch (SQLException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(autoCommit);
        }
    }

    /** The search attributes the index holds for a process — for tests and diagnosis. */
    public List<io.mateu.workflow.search.SearchAttributeValue> searchAttributesOf(String processId) {
        return withConnection(connection -> {
            var found = new ArrayList<io.mateu.workflow.search.SearchAttributeValue>();
            try (var statement = connection.prepareStatement("SELECT attr_name, attr_type, keyword_value,"
                    + " number_value, date_value FROM process_index_search_attribute WHERE process_id = ?"
                    + " ORDER BY attr_name")) {
                statement.setString(1, processId);
                try (var rows = statement.executeQuery()) {
                    while (rows.next()) {
                        var number = rows.getDouble("number_value");
                        found.add(new io.mateu.workflow.search.SearchAttributeValue(rows.getString("attr_name"),
                                io.mateu.workflow.search.SearchAttributeType.of(rows.getString("attr_type")),
                                rows.getString("keyword_value"), rows.wasNull() ? null : number,
                                timestamp(rows, "date_value")));
                    }
                }
            }
            return List.copyOf(found);
        });
    }

    /** Read the stored stamp, skip an older event, otherwise delete-and-insert. */
    private void guardedUpsert(ProcessIndexRow row) {
        withConnection(connection -> {
            var stored = queryOne(connection,
                    "SELECT updated_at FROM process_index WHERE process_id = ?",
                    statement -> statement.setString(1, row.processId()),
                    rows -> timestamp(rows, "updated_at"));
            if (stored.isPresent() && row.updatedAt() != null && row.updatedAt().isBefore(stored.get())) {
                return null;
            }
            try (var delete = connection.prepareStatement("DELETE FROM process_index WHERE process_id = ?")) {
                delete.setString(1, row.processId());
                delete.executeUpdate();
            }
            try (var insert = connection.prepareStatement(
                    "INSERT INTO process_index (" + COLUMNS + ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?)")) {
                bindRow(insert, row);
                insert.executeUpdate();
            }
            replaceAttributes(connection, row);
            return null;
        });
    }

    @Override
    public int deleteByProcessIds(Collection<String> processIds) {
        if (processIds.isEmpty()) {
            return 0;
        }
        return withConnection(connection -> {
            var deleted = 0;
            var ids = List.copyOf(processIds);
            for (int from = 0; from < ids.size(); from += 500) {
                var chunk = ids.subList(from, Math.min(ids.size(), from + 500));
                try (var delete = connection.prepareStatement("DELETE FROM process_index WHERE process_id IN ("
                        + String.join(",", java.util.Collections.nCopies(chunk.size(), "?")) + ")")) {
                    for (int i = 0; i < chunk.size(); i++) {
                        delete.setString(i + 1, chunk.get(i));
                    }
                    deleted += delete.executeUpdate();
                }
                try (var delete = connection.prepareStatement("DELETE FROM process_index_search_attribute WHERE process_id IN ("
                        + String.join(",", java.util.Collections.nCopies(chunk.size(), "?")) + ")")) {
                    for (int i = 0; i < chunk.size(); i++) {
                        delete.setString(i + 1, chunk.get(i));
                    }
                    delete.executeUpdate();
                }
            }
            return deleted;
        });
    }

    @Override
    public List<ProcessIndexRow> findByStatusIn(Collection<String> statuses) {
        if (statuses.isEmpty()) {
            return List.of();
        }
        var list = List.copyOf(statuses);
        return query("SELECT " + COLUMNS + " FROM process_index WHERE status IN (" + placeholders(list.size()) + ")",
                statement -> bindAll(statement, 1, list));
    }

    @Override
    public List<ProcessIndexRow> findByWorkflowDefinitionIdAndStatusIn(String workflowDefinitionId,
                                                                      Collection<String> statuses) {
        if (statuses.isEmpty()) {
            return List.of();
        }
        var list = List.copyOf(statuses);
        return query("SELECT " + COLUMNS + " FROM process_index WHERE workflow_definition_id = ? "
                        + "AND status IN (" + placeholders(list.size()) + ")",
                statement -> {
                    statement.setString(1, workflowDefinitionId);
                    bindAll(statement, 2, list);
                });
    }

    @Override
    public Optional<ProcessIndexRow> findByBusinessKey(String businessKey) {
        return query("SELECT " + COLUMNS + " FROM process_index WHERE business_key = ?",
                statement -> statement.setString(1, businessKey)).stream().findFirst();
    }

    @Override
    public Optional<ProcessIndexRow> findByProcessId(String processId) {
        return query("SELECT " + COLUMNS + " FROM process_index WHERE process_id = ?",
                statement -> statement.setString(1, processId)).stream().findFirst();
    }

    @Override
    public Map<String, Long> countByStatus() {
        return withConnection(connection -> {
            var counts = new LinkedHashMap<String, Long>();
            try (var statement = connection.prepareStatement(
                    "SELECT status, count(*) FROM process_index GROUP BY status");
                 var rows = statement.executeQuery()) {
                while (rows.next()) {
                    counts.put(rows.getString(1), rows.getLong(2));
                }
            }
            return counts;
        });
    }

    /**
     * One page of the operator listing, over the read database.
     *
     * <p>This is the implementation that matters for a sharded fleet: in
     * {@code workflow.projection.mode=remote} the engine reads the index through <b>this</b> store,
     * so a listing that could not be paged here would fall back to the shard's own write database —
     * which is exactly the per-shard view the read model exists to replace.
     *
     * <p>Ordered, filtered and paged in SQL, and counted separately, for the same reason the
     * write-side listing is: the alternative is fetching a fleet to show ten rows of it.
     */
    @Override
    public Optional<ProcessIndexPage> search(String searchText, boolean onlyErrors, int page, int size) {
        return search(searchText, onlyErrors, List.of(), page, size);
    }

    /**
     * The listing narrowed by search attributes as well: one {@code EXISTS} per condition over
     * {@code process_index_search_attribute}, every value a bound parameter (see
     * {@link SearchAttributeConditions}).
     */
    @Override
    public Optional<ProcessIndexPage> search(String searchText, boolean onlyErrors,
                                             List<io.mateu.workflow.search.SearchAttributeFilter> attributes,
                                             int page, int size) {
        return search(searchText, onlyErrors, attributes, false, page, size);
    }

    /** And without the child runs of PROCESS steps, told apart by their business key. */
    @Override
    public Optional<ProcessIndexPage> search(String searchText, boolean onlyErrors,
                                             List<io.mateu.workflow.search.SearchAttributeFilter> attributes,
                                             boolean topLevelOnly, int page, int size) {
        var pattern = (searchText == null || searchText.isBlank())
                ? null : io.mateu.workflow.search.LikePattern.containing(searchText);
        var where = new StringBuilder(" WHERE 1=1");
        var params = new ArrayList<Object>();
        if (onlyErrors) {
            where.append(" AND status = 'ERROR'");
        }
        if (topLevelOnly) {
            where.append(" AND (business_key IS NULL OR business_key NOT LIKE ? ESCAPE '!')");
            params.add(io.mateu.workflow.search.LikePattern.startingWith(CHILD_BUSINESS_KEY_PREFIX));
        }
        if (pattern != null) {
            // Nested two-argument CONCAT, not ||: MariaDB reads || as OR, and Oracle's CONCAT takes two arguments.
            where.append(" AND ").append(pageSql.text).append(" LIKE ? ESCAPE '!'");
            params.add(pattern);
        }
        var conditions = SearchAttributeConditions.of(SearchAttributeConditions.Dialect.SQL,
                "process_index_search_attribute", "process_index.process_id", attributes, "a");
        where.append(conditions.text());
        params.addAll(conditions.positional());
        var filter = where.toString();
        return withConnection(connection -> {
            long total;
            try (var statement = connection.prepareStatement(
                    "SELECT count(*) FROM process_index" + filter)) {
                bindParams(statement, params);
                try (var rows = statement.executeQuery()) {
                    rows.next();
                    total = rows.getLong(1);
                }
            }
            var served = ServedPage.of(page, size, total);
            var found = new ArrayList<ProcessIndexRow>();
            try (var statement = connection.prepareStatement("SELECT " + COLUMNS + " FROM process_index"
                    + filter + pageSql.clause)) {
                var i = bindParams(statement, params) + 1;
                if (pageSql.offsetFirst) {
                    statement.setLong(i++, served.offset());
                    statement.setInt(i, served.size());
                } else {
                    statement.setInt(i++, served.size());
                    statement.setLong(i, served.offset());
                }
                try (var rows = statement.executeQuery()) {
                    while (rows.next()) {
                        found.add(readRow(rows));
                    }
                }
            }
            return Optional.of(new ProcessIndexPage(List.copyOf(found), total,
                    served.number(), served.size()));
        });
    }

    // ---- plumbing -------------------------------------------------------------------------------

    private List<ProcessIndexRow> query(String sql, Binder binder) {
        return withConnection(connection -> {
            var found = new ArrayList<ProcessIndexRow>();
            try (var statement = connection.prepareStatement(sql)) {
                binder.bind(statement);
                try (var rows = statement.executeQuery()) {
                    while (rows.next()) {
                        found.add(readRow(rows));
                    }
                }
            }
            return List.copyOf(found);
        });
    }

    private <T> Optional<T> queryOne(Connection connection, String sql, Binder binder, RowReader<T> reader)
            throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            binder.bind(statement);
            try (var rows = statement.executeQuery()) {
                return rows.next() ? Optional.ofNullable(reader.read(rows)) : Optional.empty();
            }
        }
    }

    private <T> T withConnection(ConnectionCallback<T> callback) {
        try (var connection = dataSource.getConnection()) {
            return callback.call(connection);
        } catch (SQLException e) {
            throw new IllegalStateException("Process-index read store failed", e);
        }
    }

    private static void bindRow(PreparedStatement statement, ProcessIndexRow row) throws SQLException {
        statement.setString(1, row.processId());
        statement.setString(2, row.businessKey());
        statement.setString(3, row.name());
        statement.setString(4, row.workflowDefinitionId());
        statement.setInt(5, row.workflowDefinitionVersion());
        statement.setString(6, row.status());
        statement.setInt(7, row.completionPercentage());
        statement.setTimestamp(8, timestamp(row.created()));
        statement.setTimestamp(9, timestamp(row.started()));
        statement.setTimestamp(10, timestamp(row.finished()));
        statement.setTimestamp(11, timestamp(row.updatedAt()));
        statement.setString(12, row.shardId());
    }

    private static ProcessIndexRow readRow(ResultSet rows) throws SQLException {
        return new ProcessIndexRow(
                rows.getString("process_id"),
                rows.getString("business_key"),
                rows.getString("name"),
                rows.getString("workflow_definition_id"),
                rows.getInt("workflow_definition_version"),
                rows.getString("status"),
                rows.getInt("completion_percentage"),
                timestamp(rows, "created"),
                timestamp(rows, "started"),
                timestamp(rows, "finished"),
                timestamp(rows, "updated_at"),
                rows.getString("shard_id"));
    }

    /** Binds the values in order from the first placeholder; returns how many were bound. */
    private static int bindParams(PreparedStatement statement, List<Object> values) throws SQLException {
        for (var i = 0; i < values.size(); i++) {
            var value = values.get(i);
            if (value instanceof LocalDateTime moment) {
                statement.setTimestamp(i + 1, timestamp(moment));
            } else if (value instanceof Double number) {
                statement.setDouble(i + 1, number);
            } else {
                statement.setString(i + 1, (String) value);
            }
        }
        return values.size();
    }

    private static void bindAll(PreparedStatement statement, int from, List<String> values) throws SQLException {
        for (var i = 0; i < values.size(); i++) {
            statement.setString(from + i, values.get(i));
        }
    }

    private static String placeholders(int count) {
        return String.join(",", java.util.Collections.nCopies(count, "?"));
    }

    private static Timestamp timestamp(LocalDateTime value) {
        return value == null ? null : Timestamp.valueOf(value);
    }

    private static LocalDateTime timestamp(ResultSet rows, String column) throws SQLException {
        var value = rows.getTimestamp(column);
        return value == null ? null : value.toLocalDateTime();
    }

    @FunctionalInterface
    private interface Binder {
        void bind(PreparedStatement statement) throws SQLException;
    }

    @FunctionalInterface
    private interface RowReader<T> {
        T read(ResultSet rows) throws SQLException;
    }

    @FunctionalInterface
    private interface ConnectionCallback<T> {
        T call(Connection connection) throws SQLException;
    }
}
