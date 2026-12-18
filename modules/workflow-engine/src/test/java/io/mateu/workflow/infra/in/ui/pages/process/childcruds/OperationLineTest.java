package io.mateu.workflow.infra.in.ui.pages.process.childcruds;

import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.application.usecases.process.operate.OperatorAudit;
import io.mateu.workflow.domain.aggregates.LogMessage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class OperationLineTest {

    /**
     * An operation that reopened an ERROR process writes a long line, and the grid cut it off before
     * the reason. The reason has its own column now — read off the line exactly as the audit writes it.
     */
    @Test
    void theReasonOfALongAuditLineHasAColumnOfItsOwn() {
        var line = auditLine("Complete step approve (was ERROR): the step is COMPLETED with the output given,"
                + " the incident it belonged to is closed for this process, and the process is running again"
                + " from its successors", "GM approved it on the phone");

        var row = OperationLine.of("p-1", "l-1", LocalDateTime.now(), line);

        assertThat(row.reason()).isEqualTo("GM approved it on the phone");
        assertThat(row.message()).as("the line itself is kept whole").isEqualTo(line);
    }

    @Test
    void aRefusedOperationKeepsItsReasonToo() {
        var logs = mock(LogMessageRepository.class);
        new OperatorAudit(logs, mock(WorkflowMetrics.class))
                .refused("p-1", null, OperatorAudit.COMPLETE_STEP, "olga", "customer called", "the step moved on");
        var captor = ArgumentCaptor.forClass(LogMessage.class);
        verify(logs).save(captor.capture());

        assertThat(OperationLine.of("p-1", "l-1", LocalDateTime.now(), captor.getValue().getMessage()).reason())
                .isEqualTo("customer called");
    }

    @Test
    void aLineWithNoReasonShowsAnEmptyOneNotTheLine() {
        assertThat(OperationLine.of("p-1", "l-1", LocalDateTime.now(), "Step approve completed by hand by ops: ok").reason())
                .isEmpty();
        assertThat(OperationLine.of("p-1", "l-1", LocalDateTime.now(), null).reason()).isEmpty();
    }

    private static String auditLine(String what, String reason) {
        var logs = mock(LogMessageRepository.class);
        new OperatorAudit(logs, mock(WorkflowMetrics.class))
                .performed("p-1", "def", null, OperatorAudit.COMPLETE_STEP, "olga", reason, what);
        var captor = ArgumentCaptor.forClass(LogMessage.class);
        verify(logs).save(captor.capture());
        return captor.getValue().getMessage();
    }
}
