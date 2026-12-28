package io.mateu.workflowdist;

import io.mateu.workflow.application.out.CronScheduleRepository;
import io.mateu.workflow.domain.aggregates.CronFileSchedule;
import io.mateu.workflow.domain.aggregates.CronSchedule;
import io.mateu.workflowdist.support.ShardedFleet;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DIST-46: {@code overlap: skip} holds across shards. Each shard scans the schedules, the process an occurrence
 * starts may be on the other one, and it runs for longer than {@code creation-grace}: no other starts meanwhile.
 */
class Dist46ShardedCronOverlapTest {

    @Test
    void anOccurrenceIsSkippedWhileTheLastProcessRunsOnAnotherShard() throws Exception {
        try (var fleet = new ShardedFleet("cron", true)) {
            var settings = Map.of("workflow.cron-enabled", "true", "workflow.flow-control.creation-grace", "PT8S");
            fleet.start(0, "a", settings);
            fleet.start(1, "b", settings);
            var ids = List.of("sharded-cron-0", "sharded-cron-1", "sharded-cron-2", "sharded-cron-3", "sharded-cron-4");
            for (var id : ids) {
                for (var pod : fleet.pods.values()) {
                    pod.getBean(CronScheduleRepository.class).replace(id, List.of(new CronFileSchedule(id, 0,
                            "sharded-wait", new CronSchedule(id, "*/15 * * * * *", "UTC", null, null, null, "skip"))));
                }
            }
            Thread.sleep(80_000);
            for (var id : ids) {
                assertThat(fleet.count(0, "select count(*) from process_entity where business_key like ?", "%" + id + "-%")
                        + fleet.count(1, "select count(*) from process_entity where business_key like ?", "%" + id + "-%"))
                        .as("processes alive of schedule %s", id).isEqualTo(1);
            }
        }
    }
}
