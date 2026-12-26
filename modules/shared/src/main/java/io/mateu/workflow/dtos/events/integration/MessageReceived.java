package io.mateu.workflow.dtos.events.integration;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.security.AuthorizationContext;

import java.util.List;

/**
 * External message aimed at a running process (BPMN message catch / Temporal signal).
 * The engine correlates it against MESSAGE steps waiting on {@code messageName}: the
 * process whose correlation key (businessKey by default, or the step's
 * {@code correlationExpression}) equals {@code correlationKey} absorbs {@code variables}
 * and resumes. Messages that match no waiting step are ignored, not buffered.
 *
 * @param origin the domain event this message was made from (a {@code WAIT_FOR_MESSAGE}'s
 *               {@code onEvent}), or null for a message sent as such. When present, the engine
 *               records the event's receipt only once a waiting step actually takes the message,
 *               so a redelivery of an event that arrived before the step was waiting is not
 *               mistaken for a duplicate, and a redelivery of one already taken is.
 * @param sender who sent the message through one of the engine's doors (the REST API, the MCP tool), stamped by
 *               the door when namespace isolation is on: the message then completes only waits of processes in
 *               a namespace the sender is granted. Null for a message nobody is judged for — the engine's own
 *               (a {@code SEND_MESSAGE} step, a domain event) and, as before, one produced straight to the topic.
 * @param deliveryId what tells a delivery of this message made again from another message just like it: the same id
 *               for the same name and key completes one wait, however many times it arrives. The engine gives one to
 *               what its {@code SEND_MESSAGE} steps send, and to a record that arrives without one (from its place in
 *               the topic). A producer that may publish the same message twice can set its own.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record MessageReceived(String messageName, String correlationKey, List<Variable> variables,
                              @JsonInclude(JsonInclude.Include.NON_NULL) EventOrigin origin,
                              @JsonInclude(JsonInclude.Include.NON_NULL) AuthorizationContext sender,
                              @JsonInclude(JsonInclude.Include.NON_NULL) String deliveryId)
        implements DomainEvent {

    @JsonCreator
    public MessageReceived {
    }

    /** The shape before delivery ids. */
    public MessageReceived(String messageName, String correlationKey, List<Variable> variables, EventOrigin origin,
                           AuthorizationContext sender) {
        this(messageName, correlationKey, variables, origin, sender, null);
    }

    /** A message sent as such — not made from a domain event. */
    public MessageReceived(String messageName, String correlationKey, List<Variable> variables) {
        this(messageName, correlationKey, variables, null, null, null);
    }

    /** The shape before senders: a message nobody is judged for. */
    public MessageReceived(String messageName, String correlationKey, List<Variable> variables, EventOrigin origin) {
        this(messageName, correlationKey, variables, origin, null, null);
    }

    /** This message, sent by {@code sender} (null: nobody is judged). */
    public MessageReceived withSender(AuthorizationContext sender) {
        return new MessageReceived(messageName, correlationKey, variables, origin, sender, deliveryId);
    }

    /** This message, as the delivery {@code deliveryId}. */
    public MessageReceived withDeliveryId(String deliveryId) {
        return new MessageReceived(messageName, correlationKey, variables, origin, sender, deliveryId);
    }

    /**
     * The CloudEvents context of the domain event a message was made from: what its receipt is keyed
     * and listed by.
     */
    public record EventOrigin(String destination, String type, String source, String id) {
    }
}
