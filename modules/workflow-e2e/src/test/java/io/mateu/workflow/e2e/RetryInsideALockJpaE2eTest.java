package io.mateu.workflow.e2e;

import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.RetryInsideALock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;

/** {@link RetryInsideALock} on a SQL database. */
class RetryInsideALockJpaE2eTest extends AbstractJpaE2eTest implements RetryInsideALock {

    @Autowired ConfigurableApplicationContext node;

    @Override
    public ConfigurableApplicationContext node() {
        return node;
    }
}
