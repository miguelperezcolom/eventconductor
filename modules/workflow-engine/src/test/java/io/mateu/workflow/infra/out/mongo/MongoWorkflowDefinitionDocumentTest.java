package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.domain.aggregates.WorkflowStatus;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A definition as its Mongo document. The runtime status is left out of a definition's JSON on purpose, so it
 * is kept beside it: without it, a definition an operator had disabled or archived came back active after a
 * restart.
 */
class MongoWorkflowDefinitionDocumentTest {

    private static final WorkflowDefinition DEPLOYED =
            new WorkflowDefinition("deployed-1", "Deployed", 3, "via the API", false, 0, false, null, 0, List.of());

    @Test
    void whatAnOperatorDecidedSurvivesTheDocument() {
        for (var status : WorkflowStatus.values()) {
            var kept = MongoWorkflowDefinitionRepository.fromDocument(
                    MongoWorkflowDefinitionRepository.toDocument(DEPLOYED.withRuntimeStatus(status).withPaused(true)));

            assertThat(kept.runtimeStatus()).isEqualTo(status);
            assertThat(kept.paused()).isTrue();
            assertThat(kept.version()).isEqualTo(3);
            assertThat(kept.description()).isEqualTo("via the API");
        }
    }

    @Test
    void theRuntimeStatusIsNotWrittenIntoTheDefinitionsJson() {
        var document = MongoWorkflowDefinitionRepository.toDocument(DEPLOYED.withRuntimeStatus(WorkflowStatus.ARCHIVED));

        assertThat(document.getString(MongoDocuments.JSON)).doesNotContain("runtimeStatus").doesNotContain("ARCHIVED");
        assertThat(document.getString(MongoWorkflowDefinitionRepository.RUNTIME_STATUS)).isEqualTo("ARCHIVED");
    }

    @Test
    void aDocumentWrittenBeforeTheStatusWasKeptReadsAsActive() {
        var old = new Document(MongoWorkflowDefinitionRepository.toDocument(DEPLOYED));
        old.remove(MongoWorkflowDefinitionRepository.RUNTIME_STATUS);

        assertThat(MongoWorkflowDefinitionRepository.fromDocument(old).runtimeStatus()).isEqualTo(WorkflowStatus.ACTIVE);
    }
}
