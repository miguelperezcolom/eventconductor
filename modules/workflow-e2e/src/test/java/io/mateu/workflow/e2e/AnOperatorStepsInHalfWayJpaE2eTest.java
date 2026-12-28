package io.mateu.workflow.e2e;

import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.AnOperatorStepsInHalfWay;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;

/** {@link AnOperatorStepsInHalfWay} on a SQL database. */
class AnOperatorStepsInHalfWayJpaE2eTest extends AbstractJpaE2eTest implements AnOperatorStepsInHalfWay {

    @Autowired ConfigurableApplicationContext node;

    @Override
    public ConfigurableApplicationContext node() {
        return node;
    }
}
