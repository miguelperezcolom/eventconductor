package io.mateu.workflow.infra.security;

import io.mateu.workflow.application.out.EventIdentities;
import io.mateu.workflow.domain.aggregates.InboundEvent;
import io.mateu.workflow.security.Initiator;
import io.mateu.workflow.security.signing.EnvelopeVerifier;
import io.mateu.workflow.security.signing.EventAuthContext;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/**
 * Believes an event's authcontext only when its {@code ecauth} signature verifies (a registered producer, for this
 * engine, unexpired, about this event) or its source matches {@code workflow.events.trusted-authcontext-sources}.
 * A signature that does not verify is logged and believed in nothing. A redelivered event (same destination, source
 * and id) is not a replay.
 */
@Slf4j
public class VerifiedEventIdentities implements EventIdentities {

    private final EnvelopeVerifier verifier;
    private final List<String> trustedSources;

    public VerifiedEventIdentities(EnvelopeVerifier verifier, List<String> trustedSources) {
        this.verifier = verifier;
        this.trustedSources = trustedSources == null ? List.of() : trustedSources;
    }

    @Override
    public Initiator identityOf(InboundEvent event) {
        var extensions = event.extensions();
        var authtype = extensions.get(EventAuthContext.TYPE);
        var authid = extensions.get(EventAuthContext.ID);
        var signature = extensions.get(EventAuthContext.SIGNATURE);
        if (signature != null && !signature.isBlank()) {
            var signed = EventAuthContext.signed(event.id(), event.source(), event.type(), event.subject(), authtype,
                    authid, event.data());
            var result = verifier.verify(signature, signed, event.destination() + "|" + event.source() + "|" + event.id());
            if (result.valid()) {
                // A trusted producer's asserted user, else the producer itself.
                return result.identity();
            }
            log.warn("Event {} from {}: its ecauth signature was refused ({}); its authcontext is not believed",
                    event.id(), event.source(), result.reason());
            return null;
        }
        if (authid != null && trusted(event.source())) {
            return EventAuthContext.initiatorOf(authtype, authid);
        }
        return null;
    }

    private boolean trusted(String source) {
        if (source == null) return false;
        for (var pattern : trustedSources) {
            if (pattern.endsWith("*") ? source.startsWith(pattern.substring(0, pattern.length() - 1)) : pattern.equals(source)) {
                return true;
            }
        }
        return false;
    }
}
