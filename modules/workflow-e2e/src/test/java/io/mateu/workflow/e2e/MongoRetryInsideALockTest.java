package io.mateu.workflow.e2e;

import io.mateu.workflow.e2e.support.MongoNodes;
import io.mateu.workflow.e2e.support.RetryInsideALock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.context.ConfigurableApplicationContext;

/** {@link RetryInsideALock} on MongoDB, where no transaction holds the LOCK step, the lock and the process together. */
class MongoRetryInsideALockTest implements RetryInsideALock {

    private ConfigurableApplicationContext node;

    @BeforeEach
    void up() {
        node = MongoNodes.node("a", MongoNodes.freshDatabase(), null);
    }

    @AfterEach
    void down() {
        node.close();
    }

    @Override
    public ConfigurableApplicationContext node() {
        return node;
    }
}
