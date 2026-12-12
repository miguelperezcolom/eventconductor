package io.mateu.workflow.domain.aggregates;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One event trigger of a definition: when a domain event of {@code type} arrives on
 * {@code destination} and {@code filter} holds, the engine starts a process of the definition. Carried
 * in the {@code .ec} file as an entry of {@code triggers}, beside {@code schedules}.
 *
 * <p>Every template and the filter are evaluated over the <em>event context</em> ({@code id},
 * {@code source}, {@code type}, {@code subject}, {@code time}, {@code key}, {@code destination},
 * {@code datacontenttype}, {@code data}, {@code extensions}; see {@code InboundEventContext}).
 *
 * @param id          the trigger's name, unique in the definition; null means derived from the type
 *                    ({@code EventTriggerRules.effectiveIds}). A pause is kept under it, and the
 *                    default business key carries it.
 * @param destination a logical destination, mapped to a topic by
 *                    {@code workflow.events.destinations.<name>.topic} — the same names
 *                    {@code PUBLISH_EVENT} publishes to, never a topic itself
 * @param type        the CloudEvents type to match; {@code *} is a wildcard ({@code com.acme.booking.*})
 * @param filter      optional JEXL over the event that must be true ({@code data.channel == 'web'});
 *                    an expression that cannot be evaluated is false
 * @param businessKey optional text template for the started process's business key; null means
 *                    {@code <definition>-evt-<trigger>-<hash of the event's source and id>}, so a
 *                    redelivered event collapses into the process it already started
 * @param variables   the started process's initial variables, each a template over the event; null
 *                    means the top-level members of {@code data} (when it is a JSON object); empty means none
 * @param startPolicy optional per-key flow control of the starts this trigger makes (debounce, throttle,
 *                    singleton; its key a template over the event); null means the definition's, if any
 * @param poll        a polling trigger's poll ({@link PollTrigger}) — instead of {@code destination} and
 *                    {@code type}: the trigger is fed by the items its own poll finds, each an event whose
 *                    {@code data} is the item. Only in a definition (not in an {@code events.yaml}); null for
 *                    an event trigger
 * @param openapi     an OpenAPI trigger's document — instead of {@code destination} and {@code type}: the engine
 *                    exposes operation {@code operationId} of it as an HTTP endpoint that starts the process
 *                    (off unless {@code workflow.openapi-triggers.enabled}). Templates read
 *                    {@code path}, {@code query}, {@code headers}, {@code body} (also {@code data}) and
 *                    {@code idempotencyKey}. Only in a definition; null otherwise
 * @param operationId the operation of {@code openapi}
 * @param openapiSha256 set on import: SHA-256 of the document's canonical JSON, pinning the trigger to it
 * @param api         set on import: what the endpoint needs of the operation at run time — method, path,
 *                    parameters, request body, success response, security — so the document is not read again
 * @param asyncapi    an AsyncAPI trigger's document: its receive {@code operation} gives the destination (the
 *                    channel) and the type (the message), filled in on import
 * @param operation   the operation (AsyncAPI 3) or operationId (2.x) of {@code asyncapi}
 * @param asyncapiSha256 set on import: SHA-256 of the AsyncAPI document's canonical JSON
 * @param messageSchema set on import: the message's payload schema; an event whose data does not fit it starts
 *                    nothing and is recorded as an error receipt
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonPropertyOrder({"id", "destination", "type", "poll", "openapi", "operationId", "filter", "businessKey", "variables",
        "startPolicy", "openapiSha256", "api", "asyncapi", "operation", "asyncapiSha256", "messageSchema"})
public record EventTrigger(String id, String destination, String type, String filter, String businessKey,
                           Map<String, Object> variables, StartPolicy startPolicy, PollTrigger poll,
                           String openapi, String operationId, String openapiSha256, Map<String, Object> api,
                           String asyncapi, String operation, String asyncapiSha256, Map<String, Object> messageSchema) {

    /** Any trigger but an AsyncAPI one. */
    public EventTrigger(String id, String destination, String type, String filter, String businessKey,
                        Map<String, Object> variables, StartPolicy startPolicy, PollTrigger poll,
                        String openapi, String operationId, String openapiSha256, Map<String, Object> api) {
        this(id, destination, type, filter, businessKey, variables, startPolicy, poll, openapi, operationId,
                openapiSha256, api, null, null, null, null);
    }

    /** An event or polling trigger: no API document. */
    public EventTrigger(String id, String destination, String type, String filter, String businessKey,
                        Map<String, Object> variables, StartPolicy startPolicy, PollTrigger poll) {
        this(id, destination, type, filter, businessKey, variables, startPolicy, poll, null, null, null, null);
    }

    /** An event trigger (fed by a destination's events), not a polling one. */
    public EventTrigger(String id, String destination, String type, String filter, String businessKey,
                        Map<String, Object> variables, StartPolicy startPolicy) {
        this(id, destination, type, filter, businessKey, variables, startPolicy, null);
    }

    /** The shape before flow control: a trigger with no start policy of its own. */
    public EventTrigger(String id, String destination, String type, String filter, String businessKey,
                        Map<String, Object> variables) {
        this(id, destination, type, filter, businessKey, variables, null);
    }

    public EventTrigger {
        id = blank(id) ? null : id.trim();
        destination = blank(destination) ? null : destination.trim();
        type = blank(type) ? null : type.trim();
        filter = blank(filter) ? null : filter;
        businessKey = blank(businessKey) ? null : businessKey;
        // Insertion order kept (the author's order); null stays null so the exporter writes nothing.
        variables = variables == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(variables));
        openapi = blank(openapi) ? null : openapi.trim();
        operationId = blank(operationId) ? null : operationId.trim();
        openapiSha256 = blank(openapiSha256) ? null : openapiSha256;
        api = api == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(api));
        asyncapi = blank(asyncapi) ? null : asyncapi.trim();
        operation = blank(operation) ? null : operation.trim();
        asyncapiSha256 = blank(asyncapiSha256) ? null : asyncapiSha256;
        messageSchema = messageSchema == null ? null : Collections.unmodifiableMap(new LinkedHashMap<>(messageSchema));
    }

    /** The same trigger under another id. */
    public EventTrigger withId(String newId) {
        return new EventTrigger(newId, destination, type, filter, businessKey, variables, startPolicy, poll,
                openapi, operationId, openapiSha256, api, asyncapi, operation, asyncapiSha256, messageSchema);
    }

    /** The same trigger with another poll block (a connector operation expanded on import). */
    public EventTrigger withPoll(PollTrigger newPoll) {
        return new EventTrigger(id, destination, type, filter, businessKey, variables, startPolicy, newPoll,
                openapi, operationId, openapiSha256, api, asyncapi, operation, asyncapiSha256, messageSchema);
    }

    /** The same OpenAPI trigger with what its operation needs at run time (expanded on import). */
    public EventTrigger withApi(String sha256, Map<String, Object> newApi) {
        return new EventTrigger(id, destination, type, filter, businessKey, variables, startPolicy, poll,
                openapi, operationId, sha256, newApi, asyncapi, operation, asyncapiSha256, messageSchema);
    }

    /**
     * The same AsyncAPI trigger with what its operation says: the destination and type of its channel and message,
     * the business key (the trigger's, else the message's correlation id), and the payload schema every message is
     * checked against before it starts anything.
     */
    public EventTrigger fromAsyncApi(String newDestination, String newType, String newBusinessKey, String sha256,
                                     Map<String, Object> schema) {
        return new EventTrigger(id, newDestination, newType, filter, newBusinessKey, variables, startPolicy, poll,
                openapi, operationId, openapiSha256, api, asyncapi, operation, sha256, schema);
    }

    /** Whether this trigger is an HTTP endpoint built from an OpenAPI operation. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean servesOpenApi() {
        return openapi != null;
    }

    /** Whether this trigger is fed by its own poll rather than by a destination's events. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean polls() {
        return poll != null;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
