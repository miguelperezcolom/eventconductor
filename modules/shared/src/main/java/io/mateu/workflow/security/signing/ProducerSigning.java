package io.mateu.workflow.security.signing;

import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.security.Initiator;

import java.time.Duration;

/**
 * This application as a producer that signs what it sends the engine's command topics ({@code upstream},
 * {@code upstream-<shard>}, {@code messages}): the engine itself (its own re-routes, its REST doors in Kafka mode),
 * a Kafka worker's replies, the forms engine's task completions, any service that starts processes. Each message
 * goes out with a {@link SignedEnvelope} in the {@value SignedEnvelope#HEADER} record header.
 *
 * <p>Off unless {@code workflow.security.signing.enabled}. Installed once at start-up ({@link #install}) and read
 * by the static send helpers ({@code WorkerReply}, the engine's publishers), which have no Spring context.
 */
public final class ProducerSigning {

    private static volatile ProducerSigning current;

    private final SigningKeys keys;
    private final String issuer;
    private final String audience;
    private final Duration ttl;
    private final boolean assertUsers;

    public ProducerSigning(SigningKeys keys, String issuer, String audience, Duration ttl) {
        this(keys, issuer, audience, ttl, false);
    }

    /**
     * @param assertUsers whether a creation request's caller is asserted as the end user ({@code ec_user}): only
     *                    for a producer that identified that caller itself and that the engine registered as
     *                    trusted to assert users (the engine, a gateway); otherwise the engine refuses the message
     */
    public ProducerSigning(SigningKeys keys, String issuer, String audience, Duration ttl, boolean assertUsers) {
        this.keys = keys;
        this.issuer = issuer;
        this.audience = audience;
        this.ttl = ttl == null ? Duration.ofMinutes(10) : ttl;
        this.assertUsers = assertUsers;
    }

    public static void install(ProducerSigning signing) {
        current = signing;
    }

    /** The installed signer; null when this application does not sign. */
    public static ProducerSigning current() {
        return current;
    }

    public SigningKeys keys() {
        return keys;
    }

    public String issuer() {
        return issuer;
    }

    /**
     * The envelope for {@code message}, as the record header value. With {@code assertUsers}, a creation request's
     * caller is asserted as the end user (the engine believes it only from a producer it trusts to assert users);
     * without, the message is this producer's.
     */
    public String sign(Object message) {
        Initiator user = null;
        if (assertUsers && message instanceof ProcessCreationRequested creation && creation.caller() != null) {
            user = Initiator.of(creation.caller(), creation.caller().claims().keySet());
        }
        return SignedEnvelope.sign(keys, issuer, audience, message, user, null, ttl);
    }

    /**
     * The envelope for anything else this application vouches for (an event's {@link EventAuthContext}): with
     * {@code assertUsers}, {@code user} is asserted as who it is for; without, it is this producer's word only.
     */
    public String signFor(Object message, Initiator user) {
        return SignedEnvelope.sign(keys, issuer, audience, message, assertUsers ? user : null, null, ttl);
    }

    /** The envelope header for {@code message} when a signer is installed and the destination is a command topic. */
    public static String envelopeFor(String binding, Object message) {
        var signing = current;
        return signing == null || !isCommandTopic(binding) ? null : signing.sign(message);
    }

    /** The engine's command topics: what an envelope is checked on. */
    public static boolean isCommandTopic(String binding) {
        return binding != null && (binding.equals("upstream") || binding.startsWith("upstream-")
                || binding.equals("messages"));
    }
}
