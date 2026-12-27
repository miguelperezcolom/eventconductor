package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.application.ratelimit.DispatchRateLimiter;
import io.mateu.workflow.crypto.AesGcmVariableCodec;
import io.mateu.workflow.crypto.UnknownEncryptionKeyException;
import io.mateu.workflow.crypto.VariableEncryption;
import io.mateu.workflow.infra.config.WorkerRateLimitProperties;
import io.mateu.workflow.infra.out.memory.InMemoryRateLimitStore;
import io.mateu.workflow.time.EngineClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;

/** The tasks that wait for a rate limit: one whose key is missing is passed over, and the rest are sent. */
@Isolated
class MissingKeyRateLimitTest {

    private static final Instant T0 = Instant.parse("2026-10-19T10:00:00Z");

    private static UnknownEncryptionKeyException missing() {
        var former = new VariableEncryption(new AesGcmVariableCodec("former", Map.of("former", new byte[32])));
        return catchThrowableOfType(UnknownEncryptionKeyException.class,
                () -> SensitiveFixtures.keys().open(former.seal("x")));
    }

    @AfterEach
    void clock() {
        EngineClock.reset();
    }

    @Test
    void theTasksInLineForARateLimitAreSentButTheOneThatCannotBeOpened() {
        EngineClock.set(Clock.fixed(T0, ZoneOffset.UTC));
        var properties = new WorkerRateLimitProperties();
        properties.getRateLimits().put("partner", new WorkerRateLimitProperties.Limit(2, Duration.ofMinutes(1)));
        var store = new InMemoryRateLimitStore();
        var limiter = new DispatchRateLimiter(properties, store, mock(WorkflowMetrics.class));
        for (var step : List.of("s1", "s2", "former", "s4")) {
            limiter.admitOrDefer(step, "p-" + step, "partner", 50);
        }
        EngineClock.set(Clock.fixed(T0.plusSeconds(60), ZoneOffset.UTC));
        var missing = missing();
        var sent = new ArrayList<String>();

        limiter.releaseDue(step -> {
            if ("former".equals(step)) {
                throw missing;
            }
            sent.add(step);
        });

        assertThat(sent).containsExactly("s4");
        assertThat(store.deferred("partner", 10)).extracting(d -> d.stepExecutionId()).containsExactly("former");
    }
}
