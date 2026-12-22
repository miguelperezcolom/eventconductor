package io.mateu.workflow.e2e;

import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.CronCatchUpScenario;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.TestPropertySource;

/**
 * The same in memory mode (state lives in the node, so only the catch-up while it runs and the overlap are
 * shown) and, with {@code -De2e.persistence=mongo}, in Mongo mode, where the state is in {@code ec_cron_state}.
 */
@TestPropertySource(properties = {"workflow.cron-enabled=true", "workflow.schedulers.background=false"})
class CronCatchUpE2eTest extends AbstractE2eTest {

    @Autowired ApplicationContext context;

    @Test
    void missedOccurrencesAreCaughtUpOnceAndAnUnfinishedRunSkipsTheNext() {
        new CronCatchUpScenario(context,
                "mongo".equals(context.getEnvironment().getProperty("workflow.persistence"))).run();
    }
}
