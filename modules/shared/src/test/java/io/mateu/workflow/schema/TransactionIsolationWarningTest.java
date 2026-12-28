package io.mateu.workflow.schema;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Whatever the database, the engine says at startup that it is not given the isolation it needs. */
class TransactionIsolationWarningTest {

    private final Logger log = (Logger) LoggerFactory.getLogger(ManagedSchema.class);
    private final ListAppender<ILoggingEvent> said = new ListAppender<>();

    @BeforeEach
    void listen() {
        said.start();
        log.addAppender(said);
    }

    @AfterEach
    void stopListening() {
        log.detachAppender(said);
    }

    private List<String> warningsWith(int isolation) {
        var database = new DriverManagerDataSource("jdbc:h2:mem:isolation-" + isolation + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL", "sa", "") {
            @Override
            public Connection getConnection() throws SQLException {
                var connection = super.getConnection();
                connection.setTransactionIsolation(isolation);
                return connection;
            }
        };
        new ManagedSchema("probe", "classpath:db/migration/managed-schema-test", "probe_history").migrate(database);
        return said.list.stream().filter(e -> e.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.contains("READ COMMITTED")).toList();
    }

    @Test
    void anIsolationThatReadsFromASnapshotIsWarnedAboutOnAnyDatabase() {
        assertThat(warningsWith(Connection.TRANSACTION_REPEATABLE_READ)).hasSize(1).first().asString()
                .contains("EventConductor probe").contains("TRANSACTION_READ_COMMITTED");
    }

    @Test
    void readCommittedIsNot() {
        assertThat(warningsWith(Connection.TRANSACTION_READ_COMMITTED)).isEmpty();
    }
}
