package io.mateu.workflow.domain.aggregates;

/**
 * Marks a step the engine adds to a process for a timer, message or event boundary of a scope: it waits
 * (as a TIMER or a WAIT_FOR_MESSAGE) while the scope runs, and what it does when it fires is the boundary's.
 * Never written in a definition; see {@link io.mateu.workflow.domain.services.ScopeBoundaries}.
 *
 * @param scope    the PROCESS step whose boundary this is
 * @param boundary the boundary's effective id
 */
public record BoundaryWatch(String scope, String boundary) {
}
