package io.mateu.workflow.e2e;

import io.mateu.workflow.e2e.support.JpaNodes;
import io.mateu.workflow.e2e.support.StopScenario;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.List;

/** {@link StopScenario} on a SQL database: the task runs on the outbox relay's thread. */
class StoppedNodeJpaE2eTest extends StopScenario {

    private final List<String> database = JpaNodes.freshDatabase();

    @Override
    protected ConfigurableApplicationContext up(String... properties) {
        return JpaNodes.node(database, properties);
    }

    @Override
    protected String stepAfterTheWait() {
        return "after";
    }
}
