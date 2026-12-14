package io.mateu.workflow.dtos;

public enum MessageType {
    /**
     * Warning (2.50): a line a task handler flags for attention without it being a failure. Shown with the
     * other non-error lines (the Messages tab), never in the Errors tab — {@link #isError} stays about errors.
     * Appended last so the ordinal of the older constants does not move.
     */
    Info, Error, Warning;

    /**
     * Whether a persisted {@code messageType} names an error.
     *
     * <p>Case-insensitive, and that is the point. It is written as {@link #name()} — "Error" — and
     * every reader compared it against the lowercase literal, so the Errors tab of a process was
     * empty however badly things had gone, the Messages tab showed the errors instead, and the
     * graph's hover card never had a reason to show. Rows written before this are matched too,
     * which is why it reads leniently rather than the writer being changed.
     */
    public static boolean isError(String messageType) {
        return Error.name().equalsIgnoreCase(messageType);
    }
}
