package io.mateu.workflow.webhook;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.core.JsonPointer;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Any sender that can be told where to post: the attributes come from headers the endpoint names
 * (type, id, subject — CloudEvents' own {@code CE-*} binary headers by default) or from the
 * endpoint's configuration, and the body is the payload as it came. With a {@code secret}, the
 * {@code signatureHeader} must carry the hex HMAC-SHA256 of the body ({@code sha256=} prefix tolerated);
 * without one, the endpoint accepts what it is sent — keep it behind something that checks.
 *
 * <p><b>What a signature proves is what it covers</b>, and it covers the body — never a header. So on an
 * endpoint with a secret nothing that says <em>which event this is</em> is taken from a header:
 * <ul>
 *   <li>the <b>id</b> is a digest of the signed bytes. Whoever holds one signed delivery can send it again
 *       with any {@code CE-Id}, or none, and it is still the same event to the engine, which uses an event
 *       once per receiver. The header's id is kept as the {@code deliveryid} extension;</li>
 *   <li>a configured {@code type} wins over the type header (a replayed body cannot be relabelled);</li>
 *   <li>with {@code subjectPointer} the subject — the record key, what an {@code onEvent} wait correlates
 *       on — is read from the body. Without it the subject header is used as sent, which is the one
 *       attribute left to an unsigned header: the body alone cannot say where its subject is;</li>
 *   <li>with {@code timestampHeader} the sender signs {@code <timestamp>.<body>} (Unix seconds), and a
 *       delivery further than {@code timestampTolerance} from now is refused: a captured delivery stops
 *       being accepted at all, and the same body signed at another time is — by the sender's own
 *       signature — another event.</li>
 * </ul>
 */
public class GenericWebhookProvider implements WebhookDeliveryProvider {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final Clock clock;

    public GenericWebhookProvider() {
        this(Clock.systemUTC());
    }

    GenericWebhookProvider(Clock clock) {
        this.clock = clock;
    }

    @Override
    public WebhookEvent read(String endpointName, WebhookGatewayProperties.Endpoint endpoint, Map<String, String> headers,
                             byte[] body) {
        var signed = endpoint.getSecret() != null && !endpoint.getSecret().isBlank();
        byte[] covered = body == null ? new byte[0] : body;
        if (signed) {
            var header = endpoint.getSignatureHeader() == null ? "X-Signature-256" : endpoint.getSignatureHeader();
            var timestamp = signedTimestamp(endpoint, headers);
            if (timestamp != null) {
                covered = Signatures.timestamped(timestamp, body);
            }
            if (!Signatures.matches(endpoint.getSecret(), covered, headers.get(header.toLowerCase(Locale.ROOT)))) {
                throw new WebhookRejectedException(401, "Missing or invalid " + header + ".");
            }
            if (timestamp != null) {
                refuseStale(endpoint, timestamp);
            }
        }
        // Only the body is signed: on a signed endpoint with a fixed type, a header must not change what
        // the event is — a captured request replayed with another CE-Type would otherwise be accepted.
        var fixedType = endpoint.getType() != null && !endpoint.getType().isBlank();
        var type = signed && fixedType ? null : header(headers, endpoint.getTypeHeader());
        if (type == null) {
            type = endpoint.getType();
        }
        if (type == null || type.isBlank()) {
            throw new WebhookRejectedException(400, "No event type: neither the " + endpoint.getTypeHeader()
                    + " header nor workflow.webhooks.endpoints." + endpointName + ".type says one.");
        }
        var text = body == null ? "" : new String(body, StandardCharsets.UTF_8);
        var sentId = header(headers, endpoint.getIdHeader());
        var extensions = new LinkedHashMap<String, String>();
        String id;
        if (signed) {
            // The same signed bytes are the same event, whatever id a header claims for them.
            id = Signatures.sha256Hex(covered);
            if (sentId != null) {
                extensions.put("deliveryid", sentId);
            }
        } else {
            id = sentId == null ? UUID.randomUUID().toString() : sentId;
        }
        var subject = subject(endpointName, endpoint, headers, text);
        var source = endpoint.getSource() == null || endpoint.getSource().isBlank() ? endpointName : endpoint.getSource();
        var contentType = headers.getOrDefault("content-type", "application/json");
        return new WebhookEvent(id, source, type.trim(), subject,
                Instant.now(clock).toString(), subject, contentType, text, extensions);
    }

    /** The timestamp the sender signed with, when the endpoint asks for one; refused when it is missing or not a number. */
    private static String signedTimestamp(WebhookGatewayProperties.Endpoint endpoint, Map<String, String> headers) {
        var name = endpoint.getTimestampHeader();
        if (name == null || name.isBlank()) {
            return null;
        }
        var value = header(headers, name);
        if (value == null || !value.chars().allMatch(c -> c >= '0' && c <= '9') || value.length() > 12) {
            throw new WebhookRejectedException(401, "Missing or invalid " + name + ": the Unix time, in seconds, the"
                    + " delivery was signed at.");
        }
        return value;
    }

    private void refuseStale(WebhookGatewayProperties.Endpoint endpoint, String timestamp) {
        var tolerance = endpoint.getTimestampTolerance() == null ? Duration.ofMinutes(5) : endpoint.getTimestampTolerance();
        var age = Duration.between(Instant.ofEpochSecond(Long.parseLong(timestamp)), Instant.now(clock)).abs();
        if (age.compareTo(tolerance) > 0) {
            throw new WebhookRejectedException(401, "The delivery was signed " + age.toSeconds() + " s from now, outside"
                    + " the " + tolerance.toSeconds() + " s this endpoint accepts (timestamp-tolerance).");
        }
    }

    private static String subject(String endpointName, WebhookGatewayProperties.Endpoint endpoint,
                                  Map<String, String> headers, String text) {
        var pointer = endpoint.getSubjectPointer();
        if (pointer == null || pointer.isBlank()) {
            return header(headers, endpoint.getSubjectHeader());
        }
        JsonPointer compiled;
        try {
            compiled = JsonPointer.compile(pointer.trim());
        } catch (IllegalArgumentException e) {
            throw new WebhookRejectedException(500, "workflow.webhooks.endpoints." + endpointName
                    + ".subject-pointer is not a JSON Pointer (/order/id): " + pointer);
        }
        try {
            var value = JSON.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(text).at(compiled);
            if (value.isValueNode() && !value.isNull() && !value.asText().isBlank()) {
                return value.asText().trim();
            }
        } catch (Exception notJson) {
            throw new WebhookRejectedException(400, "The body is not JSON, and workflow.webhooks.endpoints."
                    + endpointName + ".subject-pointer reads the subject from it.");
        }
        throw new WebhookRejectedException(400, "The body has no value at " + pointer + " (workflow.webhooks.endpoints."
                + endpointName + ".subject-pointer).");
    }

    private static String header(Map<String, String> headers, String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        var value = headers.get(name.toLowerCase(Locale.ROOT));
        return value == null || value.isBlank() ? null : value.trim();
    }
}
