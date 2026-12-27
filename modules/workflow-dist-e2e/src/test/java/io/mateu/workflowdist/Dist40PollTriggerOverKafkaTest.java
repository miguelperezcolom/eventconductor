package io.mateu.workflowdist;

import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.integration.polling.PollState;
import io.mateu.workflow.integration.polling.PollStateRepository;
import io.mateu.workflow.integration.polling.PollTriggers;
import io.mateu.workflowdist.support.AbstractDistTest;
import io.mateu.workflowdist.support.DistInfra;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * DIST-40 — a polling trigger in kafka mode: the orchestrator's scheduler dispatches {@code http-poll@1} on
 * {@code http-calls} (the engine itself never calls out), the HTTP worker consuming that topic makes the call and
 * answers on {@code upstream}, and the reply — a detached task's, keyed by no process — is ingested: the row seen
 * for the first time starts one process, the rows already there and the rows seen again start none. The state
 * (cursor, seen rows) is in PostgreSQL.
 */
class Dist40PollTriggerOverKafkaTest extends AbstractDistTest {

    static final String WORKFLOW = "dist-poll-trigger";
    static final String TRIGGER = "partner-rows";

    static ConfigurableApplicationContext pod;
    static HttpServer sheet;
    // What the sheet already holds when the orchestrator starts: its first poll (initial: skip) learns it.
    static final AtomicReference<String> rows = new AtomicReference<>("[{\"id\":\"R-1\",\"updated\":\"2026-12-01\"}]");
    static final List<String> requests = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void startPods() throws Exception {
        sheet = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        sheet.createContext("/rows", exchange -> {
            requests.add(exchange.getRequestURI().toString());
            var bytes = ("{\"rows\":" + rows.get() + "}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        sheet.start();
        DistInfra.ensureStarted();
        // This suite runs without Flyway (Hibernate updates the engine's tables): the module's migration, as a DBA would.
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/polling/V1__poll_triggers.sql"),
                new ClassPathResource("db/migration/polling/V2__poll_refused_items.sql"))
                .execute(DistInfra.jdbc().getDataSource());
        pod = DistInfra.startOrchestrator(Map.of(
                "workflow.poll.enabled", "true",
                "workflow.poll.tick", "PT0.2S",
                "workflow.http.connections.partner-sheet.base-url", "http://127.0.0.1:" + sheet.getAddress().getPort()));
    }

    @AfterAll
    static void stopPods() {
        pod.close();
        sheet.stop(0);
    }

    private static PollState state() {
        return pod.getBean(PollStateRepository.class).find(WORKFLOW, TRIGGER).orElse(null);
    }

    private static int processes() {
        return DistInfra.jdbc().queryForObject(
                "SELECT count(*) FROM process_entity WHERE business_key LIKE 'dist-poll-%'", Integer.class);
    }

    /** Makes the trigger due and waits until a run after {@code since} has finished well. */
    private static void pollAndWait(java.time.Instant since) {
        pod.getBean(PollTriggers.class).runNow(WORKFLOW, TRIGGER);
        await().atMost(DEFAULT_TIMEOUT).pollInterval(Duration.ofMillis(200)).until(() -> {
            var state = state();
            return state != null && state.lastRunAt() != null && state.lastRunAt().isAfter(since)
                    && state.lastOutcome() == PollState.Outcome.OK && !state.inFlight();
        });
    }

    @Test
    void aPollServedOverKafkaStartsOneProcessPerNewRow() {
        await().atMost(DEFAULT_TIMEOUT).pollInterval(Duration.ofMillis(200))
                .until(() -> state() != null && state().initialized());
        assertThat(processes()).as("initial: skip").isZero();
        assertThat(requests.getFirst()).isEqualTo("/rows?since=");
        assertThat(state().cursor()).isEqualTo("2026-12-01");

        rows.set("[{\"id\":\"R-1\",\"updated\":\"2026-12-01\"},{\"id\":\"R-2\",\"updated\":\"2026-12-02\"}]");
        pollAndWait(state().lastRunAt());
        awaitProcessCompleted("dist-poll-R-2");
        assertThat(requests).last().isEqualTo("/rows?since=2026-12-01");

        pollAndWait(state().lastRunAt());
        assertThat(requests).last().isEqualTo("/rows?since=2026-12-02");
        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(10)).until(() -> processes() == 1);
        assertThat(state().cursor()).isEqualTo("2026-12-02");
        assertThat(state().consecutiveFailures()).isZero();
    }
}
