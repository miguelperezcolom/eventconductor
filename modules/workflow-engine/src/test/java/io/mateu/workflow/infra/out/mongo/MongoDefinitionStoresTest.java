package io.mateu.workflow.infra.out.mongo;

import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import io.mateu.workflow.application.services.TaskReferenceResolver;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.domain.aggregates.WorkflowStatus;
import io.mateu.workflow.tasks.TaskContract;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Definitions and task contracts saved through the engine survive a restart in Mongo mode. */
@Execution(ExecutionMode.CONCURRENT)
@ResourceLock("db-mongo")
class MongoDefinitionStoresTest {

    @Test
    void aDeployedDefinitionIsThereAfterARestartAndADeletedOneIsNot() {
        var mongo = MongoTestDatabase.fresh();
        var contracts = new MongoTaskContractRepository(mongo);
        contracts.restoreKept();
        var definitions = new MongoWorkflowDefinitionRepository(new TaskReferenceResolver(contracts), null, null, mongo);
        definitions.restoreKept();
        var steps = List.of(new Step("start", null, StepType.START, "Start", null, null, null,
                null, null, false, null, null, null, null, null, 0, null, null,
                null, null, 0, 0, false, null, null, 0, null, List.of(), List.of()));
        var deployed = new WorkflowDefinition("deployed-1", "Deployed", 3, "via the API", false, 0, false, null, 0, steps);
        definitions.save(deployed);
        definitions.save(new WorkflowDefinition("gone-1", "Gone", 1, null, false, 0, false, null, 0, steps));
        // Deployed, then taken out of service by an operator.
        definitions.save(new WorkflowDefinition("retired-1", "Retired", 1, null, false, 0, false, null, 0, steps)
                .withRuntimeStatus(WorkflowStatus.DISABLED));
        definitions.deleteAllById(List.of("gone-1"));
        contracts.save(new TaskContract("charge", 2, "payments", "charge", "Charges a card", null, null, null));

        // A new node, or the same after a restart.
        var contractsAgain = new MongoTaskContractRepository(mongo);
        contractsAgain.restoreKept();
        var again = new MongoWorkflowDefinitionRepository(new TaskReferenceResolver(contractsAgain), null, null, mongo);
        again.restoreKept();
        assertThat(again.findById("deployed-1")).hasValueSatisfying(d -> {
            assertThat(d.version()).isEqualTo(3);
            assertThat(d.description()).isEqualTo("via the API");
        });
        assertThat(again.findById("deployed-1").orElseThrow().steps())
                .as("stored as every store keeps them: naming their definition")
                .extracting(Step::workflowDefinitionId).containsOnly("deployed-1");
        assertThat(again.findById("retired-1")).hasValueSatisfying(d -> assertThat(d.disabled()).isTrue());
        assertThat(again.findById("gone-1")).isEmpty();
        assertThat(contractsAgain.find("charge", 2)).hasValueSatisfying(c -> assertThat(c.topic()).isEqualTo("charge"));
        assertThat(contractsAgain.findLatest("charge")).isPresent();
    }

    /** Each node read the definitions as it started: what another one deployed or disabled went unseen until a restart. */
    @Test
    void whatAnotherNodeDeploysChangesOrDeletesIsSeenWithoutARestart() throws Exception {
        var mongo = MongoTestDatabase.fresh();
        var contracts = new MongoTaskContractRepository(mongo);
        contracts.restoreKept();
        var here = new MongoWorkflowDefinitionRepository(new TaskReferenceResolver(contracts), null, null, mongo);
        here.restoreKept();
        var otherContracts = new MongoTaskContractRepository(mongo);
        otherContracts.restoreKept();
        var there = new MongoWorkflowDefinitionRepository(new TaskReferenceResolver(otherContracts), null, null, mongo);
        there.restoreKept();
        var steps = List.of(new Step("start", null, StepType.START, "Start", null, null, null,
                null, null, false, null, null, null, null, null, 0, null, null,
                null, null, 0, 0, false, null, null, 0, null, List.of(), List.of()));

        there.save(new WorkflowDefinition("shared-1", "Shared", 1, null, false, 0, false, null, 0, steps));
        otherContracts.save(new TaskContract("shared-task", 1, "payments", "charge", "Charges a card", null, null, null));
        Thread.sleep(MongoWorkflowDefinitionRepository.REFRESH_MS + 100);
        assertThat(here.findById("shared-1")).isPresent();
        assertThat(contracts.findLatest("shared-task")).isPresent();

        // Same version: what an operator decided at the other node.
        there.save(there.findById("shared-1").orElseThrow().withDisabled(true));
        Thread.sleep(MongoWorkflowDefinitionRepository.REFRESH_MS + 100);
        assertThat(here.findAll()).filteredOn(d -> d.id().equals("shared-1")).singleElement()
                .satisfies(d -> assertThat(d.disabled()).isTrue());

        there.deleteAllById(List.of("shared-1"));
        Thread.sleep(MongoWorkflowDefinitionRepository.REFRESH_MS + 100);
        assertThat(here.findById("shared-1")).isEmpty();
    }
}
