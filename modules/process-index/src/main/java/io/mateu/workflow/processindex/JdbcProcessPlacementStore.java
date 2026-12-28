package io.mateu.workflow.processindex;

import io.mateu.workflow.application.out.ProcessPlacementRepository;
import io.mateu.workflow.search.LikePattern;
import io.mateu.workflow.time.EngineClock;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * The placement claim over JDBC.
 *
 * <p>On PostgreSQL the whole thing is one statement:
 *
 * <pre>
 * INSERT INTO process_placement (business_key, shard_id, claimed_at) VALUES (?,?,?)
 * ON CONFLICT (business_key) DO UPDATE SET claimed_at = (now, while its shard is in the registry)
 * RETURNING shard_id, claimed_at
 * </pre>
 *
 * <p>The {@code DO UPDATE} never touches the shard. It makes {@code RETURNING} yield a row on
 * conflict — {@code DO NOTHING} returns nothing at all, which would force a second query and put a
 * race back between the two. One round-trip, and the winner and every loser read the same answer.
 *
 * <p>Elsewhere (MariaDB, Oracle, H2) the same contract is met by insert-then-read-on-conflict: the
 * primary key is what actually decides the winner in both cases, so the only difference is how many
 * round-trips it takes to find out.
 *
 * <p><b>Only a duplicate key is caught.</b> Any other failure of the insert, a database that takes no writes
 * included, is a claim that was not made. A claim that cannot be made must fail the creation — see
 * {@link ProcessPlacementRepository}.
 */
public class JdbcProcessPlacementStore implements ProcessPlacementRepository {

    private static final String POSTGRES_CLAIM = """
            INSERT INTO process_placement (business_key, shard_id, claimed_at) VALUES (?,?,?)
            ON CONFLICT (business_key) DO UPDATE SET claimed_at = CASE
                WHEN process_placement.shard_id = ANY(?) THEN EXCLUDED.claimed_at
                ELSE process_placement.claimed_at END
            RETURNING shard_id, claimed_at""";

    private static final String INSERT = """
            INSERT INTO process_placement (business_key, shard_id, claimed_at) VALUES (?,?,?)""";

    private static final String SELECT =
            "SELECT shard_id, claimed_at FROM process_placement WHERE business_key = ?";

    private static final String REPLACE = """
            UPDATE process_placement SET shard_id = ?, claimed_at = ?
            WHERE business_key = ? AND shard_id = ? AND claimed_at = ?""";

    private static final String FORGET =
            "DELETE FROM process_placement WHERE business_key LIKE ? ESCAPE '!' AND claimed_at < ?";

    private final DataSource dataSource;
    private final DatabaseProduct product = new DatabaseProduct();

    public JdbcProcessPlacementStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public java.util.Optional<String> find(String businessKey) {
        if (businessKey == null || businessKey.isBlank()) {
            return java.util.Optional.empty();
        }
        try (var connection = dataSource.getConnection();
             var statement = connection.prepareStatement(SELECT)) {
            statement.setString(1, businessKey);
            try (var rows = statement.executeQuery()) {
                return rows.next() ? java.util.Optional.ofNullable(rows.getString(1))
                        : java.util.Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Could not read the shard for business key '" + businessKey + "'", e);
        }
    }

    @Override
    public String claim(String businessKey, String candidateShardId) {
        return claim(businessKey, candidateShardId, List.of()).shardId();
    }

    @Override
    public Placement claim(String businessKey, String candidateShardId, Collection<String> active) {
        try (var connection = dataSource.getConnection()) {
            var now = now();
            if (product.of(connection).contains("postgres")) {
                try (var statement = connection.prepareStatement(POSTGRES_CLAIM)) {
                    statement.setString(1, businessKey);
                    statement.setString(2, candidateShardId);
                    statement.setTimestamp(3, now);
                    statement.setArray(4, connection.createArrayOf("varchar", active.toArray()));
                    try (var rows = statement.executeQuery()) {
                        if (!rows.next()) {
                            throw new SQLException("the claim answered no placement");
                        }
                        return placementOf(rows);
                    }
                }
            }
            try (var statement = connection.prepareStatement(INSERT)) {
                statement.setString(1, businessKey);
                statement.setString(2, candidateShardId);
                statement.setTimestamp(3, now);
                statement.executeUpdate();
                return new Placement(candidateShardId, now.toLocalDateTime());
            } catch (SQLException e) {
                if (!duplicateKey(e)) {
                    throw e;
                }
            }
            // Somebody claimed it first — theirs is the placement, and it is not negotiable.
            var incumbent = read(connection, businessKey)
                    .orElseThrow(() -> new SQLException("the key is taken, and its placement cannot be read"));
            if (active.contains(incumbent.shardId())) {
                replace(connection, businessKey, incumbent, incumbent.shardId(), now);
            }
            return incumbent;
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Could not claim a shard for business key '" + businessKey + "'", e);
        }
    }

    @Override
    public boolean replace(String businessKey, Placement seen, String shardId) {
        if (seen.lastAskedAt() == null) {
            return false;
        }
        try (var connection = dataSource.getConnection()) {
            return replace(connection, businessKey, seen, shardId, now());
        } catch (SQLException e) {
            throw new IllegalStateException(
                    "Could not place business key '" + businessKey + "' on shard '" + shardId + "'", e);
        }
    }

    @Override
    public Optional<Placement> read(String businessKey) {
        try (var connection = dataSource.getConnection()) {
            return read(connection, businessKey);
        } catch (SQLException e) {
            throw new IllegalStateException("Could not read the shard of business key '" + businessKey + "'", e);
        }
    }

    @Override
    public int forget(String prefix, LocalDateTime moment) {
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement(FORGET)) {
            statement.setString(1, LikePattern.startingWith(prefix));
            statement.setTimestamp(2, Timestamp.valueOf(moment));
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Could not forget the keys that start with '" + prefix + "'", e);
        }
    }

    private static boolean replace(Connection connection, String businessKey, Placement seen, String shardId,
                                   Timestamp now) throws SQLException {
        try (var statement = connection.prepareStatement(REPLACE)) {
            statement.setString(1, shardId);
            statement.setTimestamp(2, now);
            statement.setString(3, businessKey);
            statement.setString(4, seen.shardId());
            statement.setTimestamp(5, Timestamp.valueOf(seen.lastAskedAt()));
            return statement.executeUpdate() == 1;
        }
    }

    /** As every database stores it, so that what is read back equals it. */
    private static Timestamp now() {
        return Timestamp.valueOf(EngineClock.now().truncatedTo(ChronoUnit.MICROS));
    }

    /** SQLSTATE class 23, integrity constraint violation: the only constraint an insert here can violate is the key. */
    private static boolean duplicateKey(SQLException e) {
        return e.getSQLState() != null && e.getSQLState().startsWith("23");
    }

    private static Optional<Placement> read(Connection connection, String businessKey) throws SQLException {
        try (var statement = connection.prepareStatement(SELECT)) {
            statement.setString(1, businessKey);
            try (var rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(placementOf(rows)) : Optional.empty();
            }
        }
    }

    private static Placement placementOf(ResultSet rows) throws SQLException {
        var askedAt = rows.getTimestamp(2);
        return new Placement(rows.getString(1), askedAt == null ? null : askedAt.toLocalDateTime());
    }
}
