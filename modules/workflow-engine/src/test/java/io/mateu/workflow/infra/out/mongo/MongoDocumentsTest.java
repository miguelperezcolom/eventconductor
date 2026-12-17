package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.domain.aggregates.StepExecution;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MongoDocumentsTest {

    @Test
    void aStepExecutionKeepsItsLoopPlace() {
        var step = StepExecution.builder().id("s1").processId("p1").iteration(2).itemIndex(3).build();
        var json = MongoDocuments.toJson(step);
        var read = MongoDocuments.fromJson(json, StepExecution.class);
        assertThat(read.getIteration()).as(json).isEqualTo(2);
        assertThat(read.getItemIndex()).isEqualTo(3);
    }
}
