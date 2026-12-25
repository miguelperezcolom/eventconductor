package io.mateu.workflow.webhook;

import io.mateu.workflow.security.console.ConsoleAccess;
import io.mateu.workflow.security.console.FilterChains;
import org.springframework.beans.factory.ListableBeanFactory;

/**
 * Whether a git-import webhook may come in unsigned — no webhook secret configured. A webhook makes the
 * engine clone repositories and replace definitions, so since 2.28.0 an unsigned one is refused with
 * 401 unless the application already decides who gets in, by the same rule as the engine's REST API:
 *
 * <ul>
 *   <li>a Spring Security filter chain covers the request (it has passed the application's
 *       authentication), or</li>
 *   <li>{@code workflow.message-api.allow-anonymous=true} (an isolated deployment).</li>
 * </ul>
 *
 * Each engine module applies it to its own webhook controller.
 */
public final class UnsignedWebhookPolicy {

    /** The property that opens the engine's API, and unsigned webhooks, to anonymous callers. */
    public static final String ALLOW_ANONYMOUS = "workflow.message-api.allow-anonymous";

    private UnsignedWebhookPolicy() {
    }

    /** Whether a Spring Security filter chain covers the webhook request this thread is serving. */
    public static boolean filterChainCoversRequest(ListableBeanFactory beans) {
        return FilterChains.coverCurrentRequest(beans, ConsoleAccess.SECURITY_FILTER_CHAIN);
    }

    /** What a refused unsigned webhook is told; {@code secretProperty} is the module's webhook-secret key. */
    public static String refusal(String secretProperty) {
        return "Unsigned webhook refused: set " + secretProperty + " (and the same secret in the git provider),"
                + " cover this path with a Spring Security filter chain, or set " + ALLOW_ANONYMOUS
                + "=true for an isolated deployment.";
    }
}
