package io.mateu.workflow.worker.camel;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RateLimitTest {

    long now = 0;
    final List<Long> slept = new ArrayList<>();

    private RateLimit limit(long intervalMillis) {
        return new RateLimit(TimeUnit.MILLISECONDS.toNanos(intervalMillis), () -> now, nanos -> {
            slept.add(TimeUnit.NANOSECONDS.toMillis(nanos));
            now += nanos;
        });
    }

    @Test
    void sendsAreSpacedEvenlyAndWaitTheirTurn() throws Exception {
        var limit = limit(100);
        assertThat(limit.acquire(Duration.ofSeconds(1))).isTrue();
        assertThat(limit.acquire(Duration.ofSeconds(1))).isTrue();
        assertThat(limit.acquire(Duration.ofSeconds(1))).isTrue();
        assertThat(slept).containsExactly(100L, 100L);

        now += TimeUnit.MILLISECONDS.toNanos(1000); // idle: no credit is saved up beyond the next slot
        assertThat(limit.acquire(Duration.ofSeconds(1))).isTrue();
        assertThat(slept).hasSize(2);
    }

    @Test
    void aSlotFurtherThanTheMaxWaitIsNotTaken() throws Exception {
        var limit = limit(500);
        assertThat(limit.acquire(Duration.ofMillis(100))).isTrue();
        assertThat(limit.acquire(Duration.ofMillis(100))).isFalse();
        now += TimeUnit.MILLISECONDS.toNanos(450);
        assertThat(limit.acquire(Duration.ofMillis(100))).isTrue(); // the refused call did not push the slot
        assertThat(slept).containsExactly(50L);
    }

    @Test
    void parsesRates() {
        assertThat(RateLimit.parse(null, "x")).isNull();
        assertThat(RateLimit.parse(" ", "x")).isNull();
        assertThat(RateLimit.parse("20/s", "x").intervalNanos()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(50));
        assertThat(RateLimit.parse("120 / min", "x").intervalNanos()).isEqualTo(TimeUnit.MILLISECONDS.toNanos(500));
        assertThat(RateLimit.parse("3600/h", "x").intervalNanos()).isEqualTo(TimeUnit.SECONDS.toNanos(1));
        assertThatThrownBy(() -> RateLimit.parse("fast", "workflow.camel.endpoints.a")).hasMessageContaining("endpoints.a.rate");
        assertThatThrownBy(() -> RateLimit.parse("0/s", "x")).hasMessageContaining("not a rate");
    }
}
