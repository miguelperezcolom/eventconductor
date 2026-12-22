package io.mateu.workflow.domain.aggregates;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;

/**
 * A message that arrived before any step was waiting for it, kept for the {@code WAIT_FOR_MESSAGE} steps that
 * declare a {@code buffer} (see {@link Step#buffer()}). The first such step to start waiting under its message
 * name and correlation key takes it — the newest one kept for that pair — and it is gone; one nobody takes is
 * forgotten at {@code expiresAt}.
 *
 * @param id              unique id of this copy
 * @param subscriptionKey {@link #subscriptionKey(String, String)} of its name and key: what it is looked up by,
 *                        one short indexed column whatever the length of the key
 * @param messageName     the message name
 * @param correlationKey  the correlation key it carried
 * @param payload         the message as it arrived (variables, origin, sender), JSON — sensitive values sealed
 * @param receivedAt      when it arrived
 * @param expiresAt       when it is forgotten if nobody took it: arrival plus the longest buffer declared for its name
 */
public record BufferedMessage(String id, String subscriptionKey, String messageName, String correlationKey,
                              String payload, Instant receivedAt, Instant expiresAt) {

    /** The lookup key of a message name and correlation key: SHA-256 of both, hex. */
    public static String subscriptionKey(String messageName, String correlationKey) {
        try {
            var digest = MessageDigest.getInstance("SHA-256")
                    .digest((messageName + "\n" + correlationKey).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
