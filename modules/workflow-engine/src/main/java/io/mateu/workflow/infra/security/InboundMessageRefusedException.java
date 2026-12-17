package io.mateu.workflow.infra.security;

/** A message on a command topic that failed its envelope check under {@code enforce}: parked, never processed. */
public class InboundMessageRefusedException extends RuntimeException {
    public InboundMessageRefusedException(String topic, String reason) {
        super("Refused on '" + topic + "': " + reason);
    }
}
