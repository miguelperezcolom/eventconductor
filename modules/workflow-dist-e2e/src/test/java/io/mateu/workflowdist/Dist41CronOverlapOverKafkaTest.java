package io.mateu.workflowdist;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.application.out.CronScheduleRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.CronFileSchedule;
import io.mateu.workflow.domain.aggregates.CronSchedule;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflowdist.support.AbstractDistTest;
import io.mateu.workflowdist.support.DistInfra;
import io.mateu.workflowdist.support.WorkerStub;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.Duration;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * {@code overlap: skip} in Kafka mode: "an occurrence is skipped while the process this schedule started last has not
 * finished" (guides/starting-a-process). The worker never answers, so there must only ever be one process.
 */
class Dist41CronOverlapOverKafkaTest extends AbstractDistTest {

    private final String id = "cron-overlap-" + UUID.randomUUID().toString().substring(0, 8);
    private ConfigurableApplicationContext pod;

    private void startPod() {
        DistInfra.ensureWorkerStarted();
        pod = DistInfra.startOrchestrator(Map.of("workflow.cron-enabled", "true"));
    }

    @AfterEach
    void stopPod() {
        pod.getBean(CronScheduleRepository.class).replace(id, List.of());
        pod.close();
    }

    private void schedule(String cron, String misfire) throws Exception {
        WorkerStub.on(id, "work", WorkerStub::silent);
        var definition = new YAMLMapper().readValue("""
                id: %1$s
                name: %1$s
                version: 1
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: work, type: ACTION, name: Work, topic: work, preconditionStepId: start }
                  - { id: end, type: END, name: End, preconditionStepId: work }
                """.formatted(id), WorkflowDefinition.class);
        definition = definition.withSteps(definition.steps().stream().map(s -> s.withWorkflowDefinitionId(id)).toList());
        definition.checkInvariants();
        pod.getBean(WorkflowDefinitionRepository.class).save(definition);
        pod.getBean(CronScheduleRepository.class).replace(id, List.of(new CronFileSchedule(id, 0, id,
                new CronSchedule(id + "-s", cron, "UTC", null, misfire, null, "skip"))));
    }

    private List<String> started() {
        return DistInfra.jdbc().queryForList("SELECT business_key FROM process_entity WHERE workflow_definition_id = ?"
                + " AND status = 'RUNNING' ORDER BY business_key", String.class, id);
    }

    @Test
    void controlOneOccurrencePerScan() throws Exception {
        startPod();
        schedule("*/20 * * * * *", null);
        await().atMost(Duration.ofSeconds(60)).until(() -> !started().isEmpty());
        Thread.sleep(45_000);
        assertThat(started()).hasSize(1);
    }

    @Test
    void severalOccurrencesInOneScan() throws Exception {
        startPod();
        schedule("*/2 * * * * *", null);
        await().atMost(Duration.ofSeconds(60)).until(() -> !started().isEmpty());
        Thread.sleep(5_000);
        assertThat(started()).hasSize(1);
    }

    @Test
    void anHourlyScheduleCatchingUpAfterThreeHoursDown() throws Exception {
        startPod();
        schedule("0 0 * * * *", "fireAll");
        await().atMost(Duration.ofSeconds(60)).until(() -> DistInfra.jdbc().queryForObject(
                "SELECT count(*) FROM cron_state WHERE tracking_key LIKE ?", Integer.class, "%" + id + "%") == 1);
        pod.close();
        // The three hours nobody scanned: what the pod left written, three hours older.
        var last = ZonedDateTime.parse(DistInfra.jdbc().queryForObject(
                "SELECT last_fire FROM cron_state WHERE tracking_key LIKE ?", String.class, "%" + id + "%"));
        DistInfra.jdbc().update("UPDATE cron_state SET last_fire = ? WHERE tracking_key LIKE ?",
                last.minusHours(3).toString(), "%" + id + "%");
        startPod();
        await().atMost(Duration.ofSeconds(90)).until(() -> !started().isEmpty());
        Thread.sleep(5_000);
        assertThat(started()).hasSize(1);
    }
}
