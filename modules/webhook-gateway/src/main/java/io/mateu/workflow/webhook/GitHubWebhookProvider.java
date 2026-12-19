package io.mateu.workflow.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * GitHub's webhooks (<a href="https://docs.github.com/webhooks">docs.github.com/webhooks</a>):
 *
 * <ul>
 *   <li>{@code X-Hub-Signature-256} — {@code sha256=<hex HMAC-SHA256 of the body>} under the secret
 *       given to GitHub; required, a delivery without a valid one is answered 401.</li>
 *   <li>The CloudEvents id is a <b>digest of the body</b> — of what GitHub signed. A redelivery has the
 *       same body, so the engine still uses each delivery once; and so does a captured delivery sent again
 *       with another {@code X-GitHub-Delivery}, which a header-based id took for a new event.
 *       {@code X-GitHub-Delivery}, the delivery's GUID, is kept as the {@code githubdelivery} extension.</li>
 *   <li>{@code X-GitHub-Event} — the event name ({@code push}, {@code pull_request}, {@code ping}…),
 *       which with the payload's {@code action} ({@code opened}, {@code closed}…) makes the type:
 *       {@code <typePrefix><event>[.<action>]} — {@code com.github.push},
 *       {@code com.github.pull_request.opened}. A trigger on {@code com.github.pull_request.*} gets
 *       every pull-request action. The event name is a header, and GitHub does not sign headers: the body
 *       cannot say which event it is, so this is the one attribute still taken on trust — a captured body
 *       sent again under another event name keeps its id, and can reach a trigger on that other type once.</li>
 *   <li>The subject, and the record key, is the repository's {@code full_name} when the payload has one
 *       ({@code acme/shop}); the extensions carry {@code githubevent} and, when present,
 *       {@code githubaction}, the repository and the sender's login.</li>
 * </ul>
 */
public class GitHubWebhookProvider implements WebhookDeliveryProvider {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Override
    public WebhookEvent read(String endpointName, WebhookGatewayProperties.Endpoint endpoint, Map<String, String> headers,
                             byte[] body) {
        if (endpoint.getSecret() == null || endpoint.getSecret().isBlank()) {
            throw new WebhookRejectedException(500, "Endpoint '" + endpointName + "' has no secret configured:"
                    + " GitHub webhooks are only accepted signed (workflow.webhooks.endpoints." + endpointName + ".secret).");
        }
        if (!Signatures.matches(endpoint.getSecret(), body, headers.get("x-hub-signature-256"))) {
            throw new WebhookRejectedException(401, "Missing or invalid X-Hub-Signature-256.");
        }
        var event = headers.get("x-github-event");
        if (event == null || event.isBlank()) {
            throw new WebhookRejectedException(400, "Missing X-GitHub-Event header.");
        }
        var delivery = headers.get("x-github-delivery");
        // The signature covers the body alone, so the body is what identifies the event: see the class comment.
        var id = Signatures.sha256Hex(body);
        var text = body == null ? "" : new String(body, StandardCharsets.UTF_8);
        JsonNode payload;
        try {
            payload = text.isBlank() ? JSON.nullNode() : JSON.readTree(text);
        } catch (Exception e) {
            throw new WebhookRejectedException(400, "The body is not JSON: " + e.getMessage());
        }
        var action = text(payload, "action");
        var type = (endpoint.getTypePrefix() == null ? "" : endpoint.getTypePrefix()) + event.trim()
                + (action == null ? "" : "." + action);
        var repository = payload.isObject() && payload.has("repository") ? text(payload.get("repository"), "full_name") : null;
        var sender = payload.isObject() && payload.has("sender") ? text(payload.get("sender"), "login") : null;
        var extensions = new LinkedHashMap<String, String>();
        extensions.put("githubevent", event.trim());
        if (delivery != null && !delivery.isBlank()) {
            extensions.put("githubdelivery", delivery.trim());
        }
        if (action != null) {
            extensions.put("githubaction", action);
        }
        if (repository != null) {
            extensions.put("repository", repository);
        }
        if (sender != null) {
            extensions.put("sender", sender);
        }
        var source = endpoint.getSource() == null || endpoint.getSource().isBlank() ? endpointName : endpoint.getSource();
        return new WebhookEvent(id, source, type, repository, Instant.now().toString(), repository,
                "application/json", text, extensions);
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.isObject()) {
            return null;
        }
        var value = node.get(field);
        return value == null || value.isNull() || !value.isValueNode() ? null : value.asText();
    }
}
