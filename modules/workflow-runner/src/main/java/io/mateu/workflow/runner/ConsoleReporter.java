package io.mateu.workflow.runner;

import io.mateu.workflow.domain.aggregates.LogMessage;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;

import java.io.PrintStream;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Prints a run as it goes, one line per step that ends or starts waiting, with what it produced or why it failed:
 *
 * <pre>
 *   ✓ register      'Register the booking' (ACTION)          3 ms  → {"bookingNumber":"BK-1"}
 *   ✗ charge        'Charge the card' (HTTP_CALL)          212 ms
 *       ! HTTP 402 Payment Required
 *   ⏸ wait-guest    'Wait for the guest' (WAIT_FOR_MESSAGE)  waiting for message 'guest-answer' (key BK-1)
 *   ⏩ clock 2026-12-13 10:00 → 2026-12-14 10:00
 * </pre>
 *
 * With {@code verbose}, every transition and every engine log line.
 */
final class ConsoleReporter implements RunListener {

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private final PrintStream out;
    private final Steps steps;
    private final boolean verbose;

    ConsoleReporter(PrintStream out, Steps steps, boolean verbose) {
        this.out = out;
        this.steps = steps;
        this.verbose = verbose;
    }

    @Override
    public void stepChanged(StepExecution execution, StepExecutionStatus previous, Duration elapsed) {
        var status = execution.getStatus();
        var symbol = switch (status) {
            case COMPLETED -> "✓";
            case ERROR -> "✗";
            case CANCELLED -> "⊘";
            case TIMEOUT -> "⏱";
            case AWAITING_RETRY -> "↻";
            case REVIEW_REQUIRED -> "⏸";
            default -> null;
        };
        var waitingForMessage = execution.getAwaitingMessageName() != null
                && (status == StepExecutionStatus.PENDING || status == StepExecutionStatus.RUNNING);
        if (symbol == null && waitingForMessage) {
            symbol = "⏸";
        }
        // A branch the process left behind (an XOR join met, an END reached) is cancelled before it ever ran:
        // only a cancelled step that was in flight is news.
        if (status == StepExecutionStatus.CANCELLED && previous != StepExecutionStatus.RUNNING && !verbose) {
            return;
        }
        if (symbol == null) {
            if (verbose) {
                out.printf("  · %s %s → %s%n", name(execution), previous == null ? "new" : previous, status);
            }
            return;
        }
        var line = new StringBuilder(String.format("  %s %s", symbol, name(execution)));
        switch (status) {
            case COMPLETED -> {
                line.append(time(elapsed));
                if (execution.getOutputJson() != null && !execution.getOutputJson().isBlank()) {
                    line.append("  → ").append(Json.brief(execution.getOutputJson(), 160));
                }
            }
            case ERROR, TIMEOUT -> line.append(time(elapsed));
            case AWAITING_RETRY -> line.append("  retrying (attempt ").append(execution.getAttemptCount() + 1).append(')')
                    .append(execution.getDeadlineAt() == null ? "" : " at " + CLOCK.format(execution.getDeadlineAt()));
            case REVIEW_REQUIRED -> line.append("  under review");
            case CANCELLED -> line.append("  cancelled");
            default -> line.append("  waiting for message '").append(execution.getAwaitingMessageName()).append('\'')
                    .append(execution.getAwaitingCorrelationKey() == null ? ""
                            : " (key " + execution.getAwaitingCorrelationKey() + ")");
        }
        out.println(line);
    }

    @Override
    public void logged(LogMessage message) {
        var error = "Error".equalsIgnoreCase(message.getMessageType());
        if (error) {
            out.println("      ! " + Json.brief(message.getMessage(), 400));
        } else if (verbose) {
            out.println("      " + Json.brief(message.getMessage(), 400));
        }
    }

    @Override
    public void clockMoved(LocalDateTime from, LocalDateTime to) {
        out.printf("  ⏩ clock %s → %s%n", CLOCK.format(from), CLOCK.format(to));
    }

    private String name(StepExecution execution) {
        var label = steps.label(execution.getProcessId(), execution.getWorkflowDefinitionId(), execution.getStepId());
        var iteration = execution.getItemIndex() == null ? ""
                : " #" + execution.getItemIndex() + (execution.getItemLabel() == null ? "" : " \"" + execution.getItemLabel() + "\"");
        return String.format("%-16s %s%s", execution.getStepId(), label, iteration);
    }

    private static String time(Duration elapsed) {
        var millis = elapsed.toMillis();
        return millis < 1000 ? "  " + millis + " ms" : String.format(java.util.Locale.ROOT, "  %.1f s", millis / 1000.0);
    }
}
