package io.mateu.workflow.infra.out.classpath;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.application.services.TaskReferenceResolver;
import io.mateu.workflow.application.services.WorkflowDefinitionValidator.WorkflowDefinitionValidationException;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Memory mode (the default, and what the workflow-test kit runs on) refuses what JPA refuses and stores what
 * JPA stores. Its {@code save} used to check only the encryption keys and the agents, so a definition with a
 * precondition cycle, two STARTs or a duplicated step id was stored and run, and its steps were stored without
 * their definition's id — a dispatched task then named no workflow and no topic.
 */
class ClasspathWorkflowDefinitionRepositoryValidationTest {

    private static final YAMLMapper YAML = new YAMLMapper();

    private final ClasspathWorkflowDefinitionRepository repository = new ClasspathWorkflowDefinitionRepository(
            new TaskReferenceResolver(new ClasspathTaskContractRepository()));

    private static WorkflowDefinition parse(String id, String steps) throws Exception {
        return YAML.readValue("id: " + id + "\nname: " + id + "\nsteps:\n" + steps, WorkflowDefinition.class);
    }

    private static final String START = "  - { id: start, type: START, name: Start }\n";

    private void refuses(String id, String steps, Class<? extends RuntimeException> with, String message) throws Exception {
        var definition = parse(id, steps);
        assertThatThrownBy(() -> repository.save(definition)).as(id).isInstanceOf(with).hasMessageContaining(message);
        assertThat(repository.findById(id)).as(id + " is not stored").isEmpty();
    }

    @Test
    void aDefinitionThatBreaksAnInvariantIsNotStored() throws Exception {
        refuses("cycle", START
                + "  - { id: a, type: ACTION, name: A, topic: t, preconditionStepIds: [start, c] }\n"
                + "  - { id: b, type: ACTION, name: B, topic: t, preconditionStepId: a }\n"
                + "  - { id: c, type: ACTION, name: C, topic: t, preconditionStepId: b }\n",
                IllegalStateException.class, "cycle");
        refuses("twice", START
                + "  - { id: a, type: ACTION, name: A, topic: t, preconditionStepId: start }\n"
                + "  - { id: a, type: ACTION, name: A again, topic: t, preconditionStepId: start }\n",
                IllegalStateException.class, "Duplicate step id 'a'");
        refuses("two-starts", START + "  - { id: start2, type: START, name: Start 2 }\n",
                IllegalStateException.class, "at most one START");
        refuses("no-way-in", "  - { id: a, type: ACTION, name: A, topic: t }\n",
                IllegalStateException.class, "nothing would ever start it");
        refuses("ghost", START + "  - { id: a, type: ACTION, name: A, topic: t, preconditionStepId: nowhere }\n",
                IllegalStateException.class, "unknown precondition step 'nowhere'");
        refuses("each-and-again", START
                + "  - { id: a, type: ACTION, name: A, topic: t, preconditionStepId: start,\n"
                + "      forEach: { items: xs, output: out }, repeat: { until: \"iteration >= 3\", maxIterations: 5 } }\n",
                IllegalStateException.class, "forEach");
        refuses("no-wait", START + "  - { id: wait, type: TIMER, name: Wait, duration: 0, preconditionStepId: start }\n",
                IllegalStateException.class, "must define a duration");
    }

    @Test
    void aValidDefinitionIsStoredWithItsStepsNamingIt() throws Exception {
        repository.save(parse("plain", START
                + "  - { id: work, type: ACTION, name: Work, topic: plain-work, preconditionStepId: start }\n"
                + "  - { id: done, type: END, name: Done, preconditionStepId: work }\n"));

        assertThat(repository.findById("plain")).hasValueSatisfying(stored ->
                assertThat(stored.steps()).extracting(Step::workflowDefinitionId).containsOnly("plain"));
    }

    @Test
    void anInvalidCronExpressionIsRefusedAsItIsOnJpa() throws Exception {
        var definition = YAML.readValue("id: nightly\nname: Nightly\ncronExpression: every night\nsteps:\n" + START,
                WorkflowDefinition.class);
        assertThatThrownBy(() -> repository.save(definition)).isInstanceOf(WorkflowDefinitionValidationException.class)
                .hasMessageContaining("not a valid cron expression");
        assertThat(repository.findById("nightly")).isEmpty();
    }
}
