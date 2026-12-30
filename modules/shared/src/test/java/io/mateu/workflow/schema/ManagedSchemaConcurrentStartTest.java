package io.mateu.workflow.schema;

import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Replicas started together on an empty database: one creates the schema history table between another's "no
 * history table" check and its baseline, and that baseline is refused ("already exists, and is empty"). The
 * pre-2.53 chaos campaign's two-node cells hit it on their first start — one engine failed to boot. The loser must
 * wait for the winner and try again; anything else still fails as before.
 */
class ManagedSchemaConcurrentStartTest {

    static final String RACE = "Unable to baseline schema history table \"public\".\"eventconductor_schema_history\""
            + " as it already exists, and is empty.";

    @Test
    void aReplicaThatLosesTheRaceWaitsAndTriesAgain() {
        var calls = new AtomicInteger();

        var result = ManagedSchema.waitingForAnotherReplica(() -> {
            if (calls.incrementAndGet() < 3) {
                throw new FlywayException(RACE);
            }
            return "migrated";
        }, "workflow", "eventconductor_schema_history", Duration.ofSeconds(30));

        assertThat(result).isEqualTo("migrated");
        assertThat(calls).hasValue(3);
    }

    @Test
    void aReplicaThatFindsTheMigrationsOfTheOtherAlreadyThereTriesAgain() {
        var calls = new AtomicInteger();

        var result = ManagedSchema.waitingForAnotherReplica(() -> {
            if (calls.incrementAndGet() == 1) {
                throw new FlywayException("Unable to baseline schema history table \"WORKFLOW\".\"flyway_credentials_history\""
                        + " as it already contains migrations.");
            }
            return "migrated";
        }, "credentials", "flyway_credentials_history", Duration.ofSeconds(30));

        assertThat(result).isEqualTo("migrated");
        assertThat(calls).hasValue(2);
    }

    @Test
    void anyOtherFailureIsNotRetried() {
        var calls = new AtomicInteger();

        assertThatThrownBy(() -> ManagedSchema.waitingForAnotherReplica(() -> {
            calls.incrementAndGet();
            throw new FlywayException("Validate failed: checksum mismatch");
        }, "workflow", "h", Duration.ofSeconds(30))).hasMessageContaining("checksum");
        assertThat(calls).hasValue(1);
    }

    @Test
    void anEmptyHistoryThatStaysEmptyStillFailsOnceTheWaitIsOver() {
        // a replica that died between creating the table and its first migration: nobody is coming
        assertThatThrownBy(() -> ManagedSchema.waitingForAnotherReplica(() -> {
            throw new FlywayException(RACE);
        }, "workflow", "h", Duration.ofMillis(600))).hasMessageContaining("is empty");
    }
}
