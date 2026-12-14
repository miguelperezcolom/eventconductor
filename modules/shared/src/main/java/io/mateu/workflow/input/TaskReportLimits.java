package io.mateu.workflow.input;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;

/**
 * Bounds on what a running task may report to the engine before it answers (2.50): log lines, resources and
 * mid-task variable updates ({@code TaskContext.log/resource/variables}, the worker API's
 * {@code /tasks/{id}/log|resources|variables}).
 *
 * <p>A reporting call is cheap for the worker and costs the engine a row (and, for variables, a write of the
 * process under its lock), so a handler stuck in a loop could otherwise fill a process's log or keep its
 * owner busy. The counts are per task attempt; the message length is a truncation, not a refusal, because a
 * long line is still worth reading. {@link InputLimits} keeps applying on top, to every event that reaches
 * the engine. Each number can be raised per deployment with the system property named beside it.
 */
public final class TaskReportLimits {

    /** Longest log line kept; longer ones are cut. Override: {@code eventconductor.task-report.max-log-length}. */
    public static final int MAX_LOG_MESSAGE_LENGTH =
            Integer.getInteger("eventconductor.task-report.max-log-length", 8_192);

    /** Most log lines one task attempt may report. Override: {@code eventconductor.task-report.max-log-lines}. */
    public static final int MAX_LOG_LINES_PER_TASK =
            Integer.getInteger("eventconductor.task-report.max-log-lines", 500);

    /** Most resources one task attempt may report. Override: {@code eventconductor.task-report.max-resources}. */
    public static final int MAX_RESOURCES_PER_TASK =
            Integer.getInteger("eventconductor.task-report.max-resources", 50);

    /**
     * Most mid-task variable updates one task attempt may report.
     * Override: {@code eventconductor.task-report.max-variable-updates}.
     */
    public static final int MAX_VARIABLE_UPDATES_PER_TASK =
            Integer.getInteger("eventconductor.task-report.max-variable-updates", 200);

    /** Longest resource URL. Override: {@code eventconductor.task-report.max-url-length}. */
    public static final int MAX_URL_LENGTH =
            Integer.getInteger("eventconductor.task-report.max-url-length", 4_096);

    private static final String CUT = "… [truncated]";

    private TaskReportLimits() {
    }

    /** The message as it may be kept: cut to {@link #MAX_LOG_MESSAGE_LENGTH}; null stays null. */
    public static String truncate(String message) {
        if (message == null || message.length() <= MAX_LOG_MESSAGE_LENGTH) {
            return message;
        }
        return message.substring(0, Math.max(0, MAX_LOG_MESSAGE_LENGTH - CUT.length())) + CUT;
    }

    /**
     * Rejects a resource that is not a name and an absolute {@code http}/{@code https} URL — a resource is a
     * link the console renders, so {@code javascript:}, {@code file:} or {@code data:} have no place in it.
     *
     * @throws InputLimits.InputRejectedException saying what is wrong
     */
    public static void checkResource(String name, String url) {
        if (name == null || name.isBlank()) {
            throw new InputLimits.InputRejectedException("a resource needs a name");
        }
        InputLimits.checkIdentifier(name, "a resource name");
        checkUrl(url);
    }

    /** {@link #checkResource}'s URL half. */
    public static void checkUrl(String url) {
        if (url == null || url.isBlank()) {
            throw new InputLimits.InputRejectedException("a resource needs a url");
        }
        if (url.length() > MAX_URL_LENGTH) {
            throw new InputLimits.InputRejectedException("a resource url is " + url.length()
                    + " characters long, over the " + MAX_URL_LENGTH + " character limit");
        }
        URI uri;
        try {
            uri = new URI(url.strip());
        } catch (URISyntaxException e) {
            throw new InputLimits.InputRejectedException("a resource url is not a valid URL: " + e.getMessage());
        }
        var scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new InputLimits.InputRejectedException("a resource url must be http or https, not '"
                    + (scheme.isEmpty() ? "(relative)" : scheme) + "'");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new InputLimits.InputRejectedException("a resource url must name a host");
        }
    }
}
