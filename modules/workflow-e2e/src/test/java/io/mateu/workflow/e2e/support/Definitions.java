package io.mateu.workflow.e2e.support;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;

/** Helper of the end-to-end tests: deploys a definition written in the test, checked as an import checks it. */
public final class Definitions {
    public static WorkflowDefinition deploy(WorkflowDefinitionRepository definitions, String yaml) {
        try {
            WorkflowDefinition d = new YAMLMapper().readValue(yaml, WorkflowDefinition.class);
            var id = d.id();
            d = d.withSteps(d.steps().stream().map(s -> s.withWorkflowDefinitionId(id)).toList());
            d.checkInvariants();
            definitions.save(d);
            return definitions.findById(id).orElseThrow();
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException(e);
        }
    }

    public static String variable(Process process, String name) {
        return process.getVariables().stream().filter(v -> v.name().equals(name)).map(Variable::value).findFirst().orElse(null);
    }

    private Definitions() {
    }
}
