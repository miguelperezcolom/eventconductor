package io.mateu.workflow.e2e;

import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.AFailedChildAndItsParent;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ConfigurableApplicationContext;

/** {@link AFailedChildAndItsParent} on a SQL database. */
class AFailedChildAndItsParentJpaE2eTest extends AbstractJpaE2eTest implements AFailedChildAndItsParent {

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
