package io.mateu.workflow.application.usecases.correlatemessage;

import io.mateu.workflow.domain.aggregates.Variable;

import java.util.List;

/**
 * @param origin the domain event the message was made from ({@code onEvent}), or null for a message
 *               sent as such; see {@link io.mateu.workflow.dtos.events.integration.MessageReceived#origin()}
 * @param sender who sent it through a door of the engine, when namespace isolation is on (null: nobody is
 *               judged); see {@link io.mateu.workflow.dtos.events.integration.MessageReceived#sender()}
 * @param deliveryId what recognises this message when it is delivered again (null: nothing does); see
 *               {@link io.mateu.workflow.dtos.events.integration.MessageReceived#deliveryId()}
 */
public record CorrelateMessageCommand(String messageName, String correlationKey, List<Variable> variables,
                                      io.mateu.workflow.dtos.events.integration.MessageReceived.EventOrigin origin,
                                      io.mateu.workflow.security.AuthorizationContext sender,
                                      String deliveryId) {

    /** The shape before delivery ids. */
    public CorrelateMessageCommand(String messageName, String correlationKey, List<Variable> variables,
                                   io.mateu.workflow.dtos.events.integration.MessageReceived.EventOrigin origin,
                                   io.mateu.workflow.security.AuthorizationContext sender) {
        this(messageName, correlationKey, variables, origin, sender, null);
    }

    /** The shape before senders: a message nobody is judged for. */
    public CorrelateMessageCommand(String messageName, String correlationKey, List<Variable> variables,
                                   io.mateu.workflow.dtos.events.integration.MessageReceived.EventOrigin origin) {
        this(messageName, correlationKey, variables, origin, null, null);
    }

    /** A message sent as such — not made from a domain event. */
    public CorrelateMessageCommand(String messageName, String correlationKey, List<Variable> variables) {
        this(messageName, correlationKey, variables, null, null, null);
    }
}
