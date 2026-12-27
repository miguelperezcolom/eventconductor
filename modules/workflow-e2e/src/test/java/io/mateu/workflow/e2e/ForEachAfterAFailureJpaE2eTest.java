package io.mateu.workflow.e2e;

import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.ForEachAfterAFailure;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;

/** {@link ForEachAfterAFailure} on a SQL database. */
class ForEachAfterAFailureJpaE2eTest extends AbstractJpaE2eTest implements ForEachAfterAFailure {

    @Autowired ConfigurableApplicationContext node;

    @Override
    public ConfigurableApplicationContext node() {
        return node;
    }
}
