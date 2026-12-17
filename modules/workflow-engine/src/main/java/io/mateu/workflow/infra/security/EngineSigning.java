package io.mateu.workflow.infra.security;

import io.mateu.workflow.security.signing.ProducerSigning;

/**
 * How the engine signs what it sends its own command topics: as configured ({@code workflow.security.signing.*}),
 * or — when it checks inbound authenticity and signing was not turned on — with its own keys anyway, or an engine
 * enforcing envelopes would refuse its own re-routes. Null when it signs nothing.
 */
public record EngineSigning(ProducerSigning signing) {
}
