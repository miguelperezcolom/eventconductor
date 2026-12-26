package io.mateu.workflow.security.signing;

import io.mateu.workflow.json.WholeJson;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.security.Initiator;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Who an event is from, on the event itself (design/security-context.md, phase 5): the CloudEvents
 * <em>authcontext</em> extension — {@code authtype} ({@code user}, {@code service_account}, {@code system}) and
 * {@code authid} (the principal) — and, when the producer signs, {@code ecauth}: a {@link SignedEnvelope} over the
 * event's identity, its authcontext and its data, so a consumer can believe it. Without a signature (or a source the
 * consumer trusts) an authcontext is a claim, never an identity.
 */
public final class EventAuthContext {

    public static final String TYPE = "authtype";
    public static final String ID = "authid";
    public static final String SIGNATURE = SignedEnvelope.CLOUDEVENT_ATTRIBUTE;

    private static final ObjectMapper JSON = new ObjectMapper();

    private EventAuthContext() {
    }

    /** The authtype of an initiator: user, service_account or system; null for none. */
    public static String typeOf(Initiator initiator) {
        if (initiator == null) return null;
        if (initiator.isSystem()) return "system";
        return Initiator.SERVICE.equals(initiator.type()) ? "service_account" : "user";
    }

    /** The identity an (believed) authcontext names; null when it names none. */
    public static Initiator initiatorOf(String authtype, String authid) {
        if (authid == null || authid.isBlank() || authtype == null) return null;
        return switch (authtype) {
            case "user", "app_user" -> new Initiator(Initiator.USER, authid, null, null, null);
            case "service_account", "api_key" -> Initiator.service(authid);
            case "system" -> Initiator.SYSTEM;
            default -> null;
        };
    }

    /**
     * What the signature covers, built the same way by the producer and the consumer whatever the CloudEvents mode:
     * the event's id, source, type and subject, its authcontext, and its data (as JSON when all of it is one JSON
     * value, so a structured envelope that re-serialises it still matches; otherwise the text as it is, every
     * character of it).
     */
    public static Map<String, Object> signed(String id, String source, String type, String subject, String authtype,
                                             String authid, String data) {
        var map = new LinkedHashMap<String, Object>();
        map.put("id", id);
        map.put("source", source);
        map.put("type", type);
        map.put("subject", subject == null || subject.isBlank() ? null : subject);
        map.put(TYPE, authtype);
        map.put(ID, authid);
        Object body = data;
        if (data != null) {
            try {
                if (!data.isBlank()) {
                    WholeJson.read(data);
                }
                body = JSON.readTree(data);
            } catch (Exception notJson) {
                body = data;
            }
        }
        map.put("data", body);
        return map;
    }

    /** The {@code ecauth} value for an event, when this application signs (ProducerSigning); null otherwise. */
    public static String sign(Map<String, Object> signed, Initiator user) {
        var signing = ProducerSigning.current();
        return signing == null ? null : signing.signFor(signed, user);
    }
}
