package io.mateu.workflow.infra.in.ui.pages.process.childcruds;

import io.mateu.uidl.annotations.HiddenInList;
import io.mateu.uidl.annotations.Label;
import io.mateu.uidl.interfaces.Identifiable;

import java.time.LocalDateTime;

/**
 * A manual operation in the process's Operations tab: when, why, and the audit line as written.
 *
 * <p>The reason has a column of its own, ahead of the line. It is the end of the line
 * ({@code "… — reason: …"}), and a line long enough — an operation that reopened an ERROR process says so
 * at length — had the grid cut it off before the reason, the one part an operator must give and the
 * first part anyone reading the tab looks for.
 */
public record OperationLine(@HiddenInList String processId, @HiddenInList String id, String time,
                            @Label("Reason") String reason, @Label("Operation") String message)
        implements Identifiable {

    /** The marker {@code OperatorAudit} puts before the reason. */
    static final String REASON_MARKER = " — reason: ";

    /** The row for one audit line; the reason read off its end, empty when it gave none. */
    public static OperationLine of(String processId, String id, LocalDateTime time, String line) {
        return new OperationLine(processId, id, Step.format(time), reasonOf(line), line);
    }

    static String reasonOf(String line) {
        if (line == null) {
            return "";
        }
        var at = line.lastIndexOf(REASON_MARKER);
        return at < 0 ? "" : line.substring(at + REASON_MARKER.length()).strip();
    }
}
