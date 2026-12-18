package io.mateu.workflow.application.out;

/**
 * The broker did not take an event the engine was publishing. This is about the environment, never
 * about the event, so it is retried, not parked.
 *
 * <p>A marker for {@link io.mateu.workflow.application.services.EventFailures}. Without it, a command
 * whose handler publishes downstream (cancelling a process tells its workers to stop, and so does
 * completing a step by hand) was dead-lettered by a broker outage, as if it were defective. The pre-2.53
 * chaos campaign's soak parked a ProcessCancellationRequested and a CompleteStepManuallyRequested that way.
 */
public class BrokerUnavailableException extends RuntimeException {

    public BrokerUnavailableException(String message) {
        super(message);
    }
}
