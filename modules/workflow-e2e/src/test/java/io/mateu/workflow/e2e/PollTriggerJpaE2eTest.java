package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.DownstreamEventPublisher;
import io.mateu.workflow.application.out.TriggerPauseRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.InboundEventService;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.PollScenario;
import io.mateu.workflow.integration.polling.JdbcPollStateRepository;
import io.mateu.workflow.integration.polling.PollState;
import io.mateu.workflow.integration.polling.PollStateRepository;
import io.mateu.workflow.integration.polling.PollTriggers;
import io.mateu.workflow.integration.polling.PollingProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import javax.sql.DataSource;
import java.io.IOException;

import static io.mateu.workflow.e2e.support.TestWorker.succeed;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The polling trigger on the durable path: its cursor and the rows it has seen live in the engine's database
 * ({@code poll_trigger_state}, {@code poll_trigger_seen}), so a node that starts afresh — a restart, or another pod
 * — goes on where the last one stopped: a row seen before starts nothing, a new row starts exactly one process.
 */
@TestPropertySource(properties = {"workflow.poll.enabled=true", "workflow.schedulers.background=false"})
class PollTriggerJpaE2eTest extends AbstractJpaE2eTest {

    static final String WORKFLOW = "poll-new-bookings";
    static final String TRIGGER = "partner-rows";

    @Autowired WorkflowDefinitionRepository definitions;
    @Autowired UpdateStepExecutionUseCase updates;
    @Autowired PollTriggers polls;
    @Autowired PollStateRepository states;
    @Autowired DataSource dataSource;
    @Autowired TriggerPauseRepository pauses;
    @Autowired InboundEventService inbound;
    @Autowired DownstreamEventPublisher publisher;
    @Autowired PollingProperties properties;

    PollScenario sheet;

    @BeforeEach
    void setUp() throws IOException {
        // This suite runs without Flyway (Hibernate creates the engine's tables): apply the module's migration as a
        // DBA would. With Flyway on the classpath the module applies it itself (flyway_polling_history).
        var vendor = System.getProperty("e2e.database", "");
        var own = java.util.List.of("oracle", "mariadb").contains(vendor);
        var folder = own ? "db/vendor/" + vendor + "/polling/" : "db/migration/polling/";
        var migrations = new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                new org.springframework.core.io.ClassPathResource(folder + (own ? "V1__polling_baseline.sql" : "V1__poll_triggers.sql")),
                new org.springframework.core.io.ClassPathResource(folder + "V2__poll_refused_items.sql"));
        if (vendor.equals("oracle")) {
            migrations.setSeparator("/");
        }
        migrations.execute(dataSource);
        sheet = new PollScenario(definitions, updates);
        sheet.serve(worker, TRIGGER);
        worker.on("welcome", succeed());
    }

    @AfterEach
    void stop() {
        sheet.close();
    }

    private static void poll(PollTriggers node) {
        node.runNow(WORKFLOW, TRIGGER);
        node.runOnce();
    }

    private long processesOfTheWorkflow() {
        return processRepository.findAll().stream().filter(p -> WORKFLOW.equals(p.getWorkflowDefinitionId())).count();
    }

    @Test
    void aRestartedNodeGoesOnFromTheStoredCursorAndSeenRows() {
        assertThat(states).isInstanceOf(JdbcPollStateRepository.class);
        sheet.rows("[[\"PB-1\",\"Ana\",\"2026-12-01\"]]");
        poll(polls);
        sheet.rows("[[\"PB-1\",\"Ana\",\"2026-12-01\"],[\"PB-2\",\"Bo\",\"2026-12-02\"]]");
        poll(polls);
        awaitStatus("partner-booking-PB-2", ProcessStatus.COMPLETED);
        assertThat(processesOfTheWorkflow()).isEqualTo(1);

        // A node that starts afresh: nothing in memory, only what the database holds.
        var restarted = new PollTriggers(definitions, pauses, inbound, publisher,
                new JdbcPollStateRepository(new JdbcTemplate(dataSource)), properties, null);
        sheet.rows("[[\"PB-1\",\"Ana\",\"2026-12-01\"],[\"PB-2\",\"Bo\",\"2026-12-02\"],[\"PB-3\",\"Chen\",\"2026-12-03\"]]");
        poll(restarted);

        assertThat(sheet.requests).last().isEqualTo("/sheet/rows?since=2026-12-02");
        awaitStatus("partner-booking-PB-3", ProcessStatus.COMPLETED);
        poll(restarted);
        await().during(java.time.Duration.ofMillis(500)).atMost(TIMEOUT)
                .untilAsserted(() -> assertThat(processesOfTheWorkflow()).isEqualTo(2));

        var state = states.find(WORKFLOW, TRIGGER).orElseThrow();
        assertThat(state.lastOutcome()).isEqualTo(PollState.Outcome.OK);
        assertThat(state.cursor()).isEqualTo("2026-12-03");
        assertThat(new JdbcTemplate(dataSource).queryForObject(
                "SELECT COUNT(*) FROM poll_trigger_seen WHERE workflow_id = ?", Integer.class, WORKFLOW)).isEqualTo(3);
    }
}
