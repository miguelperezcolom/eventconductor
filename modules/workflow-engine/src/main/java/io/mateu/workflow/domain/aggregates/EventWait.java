package io.mateu.workflow.domain.aggregates;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * {@code WAIT_FOR_MESSAGE} only: the domain event that is this step's message. Carried in the
 * {@code .ec} file as the step's {@code onEvent} block.
 *
 * <p>An event of {@code type} arriving on {@code destination} for which {@code filter} holds is turned
 * into the message the step waits for — {@code MessageReceived(messageName, correlationKey, variables)}
 * — and dispatched like any other message, so everything a wait does (the indexed subscription,
 * routing, deadlines, on-timeout routes, compensation) applies unchanged. The step still names its
 * {@code messageName} and {@code correlationExpression}: the key the event renders must equal the key
 * the step's expression gives over the process.
 *
 * <p>Templates and the filter are evaluated over the event context (see {@link EventTrigger}).
 *
 * @param destination    a logical destination ({@code workflow.events.destinations.<name>})
 * @param type           the CloudEvents type to match; {@code *} is a wildcard
 * @param correlationKey optional text template for the correlation key the event carries; null means
 *                       the event's key (the Kafka record key), else its {@code subject}
 * @param filter         optional JEXL over the event that must be true
 * @param variables      the variables the message carries into the process, each a template; null
 *                       means the top-level members of {@code data}; empty means none
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({"asyncapi", "operation", "destination", "type", "correlationKey", "filter", "variables", "asyncapiSha256"})
public record EventWait(String destination, String type, String correlationKey, String filter,
                        Map<String, Object> variables,
                        /** An AsyncAPI document whose receive operation this wait is for: destination, type and correlation from it. */
                        String asyncapi,
                        /** The operation (AsyncAPI 3) or operationId (2.x) of {@code asyncapi}. */
                        String operation,
                        /** Set on import: SHA-256 of the AsyncAPI document's canonical JSON. */
                        String asyncapiSha256) {

    public EventWait(String destination, String type, String correlationKey, String filter, Map<String, Object> variables) {
        this(destination, type, correlationKey, filter, variables, null, null, null);
    }

    /** The same wait with what the AsyncAPI operation says filled in (expanded on import). */
    public EventWait fromAsyncApi(String newDestination, String newType, String newCorrelationKey, String sha256) {
        return new EventWait(newDestination, newType, newCorrelationKey, filter, variables, asyncapi, operation, sha256);
    }

    public EventWait {
        destination = destination == null ? null : destination.trim();
        type = type == null ? null : type.trim();
        correlationKey = correlationKey == null || correlationKey.isBlank() ? null : correlationKey;
        filter = filter == null || filter.isBlank() ? null : filter;
        variables = variables == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(variables));
        asyncapi = asyncapi == null || asyncapi.isBlank() ? null : asyncapi.trim();
        operation = operation == null || operation.isBlank() ? null : operation.trim();
    }
}
