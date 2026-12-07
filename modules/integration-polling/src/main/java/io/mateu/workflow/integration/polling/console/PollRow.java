package io.mateu.workflow.integration.polling.console;

import io.mateu.uidl.annotations.Details;
import io.mateu.uidl.data.Status;
import io.mateu.uidl.interfaces.Identifiable;

/** A row of the Polling page: one poll trigger's state. */
public record PollRow(
        String id,          // <workflowId>/<triggerId>
        String workflow,
        String trigger,
        Status status,
        String lastRun,
        String nextRun,
        String lastResult,
        @Details
        String detail) implements Identifiable {
}
