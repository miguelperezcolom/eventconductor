package io.mateu.workflow.e2e;

import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.ForEachAfterAFailure;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;

/** {@link ForEachAfterAFailure} in memory. */
@org.springframework.test.annotation.DirtiesContext(classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class ForEachAfterAFailureE2eTest extends AbstractE2eTest implements ForEachAfterAFailure {

    @Autowired ConfigurableApplicationContext node;

    @Override
    public ConfigurableApplicationContext node() {
        return node;
    }
}
