package io.mateu.workflow.kafka;

import org.apache.kafka.common.errors.InvalidTopicException;
import org.apache.kafka.common.errors.NotLeaderOrFollowerException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** A record refused for what it is, against a broker that is away: only the first is given up. */
class PermanentSendFailuresTest {

    @Test
    void aRefusalOfTheRecordIsPermanentHoweverDeepItIs() {
        assertThat(PermanentSendFailures.isPermanent(new RuntimeException(new RuntimeException(
                new RecordTooLargeException("1200000 bytes"))))).isTrue();
        assertThat(PermanentSendFailures.reason(new InvalidTopicException("a b")))
                .isEqualTo("InvalidTopicException: a b");
        assertThat(PermanentSendFailures.reason(new PermanentSendFailures.InvalidDestinationException("a b")))
                .startsWith("'a b' is not a Kafka topic name");
    }

    @Test
    void anythingElseIsNot() {
        assertThat(PermanentSendFailures.isPermanent(null)).isFalse();
        assertThat(PermanentSendFailures.isPermanent(new NotLeaderOrFollowerException("electing"))).isFalse();
        assertThat(PermanentSendFailures.isPermanent(new IllegalStateException("away"))).isFalse();
    }

    @Test
    void theNamesKafkaTakes() {
        assertThat(PermanentSendFailures.isTopicName("payments.eu-1_v2")).isTrue();
        assertThat(PermanentSendFailures.isTopicName("x".repeat(249))).isTrue();
        for (var bad : new String[]{null, "", ".", "..", "a b", "pagos/eu", "año", "x".repeat(250)}) {
            assertThat(PermanentSendFailures.isTopicName(bad)).as("%s", bad).isFalse();
        }
    }
}
