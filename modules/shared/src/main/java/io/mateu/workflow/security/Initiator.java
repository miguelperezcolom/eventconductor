package io.mateu.workflow.security;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Who a process runs for: the identity of whoever started it, captured once when the process is created and
 * never changed afterwards. Sub-processes, CONTINUE_AS_NEW runs and test runs inherit their origin's.
 *
 * <p><b>An identity, never a credential.</b> It holds no token: a bearer token expires long before a process
 * that waits a day does, and a token stored on a process, in the outbox or on a queue is a replayable
 * credential at rest. What a worker or a downstream service needs beyond the identity — a token for its own
 * audience — is minted for it when it is needed (see {@code design/security-context.md}).
 *
 * <p>It is still authorization data: roles, scopes and the claims the operator allowed
 * ({@code workflow.security.context.claims}). Do not log it.
 *
 * @param type    {@link #USER} (a caller identified at the door), {@link #SYSTEM_TYPE} (the engine acting for
 *                itself: a cron start) or {@link #SERVICE} (a machine identity the engine verified: a signed
 *                webhook, a trusted event source)
 * @param subject the caller's stable id; {@code system} for the system identity
 * @param roles   the roles the caller held when the process was created
 * @param scopes  the scopes the caller held when the process was created
 * @param claims  the allowed claims, as strings; empty unless {@code workflow.security.context.claims} names some
 */
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record Initiator(String type, String subject, List<String> roles, List<String> scopes,
                        Map<String, String> claims) {

    public static final String USER = "user";
    public static final String SYSTEM_TYPE = "system";
    public static final String SERVICE = "service";

    /** The engine acting for itself. */
    public static final Initiator SYSTEM = new Initiator(SYSTEM_TYPE, "system", List.of(), List.of(), Map.of());

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public Initiator {
        type = type == null || type.isBlank() ? USER : type;
        roles = roles == null ? List.of() : List.copyOf(roles);
        scopes = scopes == null ? List.of() : List.copyOf(scopes);
        claims = claims == null ? Map.of() : Map.copyOf(claims);
    }

    /**
     * The initiator a process started by {@code caller} runs for: the system identity for the engine's own
     * {@link AuthorizationContext#SYSTEM}, nobody ({@code null}) for a caller nothing could identify, and
     * otherwise the caller — its claims cut down to {@code allowedClaims}.
     */
    public static Initiator of(AuthorizationContext caller, Collection<String> allowedClaims) {
        if (caller == null) {
            return null;
        }
        if (AuthorizationContext.isSystem(caller)) {
            return SYSTEM;
        }
        if (caller.subject() == null && caller.roles().isEmpty() && caller.scopes().isEmpty()) {
            return null;
        }
        var type = caller.claims().get(TYPE_CLAIM);
        return new Initiator(type == null ? USER : type, caller.subject(), caller.roles(), caller.scopes(),
                allowed(caller.claims(), allowedClaims));
    }

    /**
     * The reserved caller claim a verified non-user identity carries its {@link #type} in (see {@link #toCaller}):
     * a caller only gets it from a credential the engine verified, and it is never an allowed claim of a process.
     */
    public static final String TYPE_CLAIM = "ec:type";

    /** This identity as a caller, for a door that takes one (a creation request); the type rides along. */
    public io.mateu.workflow.security.AuthorizationContext toCaller() {
        if (isSystem()) return AuthorizationContext.SYSTEM;
        var withType = new java.util.LinkedHashMap<String, String>(claims);
        if (!isUser()) withType.put(TYPE_CLAIM, type);
        return new AuthorizationContext(subject, scopes, roles, withType);
    }

    /** A machine identity the engine verified itself — a webhook endpoint, a trusted event source. */
    public static Initiator service(String subject) {
        return new Initiator(SERVICE, subject, List.of(), List.of(), Map.of());
    }

    /** {@code claims} cut down to the names in {@code allowed}, in that order. */
    public static Map<String, String> allowed(Map<String, String> claims, Collection<String> allowed) {
        if (claims == null || claims.isEmpty() || allowed == null || allowed.isEmpty()) {
            return Map.of();
        }
        var kept = new LinkedHashMap<String, String>();
        for (var name : allowed) {
            if (name == null || TYPE_CLAIM.equals(name.trim())) continue;
            var value = claims.get(name.trim());
            if (value != null) kept.put(name.trim(), value);
        }
        return kept;
    }

    /** Whether this is a person or client identified at the door (not the engine, not a machine identity). */
    @JsonIgnore
    public boolean isUser() {
        return USER.equals(type);
    }

    /** Whether this is the engine acting for itself. */
    @JsonIgnore
    public boolean isSystem() {
        return SYSTEM_TYPE.equals(type);
    }

    /** As stored on a process: JSON, or null for no initiator. */
    public static String toJson(Initiator initiator) {
        if (initiator == null) return null;
        try {
            return MAPPER.writeValueAsString(initiator);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot serialize initiator", e);
        }
    }

    /** Read back from {@link #toJson}; null for null, blank or unreadable (an unreadable one is no identity). */
    public static Initiator fromJson(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return MAPPER.readValue(json, Initiator.class);
        } catch (Exception e) {
            return null;
        }
    }
}
