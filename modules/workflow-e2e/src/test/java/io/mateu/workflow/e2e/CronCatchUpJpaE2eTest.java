package io.mateu.workflow.e2e;

import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.CronCatchUpScenario;
import io.mateu.workflow.infra.in.scheduler.CronStartScheduler;
import io.mateu.workflow.infra.out.persistence.CronStateEntityRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/** Cron state in {@code cron_state}: a restart goes on from the occurrence fired last (E2E-CRON-07). */
@TestPropertySource(properties = {"workflow.cron-enabled=true", "workflow.schedulers.background=false"})
class CronCatchUpJpaE2eTest extends AbstractJpaE2eTest {

    @Autowired ApplicationContext context;
    @Autowired CronStateEntityRepository cronState;
    @Autowired CronStartScheduler cron;

    @Test
    void missedOccurrencesAreCaughtUpOnceAndAnUnfinishedRunSkipsTheNext() {
        new CronCatchUpScenario(context, true).run();
        assertThat(cronState.findAll()).anySatisfy(row -> {
            assertThat(row.getTrackingKey()).contains("cron-catch-up-hourly");
            assertThat(row.getLastFire()).startsWith("2031-03-04T13:00Z");
            assertThat(row.getLastBusinessKey()).isEqualTo("cron-catch-up-cron-cron-catch-up-hourly-2031-03-04T12:00:00Z");
        });

        // Gone from the schedules, gone from the state at the next scan.
        cron.runOnce();
        assertThat(cronState.findAll()).noneMatch(row -> row.getTrackingKey().contains("cron-catch-up-hourly"));
    }
}
