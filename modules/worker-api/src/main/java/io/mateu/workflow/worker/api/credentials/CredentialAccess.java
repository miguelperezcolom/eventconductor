package io.mateu.workflow.worker.api.credentials;

import java.time.Instant;
import java.util.List;

/**
 * A credential's material, ready to apply to one request.
 *
 * @param name      the credential's name
 * @param type      {@code basic}, {@code bearer} or {@code api-key} — what the material is, whatever the
 *                  stored credential was (an OAuth2 credential arrives as {@code bearer}, its access token
 *                  already fetched or refreshed by the store)
 * @param username  basic only
 * @param password  basic only
 * @param token     bearer only
 * @param header    api-key: the header (or query parameter) name
 * @param value     api-key: the key
 * @param in        api-key: {@code header} or {@code query}
 * @param hosts     where the credential may be sent: exact names or {@code *.suffix} patterns, never empty —
 *                  a credential is bound to the hosts its owner listed, so a definition cannot send it
 *                  anywhere else
 * @param expiresAt until when the material may be cached (a token's expiry), or null for no expiry
 */
public record CredentialAccess(String name, String type, String username, String password, String token,
                               String header, String value, String in, List<String> hosts, Instant expiresAt) {

    public CredentialAccess {
        hosts = hosts == null ? List.of() : List.copyOf(hosts);
    }

    public static CredentialAccess basic(String name, String username, String password, List<String> hosts) {
        return new CredentialAccess(name, "basic", username, password, null, null, null, null, hosts, null);
    }

    public static CredentialAccess bearer(String name, String token, List<String> hosts, Instant expiresAt) {
        return new CredentialAccess(name, "bearer", null, null, token, null, null, null, hosts, expiresAt);
    }

    public static CredentialAccess apiKey(String name, String header, String value, String in, List<String> hosts) {
        return new CredentialAccess(name, "api-key", null, null, null, header == null ? "X-Api-Key" : header, value,
                in == null ? "header" : in, hosts, null);
    }

    /** Never prints the secret parts. */
    @Override
    public String toString() {
        return "CredentialAccess[" + name + ", " + type + ", hosts=" + hosts + ", expiresAt=" + expiresAt + "]";
    }
}
