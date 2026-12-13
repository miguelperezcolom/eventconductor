package io.mateu.workflow.infra.out.async;

import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** A task nobody serves waits, and the log says which one and how to serve it. */
@ExtendWith(OutputCaptureExtension.class)
class UnservedTaskExecutorTest {

    @Test
    void namesTheStepAndSaysHowToProvideAWorker(CapturedOutput output) {
        var task = new TaskExecutionRequested("exec-1", "process-1", "orders", "charge", "payments.charge",
                List.of());

        // Waiting, not failing: nothing is thrown, so the step is left PENDING for a worker or its timeout.
        assertThatCode(() -> new UnservedTaskExecutor().execute(task)).doesNotThrowAnyException();

        assertThat(output.getOut())
                .contains("WARN")
                .contains("No worker serves step 'charge' (task 'payments.charge') of workflow 'orders', process process-1")
                .contains("the step stays PENDING until a worker reports on it or its timeout fires")
                .contains("io.mateu.workflow.application.out.EmbeddedTaskExecutor")
                .contains("io.mateu.workflow:worker-embedded")
                .contains("workflow.workers.http.enabled=true");
    }

    @Test
    void aStepWithoutATaskIdIsNamedByItsStepAlone() {
        var message = UnservedTaskExecutor.message(new TaskExecutionRequested("exec-1", "process-1", "orders",
                "charge", null, List.of()));
        assertThat(message).startsWith("No worker serves step 'charge' of workflow 'orders'");
    }
}
