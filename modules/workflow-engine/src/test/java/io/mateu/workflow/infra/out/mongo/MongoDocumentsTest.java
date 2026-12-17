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

    @Test
    void aProcessKeepsItsInitiatorAndAStepItsActor() {
        var initiator = new io.mateu.workflow.security.Initiator(io.mateu.workflow.security.Initiator.USER, "ana",
                java.util.List.of("agent"), java.util.List.of("orders:write"), java.util.Map.of("tenant", "t1"));
        var process = io.mateu.workflow.domain.aggregates.Process.builder().id("p1").initiator(initiator).build();
        var read = MongoDocuments.fromJson(MongoDocuments.toJson(process), io.mateu.workflow.domain.aggregates.Process.class);
        assertThat(read.getInitiator()).isEqualTo(initiator);

        var step = StepExecution.builder().id("s1").processId("p1").build();
        step.recordActor("user:ana");
        assertThat(MongoDocuments.fromJson(MongoDocuments.toJson(step), StepExecution.class).getActor()).isEqualTo("user:ana");
    }
}
