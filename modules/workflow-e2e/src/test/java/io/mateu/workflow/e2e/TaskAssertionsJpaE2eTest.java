package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.signing.SigningKeys;
import io.mateu.workflow.security.signing.TaskAssertionVerifier;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Engine-signed tasks on JPA (design/security-context.md, phase 3): every task the engine dispatches carries an
 * assertion its worker verifies against the engine's keys; a forged or altered one does not verify.
 */
class TaskAssertionsJpaE2eTest extends AbstractJpaE2eTest {

    @Autowired SigningKeys engineKeys;

    @Test
    void everyDispatchedTaskIsSignedForItsWorkerAndATamperedCopyIsRefused() {
        worker.on("child-work", TestWorker.succeed());
        processUpstreamEventUseCase.handle(new ProcessUpstreamEventCommand(new ProcessCreationRequested("child-flow",
                "assert-1", List.of(new Variable("amount", "42")), null,
                new AuthorizationContext("ana", List.of(), List.of("agent"), Map.of()))));
        awaitStatus("assert-1", ProcessStatus.COMPLETED);

        var verifier = new TaskAssertionVerifier(TaskAssertionVerifier.Mode.ENFORCE, engineKeys::publicJwks,
                "eventconductor", List.of(), null, null);
        var task = worker.received().stream().filter(t -> process("assert-1").getId().equals(t.processId()))
                .findFirst().orElseThrow();
        assertThat(task.assertion()).isNotBlank();
        assertThat(verifier.verify(task).valid()).isTrue();

        var richer = new io.mateu.workflow.dtos.events.integration.TaskExecutionRequested(task.taskExecutionId(),
                task.processId(), task.workflowDefinitionId(), task.stepId(), task.taskId(),
                List.of(new Variable("amount", "42000")), task.attempt()).withInitiator(task.initiator())
                .withAssertion(task.assertion());
        assertThat(verifier.verify(richer).reason()).startsWith("digest mismatch");
        var forged = task.withAssertion(io.mateu.workflow.security.signing.TaskAssertion.sign(SigningKeys.generated(),
                "eventconductor", null, task, java.time.Duration.ofMinutes(5)));
        assertThat(verifier.verify(forged).reason()).isEqualTo("bad signature");
    }
}
