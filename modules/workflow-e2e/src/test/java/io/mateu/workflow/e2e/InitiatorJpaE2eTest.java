package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.ProcessListingFilter;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.Initiator;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Who a process runs for (design/security-context.md), in the embedded engine on JPA (real outbox): captured from the
 * caller with only the allowed claims, inherited by the sub-process, handed to every task, and the person who
 * did a step recorded on it.
 */
@TestPropertySource(properties = "workflow.security.context.claims=tenant")
class InitiatorJpaE2eTest extends AbstractJpaE2eTest {

    @org.springframework.beans.factory.annotation.Autowired
    io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase updateStepExecutionUseCase;

    static final AuthorizationContext ANA = new AuthorizationContext("ana", List.of("orders:write"),
            List.of("agent"), Map.of("tenant", "acme", "email", "ana@example.com"));

    private void startAs(AuthorizationContext caller, String definition, String businessKey) {
        processUpstreamEventUseCase.handle(new ProcessUpstreamEventCommand(
                new ProcessCreationRequested(definition, businessKey, List.of(), null, caller)));
    }

    @Test
    void theCallerIsKeptWithTheAllowedClaimsAndEveryTaskCarriesIt() {
        worker.on("child-work", TestWorker.succeed());

        startAs(ANA, "parent-flow", "init-1");
        awaitStatus("init-1", ProcessStatus.COMPLETED);

        var parent = process("init-1");
        assertThat(parent.getStatus()).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(parent.getInitiatingActor()).isEqualTo("ana");
        assertThat(parent.getInitiator()).isEqualTo(new Initiator(Initiator.USER, "ana", List.of("agent"),
                List.of("orders:write"), Map.of("tenant", "acme")));
        // The child the PROCESS step started runs for the same person, and so does its task.
        var child = processRepository.findAll().stream()
                .filter(p -> "child-flow".equals(p.getWorkflowDefinitionId())
                        && p.getParentStepExecutionId() != null
                        && step("init-1", "spawn-child").getId().equals(p.getParentStepExecutionId()))
                .findFirst().orElseThrow();
        assertThat(child.getInitiator()).isEqualTo(parent.getInitiator());
        assertThat(worker.received()).filteredOn(task -> child.getId().equals(task.processId()))
                .singleElement().satisfies(task -> assertThat(task.initiator()).isEqualTo(parent.getInitiator()));
    }

    @Test
    void theEngineStartsAsTheSystemAndAnUnidentifiedCallerStartsAsNobody() {
        worker.on("child-work", TestWorker.succeed());

        startAs(AuthorizationContext.SYSTEM, "child-flow", "init-system");
        createProcess("child-flow", "init-nobody");
        awaitStatus("init-system", ProcessStatus.COMPLETED);
        awaitStatus("init-nobody", ProcessStatus.COMPLETED);

        assertThat(process("init-system").getInitiator()).isEqualTo(Initiator.SYSTEM);
        assertThat(process("init-nobody").getInitiator()).isNull();
        assertThat(worker.received()).filteredOn(task -> process("init-nobody").getId().equals(task.processId()))
                .singleElement().satisfies(task -> assertThat(task.initiator()).isNull());
    }

    @Test
    void theListingFiltersByWhoStartedIt() {
        worker.on("child-work", TestWorker.succeed());
        startAs(ANA, "child-flow", "init-ana");
        startAs(new AuthorizationContext("bob", List.of(), List.of()), "child-flow", "init-bob");
        awaitStatus("init-ana", ProcessStatus.COMPLETED);
        awaitStatus("init-bob", ProcessStatus.COMPLETED);

        var page = processRepository.searchSummaries(
                ProcessListingFilter.of(null, false).withStartedBy("ana"), 0, 100);

        assertThat(page.content()).extracting(s -> s.businessKey()).contains("init-ana").doesNotContain("init-bob");
    }

    @Test
    void thePersonWhoDidAStepIsRecordedOnIt() {
        worker.on("child-work", TestWorker.deferForever());
        startAs(ANA, "child-flow", "init-actor");
        org.awaitility.Awaitility.await().atMost(TIMEOUT).until(() -> worker.invocationsOf("child-work") >= 1);
        var work = step("init-actor", "child-work");

        updateStepExecutionUseCase.handle(new UpdateStepExecutionCommand(work.getId(), List.of(), "",
                StepExecutionStatus.COMPLETED, false, null, null, false, null, null, "user:bob"));

        awaitStatus("init-actor", ProcessStatus.COMPLETED);
        assertThat(step("init-actor", "child-work").getActor()).isEqualTo("user:bob");
    }
}
