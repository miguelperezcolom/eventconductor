package io.mateu.workflow.integration.polling;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

/** The polling state on MongoDB: the JDBC store's cases. Skipped without Docker (or -Dworkflow.tests.mongo.uri). */
class MongoPollStateRepositoryTest {

    final Instant now = Instant.parse("2026-12-06T10:00:00Z");
    MongoPollStateRepository repository;

    private static org.testcontainers.mongodb.MongoDBContainer container;
    private static com.mongodb.client.MongoClient client;

    static synchronized org.springframework.data.mongodb.core.MongoTemplate freshDatabase() {
        if (client == null) {
            var uri = System.getProperty("workflow.tests.mongo.uri", "");
            if (uri.isBlank()) {
                boolean docker;
                try {
                    docker = org.testcontainers.DockerClientFactory.instance().isDockerAvailable();
                } catch (Throwable e) {
                    docker = false;
                }
                org.junit.jupiter.api.Assumptions.assumeTrue(docker, "Docker is not available: MongoDB tests are skipped");
                container = new org.testcontainers.mongodb.MongoDBContainer("mongo:8.0");
                container.start();
                uri = container.getConnectionString();
            }
            client = com.mongodb.client.MongoClients.create(uri);
        }
        return new org.springframework.data.mongodb.core.MongoTemplate(client, "t_" + System.nanoTime());
    }

    @BeforeEach
    void setUp() {
        repository = new MongoPollStateRepository(freshDatabase());
    }

    @Test
    void onlyOneOfManyConcurrentClaimsWinsAndOnlyItsHolderFinishesTheRun() throws Exception {
        repository.createIfAbsent("wf", "rows", now);
        repository.createIfAbsent("wf", "rows", now.plusSeconds(60)); // exists: unchanged
        assertThat(repository.find("wf", "rows")).get().extracting(PollState::nextRunAt).isEqualTo(now);

        var pool = Executors.newFixedThreadPool(8);
        var claims = pool.invokeAll(java.util.stream.IntStream.range(0, 8).<Callable<Boolean>>mapToObj(i ->
                () -> repository.claim("wf", "rows", "run-" + i, now, now.plusSeconds(120))).toList());
        pool.shutdown();
        var won = claims.stream().filter(f -> {
            try {
                return f.get();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).count();
        assertThat(won).isEqualTo(1);

        var state = repository.find("wf", "rows").orElseThrow();
        assertThat(state.inFlight()).isTrue();
        assertThat(repository.findByRun(state.runId())).contains(state);
        assertThat(repository.claim("wf", "rows", "late", now.plusSeconds(1), now.plusSeconds(2))).isFalse();

        var outcome = new PollState("wf", "rows", "c-1", true, now.plus(Duration.ofMinutes(5)), now, PollState.Outcome.OK,
                null, 3, 1, 0, null, null, null);
        assertThat(repository.finish("someone-else", outcome)).isFalse();
        assertThat(repository.finish(state.runId(), outcome)).isTrue();
        assertThat(repository.finish(state.runId(), outcome)).as("a duplicate reply").isFalse();

        var done = repository.find("wf", "rows").orElseThrow();
        assertThat(done.inFlight()).isFalse();
        assertThat(done.cursor()).isEqualTo("c-1");
        assertThat(done.lastRunId()).isEqualTo(state.runId());
        assertThat(done.lastFound()).isEqualTo(3);
        assertThat(done.nextRunAt()).isEqualTo(now.plus(Duration.ofMinutes(5)).truncatedTo(ChronoUnit.MICROS));

        repository.recordError(state.runId(), "HTTP_503: down");
        assertThat(repository.findByRun(state.runId())).get().extracting(PollState::lastError).isEqualTo("HTTP_503: down");
        assertThat(repository.dueNow("wf", "rows", now)).isTrue();
        assertThat(repository.find("wf", "rows")).get().extracting(PollState::nextRunAt).isEqualTo(now);
        assertThat(repository.findAll()).hasSize(1);
    }

    @Test
    void aTriggerMadeDueNowIsDueAtThatSameInstantWhateverItsNanoseconds() {
        // Linux clocks carry nanoseconds; a TIMESTAMP keeps microseconds and rounds — sometimes up, which made a
        // trigger created or made due "now" read back as due later than that same now, and its poll was skipped.
        var withNanos = now.plusNanos(999); // rounds UP to the next microsecond if left to the database
        repository.createIfAbsent("wf", "rows", withNanos);
        assertThat(repository.find("wf", "rows").orElseThrow().nextRunAt()).isBeforeOrEqualTo(withNanos);
        assertThat(repository.claim("wf", "rows", "run-1", withNanos, withNanos.plusSeconds(60))).isTrue();

        var outcome = new PollState("wf", "rows", null, true, withNanos.plusSeconds(300), withNanos,
                PollState.Outcome.OK, null, 0, 0, 0, null, null, null);
        assertThat(repository.finish("run-1", outcome)).isTrue();
        var later = withNanos.plusNanos(1_499);
        assertThat(repository.dueNow("wf", "rows", later)).isTrue();
        assertThat(repository.find("wf", "rows").orElseThrow().nextRunAt()).isBeforeOrEqualTo(later);
    }

    @Test
    void seenItemsAreRememberedRefreshedAndForgottenAfterTheirRetention() {
        repository.markSeen("wf", "rows", List.of("a", "b"), now);
        repository.markSeen("wf", "rows", List.of("b", "c"), now.plus(Duration.ofDays(10)));
        assertThat(repository.seen("wf", "rows", List.of("a", "b", "c", "d"))).containsExactlyInAnyOrder("a", "b", "c");
        assertThat(repository.seen("wf", "other", List.of("a"))).isEmpty();

        assertThat(repository.purgeSeenBefore(now.plus(Duration.ofDays(5)))).isEqualTo(1);
        assertThat(repository.seen("wf", "rows", List.of("a", "b", "c"))).containsExactlyInAnyOrder("b", "c");
    }

    @Test
    void theCursorOfARefusedItemIsKeptUntilTheRunThatReadsFromItAgain() {
        repository.createIfAbsent("wf", "rows", now);
        assertThat(repository.claim("wf", "rows", "run-1", now, now.plusSeconds(60))).isTrue();
        var refused = new PollState.Refused("c-1", now, "hash");
        assertThat(repository.finish("run-1", new PollState("wf", "rows", "c-2", true, now, now, PollState.Outcome.OK, null,
                1, 0, 0, null, null, null, refused))).isTrue();
        assertThat(repository.claim("wf", "rows", "run-2", now, now.plusSeconds(60))).isTrue();
        repository.recordError("run-2", "a log line");
        repository.dueNow("wf", "rows", now);
        assertThat(repository.find("wf", "rows").orElseThrow().refused()).isEqualTo(refused);

        repository.readAgainFrom("run-1", "not this run");
        assertThat(repository.find("wf", "rows").orElseThrow().cursor()).isEqualTo("c-2");
        repository.readAgainFrom("run-2", "c-1");
        var state = repository.find("wf", "rows").orElseThrow();
        assertThat(state.cursor()).isEqualTo("c-1");
        assertThat(state.refused()).isNull();
        assertThat(state.runId()).isEqualTo("run-2");
    }
}
