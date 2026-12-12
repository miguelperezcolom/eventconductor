package io.mateu.workflow.domain.aggregates;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;

/**
 * What a {@code PUBLISH_EVENT} step publishes. Carried in the {@code .ec} file as the step's
 * {@code event} block.
 *
 * @param destination      a logical destination name, mapped to a topic by
 *                         {@code workflow.events.destinations.<name>} — never a topic itself
 * @param type             the event type (CloudEvents {@code type}), e.g. {@code com.acme.booking.confirmed}
 * @param key              optional template for the message key; default the business key, else the process id
 * @param payload          a structured payload template (JSON/YAML with {@code ${…}} leaves)
 * @param payloadTemplate  a text payload template (the payload is then that text)
 * @param payloadVariables the payload is an object of these process variables
 * @param format           {@code binary} (default) or {@code structured} CloudEvents, or {@code plain};
 *                         null takes the destination's format
 */
public record PublishEvent(
        String destination,
        String type,
        String key,
        Object payload,
        String payloadTemplate,
        List<String> payloadVariables,
        String format,
        /** An AsyncAPI document whose send {@code operation} this step performs: destination, type and key come from it. */
        @JsonInclude(JsonInclude.Include.NON_NULL) String asyncapi,
        /** The operation (AsyncAPI 3) or operationId (2.x) of {@code asyncapi}. */
        @JsonInclude(JsonInclude.Include.NON_NULL) String operation,
        /** Set on import: SHA-256 of the AsyncAPI document's canonical JSON. */
        @JsonInclude(JsonInclude.Include.NON_NULL) String asyncapiSha256
) {

    public PublishEvent(String destination, String type, String key, Object payload, String payloadTemplate,
                        List<String> payloadVariables, String format) {
        this(destination, type, key, payload, payloadTemplate, payloadVariables, format, null, null, null);
    }

    /** The same event with what the AsyncAPI operation says filled in (expanded on import). */
    public PublishEvent fromAsyncApi(String newDestination, String newType, String newKey, String sha256) {
        return new PublishEvent(newDestination, newType, newKey, payload, payloadTemplate, payloadVariables, format,
                asyncapi, operation, sha256);
    }

    /** How many of the three payload sources are declared (at most one is allowed). */
    public int payloadSources() {
        return (payload != null ? 1 : 0)
                + (payloadTemplate != null && !payloadTemplate.isBlank() ? 1 : 0)
                + (payloadVariables != null && !payloadVariables.isEmpty() ? 1 : 0);
    }
}
