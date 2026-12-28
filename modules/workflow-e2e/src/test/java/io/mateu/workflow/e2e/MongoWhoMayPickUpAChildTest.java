package io.mateu.workflow.e2e;

import io.mateu.workflow.e2e.support.MongoNodes;
import io.mateu.workflow.e2e.support.WhoMayPickUpAChild;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.context.ConfigurableApplicationContext;

/** {@link WhoMayPickUpAChild} on MongoDB. */
class MongoWhoMayPickUpAChildTest implements WhoMayPickUpAChild {

    private ConfigurableApplicationContext node;

    @BeforeEach
    void up() {
        node = MongoNodes.node("a", MongoNodes.freshDatabase(), null,
                java.util.Arrays.stream(SWITCHES).map(s -> "--" + s).toArray(String[]::new));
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
