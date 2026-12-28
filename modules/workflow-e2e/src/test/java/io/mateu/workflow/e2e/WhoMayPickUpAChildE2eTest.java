package io.mateu.workflow.e2e;

import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.WhoMayPickUpAChild;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;

/** {@link WhoMayPickUpAChild} in memory. */
@org.springframework.test.annotation.DirtiesContext(classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
@org.springframework.test.context.TestPropertySource(properties = {"workflow.security.namespaces.enabled=true",
        "workflow.security.flow-authorization.enabled=true"})
class WhoMayPickUpAChildE2eTest extends AbstractE2eTest implements WhoMayPickUpAChild {

    @Autowired ConfigurableApplicationContext node;

    @Override
    public ConfigurableApplicationContext node() {
        return node;
    }
}
