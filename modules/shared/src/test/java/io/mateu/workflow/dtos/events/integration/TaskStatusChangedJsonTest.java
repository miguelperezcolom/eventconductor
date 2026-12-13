package io.mateu.workflow.dtos.events.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.ddd.DomainEvent;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The worker named on a RUNNING report (2.49) crosses the wire, and a report without one is written as before. */
class TaskStatusChangedJsonTest {

    final ObjectMapper mapper = new ObjectMapper();

    @Test
    void theWorkerOfARunningReportSurvivesTheWire() throws Exception {
        var running = TaskStatusChanged.running("se-1", "p-1", 2, "py-1");

        var json = mapper.writeValueAsString(running);

        assertThat(json).contains("\"workerId\":\"py-1\"");
        var read = (TaskStatusChanged) mapper.readValue(json, DomainEvent.class);
        assertThat(read).isEqualTo(running);
        assertThat(read.status()).isEqualTo(TaskStatus.RUNNING);
        assertThat(read.attempt()).isEqualTo(2);
        assertThat(read.partitionKey()).isEqualTo("p-1");
    }

    @Test
    void aReportWithoutAWorkerIsWrittenAsBeforeAndAnOlderOneIsReadWithoutIt() throws Exception {
        var json = mapper.writeValueAsString(new TaskStatusChanged("se-1", TaskStatus.COMPLETED, List.of(), "p-1",
                false, 1));
        assertThat(json).doesNotContain("workerId");

        var read = (TaskStatusChanged) mapper.readValue("{\"type\":\"task-status-changed\",\"taskExecutionId\":\"se-1\","
                + "\"status\":\"RUNNING\",\"variables\":[],\"processId\":\"p-1\",\"nonRetryable\":false,\"attempt\":1}",
                DomainEvent.class);
        assertThat(read.workerId()).isNull();
        assertThat(read).isEqualTo(new TaskStatusChanged("se-1", TaskStatus.RUNNING, List.of(), "p-1", false, 1));
    }
}
