package io.mateu.workflow.processindex;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * Which database a store talks to, asked of the database itself the first time it answers. Never guessed: a store
 * built while its database was down asks again at its next call, instead of writing statements meant for another
 * database for as long as the process lives.
 */
final class DatabaseProduct {

    private volatile String name;

    /** The product's name in lower case. */
    String of(Connection connection) throws SQLException {
        var known = name;
        if (known == null) {
            known = connection.getMetaData().getDatabaseProductName().toLowerCase(java.util.Locale.ROOT);
            name = known;
        }
        return known;
    }

    /** {@link #of(Connection)}, opening a connection only while it is not known. */
    String of(DataSource dataSource) throws SQLException {
        if (name != null) {
            return name;
        }
        try (var connection = dataSource.getConnection()) {
            return of(connection);
        }
    }
}
