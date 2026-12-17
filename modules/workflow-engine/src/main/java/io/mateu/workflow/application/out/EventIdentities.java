package io.mateu.workflow.application.out;

import io.mateu.workflow.domain.aggregates.InboundEvent;
import io.mateu.workflow.security.Initiator;

/**
 * Who an inbound event is from, as far as it can be believed (design/security-context.md, phase 5): its CloudEvents
 * authcontext, when a signature ({@code ecauth}) from a registered producer verifies or its source is one the
 * operator trusts ({@code workflow.events.trusted-authcontext-sources}). Null otherwise: an unverified authcontext is
 * a claim, and a process an event starts then runs as the engine ({@code system}).
 */
public interface EventIdentities {

    Initiator identityOf(InboundEvent event);

    EventIdentities NONE = event -> null;
}
