package io.mateu.workflow.e2e;

import io.mateu.workflow.e2e.support.MongoNodes;
import io.mateu.workflow.e2e.support.StopScenario;
import org.junit.jupiter.api.AfterEach;
import org.springframework.context.ConfigurableApplicationContext;

/** {@link StopScenario} on MongoDB: the task that follows a timer runs on the deadline scan's thread. */
class StoppedNodeMongoTest extends StopScenario {

    private final String database = MongoNodes.freshDatabase();
    private int nodes;

    @Override
    protected ConfigurableApplicationContext up(String... properties) {
        return MongoNodes.node("n" + nodes++, database, null, properties);
    }

    @Override
    protected String stepAfterTheWait() {
        return "after";
    }

    @AfterEach
    void drop() {
        MongoNodes.database(database).drop();
    }
}
