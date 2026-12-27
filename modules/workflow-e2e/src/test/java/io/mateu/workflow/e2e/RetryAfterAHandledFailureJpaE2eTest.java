package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.services.ProcessOperationsService.ProcessStateConflictException;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.Definitions;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.security.AuthorizationContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A group failed and the flow took its onError route: that failure is settled. When a later step fails, the operator
 * retries from it, or completes it by hand, as if the group had gone well. A failure nobody handled still stands in
 * the way.
 */
class RetryAfterAHandledFailureJpaE2eTest extends AbstractJpaE2eTest {

    static final AuthorizationContext BOB = new AuthorizationContext("bob", List.of(), List.of());
    @Autowired WorkflowDefinitionRepository definitions;
    @Autowired ProcessOperationsService operations;

    private void theInvoiceFailsAfterTheHotelWasHandled() {
        Definitions.deploy(definitions, """
                id: handled-then-failed
                name: the hotel fails and is handled, then the invoice fails
                version: 1
                groups:
                  - {id: g, name: G, onError: other-hotel}
                steps:
                  - {id: start, type: START, name: s}
                  - {id: hotel, type: ACTION, name: h, topic: w, retries: 0, preconditionStepId: start, group: g}
                  - {id: other-hotel, type: ACTION, name: o, topic: w}
                  - {id: join, type: JOIN, name: j, joinType: XOR, preconditionStepIds: [hotel, other-hotel]}
                  - {id: invoice, type: ACTION, name: i, topic: w, retries: 0, preconditionStepId: join}
                  - {id: end, type: END, name: e, preconditionStepId: invoice}
                """);
        worker.on("hotel", TestWorker.fail());
        worker.on("other-hotel", TestWorker.succeed());
        worker.on("invoice", TestWorker.fail());
        createProcess("handled-then-failed", "P");
        awaitStatus("P", ProcessStatus.ERROR);
        assertThat(step("P", "invoice").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        assertThat(step("P", "hotel").getStatus()).isEqualTo(StepExecutionStatus.ERROR);
        worker.on("invoice", TestWorker.succeed());
    }

    @Test
    void theLaterStepIsRetried() {
        theInvoiceFailsAfterTheHotelWasHandled();
        operations.retryFromStep(process("P").getId(), "invoice", "again", BOB);
        awaitStatus("P", ProcessStatus.COMPLETED);
        assertThat(worker.invocationsOf("hotel")).as("the group is not run again").isEqualTo(1);
        assertThat(worker.invocationsOf("other-hotel")).isEqualTo(1);
    }

    @Test
    void theLaterStepIsCompletedByHand() {
        theInvoiceFailsAfterTheHotelWasHandled();
        operations.completeStep(process("P").getId(), step("P", "invoice").getId(), List.of(), "invoiced by hand", BOB);
        awaitStatus("P", ProcessStatus.COMPLETED);
    }

    @Test
    void aFailureNobodyHandledStillStandsInTheWay() {
        Definitions.deploy(definitions, """
                id: two-failures
                name: two branches fail
                version: 1
                steps:
                  - {id: start, type: START, name: s}
                  - {id: fork, type: FORK, name: f, preconditionStepId: start}
                  - {id: a, type: ACTION, name: a, topic: w, retries: 0, preconditionStepId: fork}
                  - {id: b, type: ACTION, name: b, topic: w, retries: 0, preconditionStepId: fork}
                  - {id: join, type: JOIN, name: j, preconditionStepIds: [a, b]}
                  - {id: end, type: END, name: e, preconditionStepId: join}
                """);
        var answers = new java.util.concurrent.ConcurrentHashMap<String, TestWorker.WorkerCallback>();
        worker.on("a", (request, callback, n) -> answers.put("a", callback));
        worker.on("b", (request, callback, n) -> answers.put("b", callback));
        createProcess("two-failures", "Q");
        org.awaitility.Awaitility.await().atMost(TIMEOUT).until(() -> answers.size() == 2);
        answers.get("a").fail("no");
        answers.get("b").fail("no");
        awaitStatus("Q", ProcessStatus.ERROR);
        org.awaitility.Awaitility.await().atMost(TIMEOUT).until(() -> step("Q", "a").getStatus() == StepExecutionStatus.ERROR
                && step("Q", "b").getStatus() == StepExecutionStatus.ERROR);

        assertThatThrownBy(() -> operations.retryFromStep(process("Q").getId(), "a", "again", BOB))
                .isInstanceOf(ProcessStateConflictException.class);
        assertThat(worker.invocationsOf("a")).isEqualTo(1);
    }
}
