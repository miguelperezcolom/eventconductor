package io.mateu.workflow.e2e;

import io.mateu.workflow.application.deployment.DefinitionDeploymentService;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.security.AuthorizationContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Namespace isolation + WAIT_FOR_MESSAGE with a buffer. guides/namespaces: a wait the sender may not reach stays
 * waiting "exactly as if the message had matched nothing (… or kept for a wait with a buffer)".
 */
@TestPropertySource(properties = "workflow.security.namespaces.enabled=true")
class BufferedMessageNamespaceE2eTest extends AbstractE2eTest {

    static final AuthorizationContext EVE = new AuthorizationContext("eve", List.of(), List.of("namespace:sales"));
    static final AuthorizationContext BOB = new AuthorizationContext("bob", List.of(), List.of("namespace:billing"));

    @Autowired DefinitionDeploymentService deployments;
    @Autowired ProcessOperationsService operations;
    final String key = "order-" + UUID.randomUUID();

    @BeforeEach
    void theSameWaitInTwoNamespaces() {
        for (var namespace : List.of("billing", "sales")) {
            deployments.deploy("buffered-ns-" + namespace, """
                    id: buffered-ns-%s
                    name: Waits in %s
                    namespace: %s
                    steps:
                      - { id: start, type: START, name: Start }
                      - { id: wait, type: WAIT_FOR_MESSAGE, name: Wait, messageName: buffered-ns-paid, correlationExpression: orderId, buffer: PT1H, preconditionStepId: start }
                      - { id: end, type: END, name: End, preconditionStepId: wait }
                    """.formatted(namespace, namespace, namespace), "test");
        }
    }

    private void send(AuthorizationContext sender) {
        processUpstreamEventUseCase.handle(new ProcessUpstreamEventCommand(
                new MessageReceived("buffered-ns-paid", key, List.of(new Variable("paidBy", sender.subject()))).withSender(sender)));
    }

    private String start(String namespace, AuthorizationContext caller) {
        return operations.start("buffered-ns-" + namespace, namespace + "-" + key,
                List.of(new io.mateu.workflow.domain.aggregates.Variable("orderId", key)), caller, null).process().getId();
    }

    private ProcessStatus status(String id) {
        return processRepository.findById(id).orElseThrow().getStatus();
    }

    @Test
    void controlAKeptMessageOfAGrantedSenderIsTaken() {
        send(BOB);
        assertThat(status(start("billing", BOB))).isEqualTo(ProcessStatus.COMPLETED);
    }

    @Test
    void controlAKeptMessageOfAStrangerIsNotTaken() {
        send(EVE);
        assertThat(status(start("billing", BOB))).isEqualTo(ProcessStatus.RUNNING);
    }

    @Test
    void aStrangersKeptMessageDoesNotHideTheOneTheWaitMayTake() {
        send(BOB);
        send(EVE);
        assertThat(status(start("billing", BOB))).isEqualTo(ProcessStatus.COMPLETED);
    }

    @Test
    void aMessageIsKeptForTheSendersOwnWaitThoughAnotherNamespaceIsWaitingForTheSameKey() {
        var billing = start("billing", BOB);
        send(EVE);
        assertThat(status(billing)).isEqualTo(ProcessStatus.RUNNING);
        assertThat(status(start("sales", EVE))).isEqualTo(ProcessStatus.COMPLETED);
    }
}
