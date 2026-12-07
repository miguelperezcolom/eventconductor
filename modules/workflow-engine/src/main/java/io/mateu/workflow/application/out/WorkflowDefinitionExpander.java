package io.mateu.workflow.application.out;

import io.mateu.workflow.domain.aggregates.WorkflowDefinition;

/**
 * An import-time rewrite of a workflow definition, contributed by an opt-in module: every import path
 * (classpath, directory, git) runs each expander before task references are pinned, the definition is
 * validated and it is saved — so what is stored, and what runs, is the expanded definition. The engine ships
 * none; {@code integration-connectors} expands an HTTP_CALL that names a connector operation into the plain
 * request.
 *
 * <p>An expander must be deterministic (the same input gives the same definition, so a re-import does not
 * look like a change), must leave alone what it does not recognise, and fails the import by throwing
 * {@link IllegalStateException} with a message that names the workflow and the step.
 */
public interface WorkflowDefinitionExpander {

    /** The definition with whatever this expander owns expanded; {@code definition} itself when nothing is. */
    WorkflowDefinition expand(WorkflowDefinition definition);

    /** Runs every expander in {@code expanders}, in order. */
    static WorkflowDefinition expandAll(WorkflowDefinition definition,
                                        java.util.stream.Stream<WorkflowDefinitionExpander> expanders) {
        var result = new WorkflowDefinition[]{definition};
        if (definition != null) {
            expanders.forEach(expander -> result[0] = expander.expand(result[0]));
        }
        return result[0];
    }
}
