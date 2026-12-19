package io.mateu.workflow.webhook;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/** HMAC-SHA256 over a webhook body, compared in constant time. */
public final class Signatures {

    private Signatures() {
    }

    /** The lower-case hex HMAC-SHA256 of {@code body} under {@code secret}. */
    public static String hmacSha256Hex(String secret, byte[] body) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(body == null ? new byte[0] : body));
        } catch (Exception e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }

    /**
     * The lower-case hex SHA-256 of {@code parts} one after another: the identity of a delivery taken from what
     * its signature covers, so the same signed bytes are the same event whatever the headers around them say.
     */
    public static String sha256Hex(byte[]... parts) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            for (var part : parts) {
                if (part != null) {
                    digest.update(part);
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** What a sender signs when the endpoint asks for a timestamp: {@code <timestamp>.<body>}, as Stripe and Slack do. */
    public static byte[] timestamped(String timestamp, byte[] body) {
        var prefix = (timestamp + ".").getBytes(StandardCharsets.UTF_8);
        var content = body == null ? new byte[0] : body;
        var signed = new byte[prefix.length + content.length];
        System.arraycopy(prefix, 0, signed, 0, prefix.length);
        System.arraycopy(content, 0, signed, prefix.length, content.length);
        return signed;
    }

    /**
     * Whether {@code presented} (hex, an optional {@code sha256=} prefix) is the HMAC-SHA256 of
     * {@code body} under {@code secret}. Null or blank never matches.
     */
    public static boolean matches(String secret, byte[] body, String presented) {
        if (presented == null || presented.isBlank()) {
            return false;
        }
        var hex = presented.trim();
        if (hex.regionMatches(true, 0, "sha256=", 0, 7)) {
            hex = hex.substring(7);
        }
        var expected = hmacSha256Hex(secret, body).getBytes(StandardCharsets.US_ASCII);
        var given = hex.toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expected, given);
    }
}
