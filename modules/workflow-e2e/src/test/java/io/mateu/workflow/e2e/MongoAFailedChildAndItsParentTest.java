package io.mateu.workflow.e2e;

import io.mateu.workflow.e2e.support.MongoNodes;
import io.mateu.workflow.e2e.support.AFailedChildAndItsParent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.context.ConfigurableApplicationContext;

/** {@link AFailedChildAndItsParent} on MongoDB. */
class MongoAFailedChildAndItsParentTest implements AFailedChildAndItsParent {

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
