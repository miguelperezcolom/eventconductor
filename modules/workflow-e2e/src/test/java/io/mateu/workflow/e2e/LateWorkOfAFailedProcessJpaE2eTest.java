package io.mateu.workflow.e2e;

import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.LateWorkOfAFailedProcess;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;

/** {@link LateWorkOfAFailedProcess} on a SQL database. */
class LateWorkOfAFailedProcessJpaE2eTest extends AbstractJpaE2eTest implements LateWorkOfAFailedProcess {

    @Autowired ConfigurableApplicationContext node;

    @Override
    public ConfigurableApplicationContext node() {
        return node;
    }
}
