package io.mateu.workflow.infra.out.persistence;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Free text the engine stores whole, on each database's migrated schema: a value well past the old
 * {@code varchar(255)} goes in and comes back unchanged (V66). H2 does not enforce a VARCHAR length, so
 * only a real database can catch a column that is too narrow; one subclass per database.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class FreeTextColumnsContract {

    static final String LONG_TEXT = "A definition described at length. ".repeat(59).substring(0, 2000);

    DataSource dataSource;
    JdbcTemplate jdbc;

    abstract DataSource newMigratedDatabase();

    abstract void dispose(DataSource dataSource);

    @BeforeAll
    void migrate() {
        dataSource = newMigratedDatabase();
        jdbc = new JdbcTemplate(dataSource);
    }

    @AfterAll
    void close() {
        if (dataSource != null) {
            dispose(dataSource);
        }
    }

    @Test
    void aDefinitionsDescriptionIsStoredWhole() {
        jdbc.update("INSERT INTO workflow_definition_entity (id, version, limit_concurrent_executions, "
                        + "max_concurrent_executions, enqueue_on_limit, default_max_step_executions, paused, max_steps, "
                        + "description) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                "long-description", 1, false, 0, false, 0, false, 0, LONG_TEXT);

        assertThat(jdbc.queryForObject("SELECT description FROM workflow_definition_entity WHERE id = ?",
                String.class, "long-description")).isEqualTo(LONG_TEXT);
    }

    @Test
    void aRollbackReasonIsStoredWhole() {
        jdbc.update("INSERT INTO process_entity (id, completion_percentage, workflow_definition_version, test_run, "
                + "rollback_reason) VALUES (?, ?, ?, ?, ?)", "p-long-reason", 0, 1, false, LONG_TEXT);

        assertThat(jdbc.queryForObject("SELECT rollback_reason FROM process_entity WHERE id = ?",
                String.class, "p-long-reason")).isEqualTo(LONG_TEXT);
    }

    /** 2000 characters fit the column, and 6000 bytes do not fit Oracle's: the receipt was not written. */
    @Test
    void aReceiptsDetailOfManyByteCharactersIsCutToWhatTheColumnTakes() {
        for (var text : java.util.List.of("\u5bbf".repeat(3000), "\ud83c\udfe8".repeat(3000), "x".repeat(3000))) {
            var cut = JpaEventReceiptRepository.cut(text, 2000);
            assertThat(text).startsWith(cut);
            assertThat(cut.length()).isGreaterThan(1300).isLessThanOrEqualTo(2000);
            assertThat(Character.isHighSurrogate(cut.charAt(cut.length() - 1))).as("no character halved").isFalse();
            var key = "r-" + text.codePointAt(0);
            jdbc.update("INSERT INTO inbound_event_receipt (receipt_key, receiver, receiver_kind, outcome, received_at, detail) "
                    + "VALUES (?, ?, ?, ?, ?, ?)", key, "r", "DISCARDED", "DISCARDED",
                    java.sql.Timestamp.valueOf("2026-12-21 10:00:00"), cut);
            assertThat(jdbc.queryForObject("SELECT detail FROM inbound_event_receipt WHERE receipt_key = ?",
                    String.class, key)).isEqualTo(cut);
        }
    }
}
