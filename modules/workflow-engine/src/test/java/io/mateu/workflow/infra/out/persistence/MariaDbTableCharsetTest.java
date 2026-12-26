package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;
import io.mateu.workflow.schema.ManagedSchema;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * configuration.md, MariaDB: «Tables are created utf8mb4 with the binary collation, so ids and business keys compare
 * exactly, as on PostgreSQL. A database whose default collation is case-insensitive does not affect them.» The tables
 * of V69 and V70 took the database's default until V71. Here it is latin1, the server default of MariaDB up to 11.5.
 */
class MariaDbTableCharsetTest {

    static HikariDataSource dataSource;
    static JdbcTemplate jdbc;

    @BeforeAll
    static void migrate() {
        var utf = MariaDbTestDatabase.freshDatabase();
        new JdbcTemplate(utf).execute("CREATE DATABASE charset_latin1 CHARACTER SET latin1");
        dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(utf.getJdbcUrl().replaceAll("/[^/]*$", "/charset_latin1"));
        dataSource.setUsername(utf.getUsername());
        dataSource.setPassword(utf.getPassword());
        dataSource.setTransactionIsolation("TRANSACTION_READ_COMMITTED");
        utf.close();
        new ManagedSchema("workflow", "classpath:db/migration/workflow", "eventconductor_schema_history").migrate(dataSource);
        jdbc = new JdbcTemplate(dataSource);
    }

    @AfterAll
    static void close() {
        dataSource.close();
    }

    @Test
    void control_theBaselineTablesTakeAnyText() {
        jdbc.update("INSERT INTO inbound_event_receipt (receipt_key, receiver, receiver_kind, outcome, received_at, business_key) "
                + "VALUES ('k', 'r', 'TRIGGER', 'STARTED', ?, ?)", Timestamp.valueOf("2026-12-26 10:00:00"), "Łódź-東京");
        assertThat(jdbc.queryForObject("SELECT business_key FROM inbound_event_receipt", String.class)).isEqualTo("Łódź-東京");
    }

    /** The insert JpaBufferedMessageRepository.save makes: refused, the message is lost to the step that would take it. */
    @Test
    void aBufferedMessageTakesAnyText() {
        jdbc.update("INSERT INTO buffered_message (id, subscription_key, message_name, correlation_key, payload, received_at,"
                        + " expires_at) VALUES (?, ?, ?, ?, ?, ?, ?)", "m1", "hash", "guest-arrived", "Łódź-東京",
                "{\"variables\":[{\"name\":\"guest\",\"value\":\"Paweł 🏨\"}]}",
                Timestamp.valueOf("2026-12-26 10:00:00"), Timestamp.valueOf("2026-12-27 10:00:00"));
        assertThat(jdbc.queryForObject("SELECT payload FROM buffered_message WHERE id = 'm1'", String.class)).contains("Paweł 🏨");
    }

    @Test
    void everyTableIsUtf8mb4Binary() {
        assertThat(jdbc.queryForList("SELECT CONCAT(table_name, ' ', table_collation) FROM information_schema.tables WHERE"
                + " table_schema = DATABASE() AND table_name <> 'eventconductor_schema_history' AND table_collation <> 'utf8mb4_bin'",
                String.class)).isEmpty();
    }
}
