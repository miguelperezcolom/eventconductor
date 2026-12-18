package com.example.doors;

import io.mateu.workflow.worker.api.TaskContext;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Deep dive 9 — the door-card handler as written: it says which process hosted it. No engine needed. */
class DoorTasksTest {

    @Test
    void theCardIsActivatedAndNamesTheProcessThatRanIt() throws Exception {
        var registration = new DoorTasks().activateDoorCard("door-worker");
        assertThat(registration.id()).isEqualTo("activate-door-card");
        assertThat(registration.topic()).isEqualTo("doors");
        var card = registration.handler().handle(new DoorTasks.Stay("Ines Duarte", "214", "3"), context());
        assertThat(card.doorCard()).isEqualTo("214, 3 nights");
        assertThat(card.programmedBy()).isEqualTo("door-worker");
    }

    private static TaskContext context() {
        return new TaskContext() {
            public String taskExecutionId() { return "se-1"; }
            public String processId() { return "p"; }
            public String workflowDefinitionId() { return "door-card"; }
            public String stepId() { return "activate-door-card"; }
            public boolean isCancelled() { return false; }
            public void progress(String message) { }
        };
    }
}
