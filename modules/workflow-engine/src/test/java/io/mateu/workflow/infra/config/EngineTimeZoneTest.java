package io.mateu.workflow.infra.config;

import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

class EngineTimeZoneTest {

    @Test
    void warnsOnlyOfAZoneThatChangesItsClocks() {
        assertThat(EngineTimeZone.warnOfClockChanges(ZoneId.of("Europe/Madrid"))).isTrue();
        assertThat(EngineTimeZone.warnOfClockChanges(ZoneId.of("UTC"))).isFalse();
        assertThat(EngineTimeZone.warnOfClockChanges(ZoneOffset.ofHours(2))).isFalse();
        // It changed them once, and will not again.
        assertThat(EngineTimeZone.warnOfClockChanges(ZoneId.of("Asia/Tokyo"))).isFalse();
    }
}
