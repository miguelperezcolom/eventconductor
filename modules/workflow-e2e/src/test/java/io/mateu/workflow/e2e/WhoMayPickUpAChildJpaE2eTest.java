package io.mateu.workflow.e2e;

import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.WhoMayPickUpAChild;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;

/** {@link WhoMayPickUpAChild} on a SQL database. */
@org.springframework.test.context.TestPropertySource(properties = {"workflow.security.namespaces.enabled=true",
        "workflow.security.flow-authorization.enabled=true"})
class WhoMayPickUpAChildJpaE2eTest extends AbstractJpaE2eTest implements WhoMayPickUpAChild {

    @Autowired ConfigurableApplicationContext node;

    @Override
    public ConfigurableApplicationContext node() {
        return node;
    }

    @Override
    public java.util.List<String> setAside() {
        return outboxMessages().stream().filter(m -> "Error".equals(String.valueOf(m.getStatus())))
                .map(m -> m.getMessageType() + " " + m.getPayload()).toList();
    }
}
