package io.mateu.workflow.integration.credentials.console;

import io.mateu.workflow.integration.credentials.OAuth2Service;

import java.time.Clock;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The consent flows started from the console, until they expire, so the page a creation lands on can offer the
 * link to the provider: the credential itself does not exist until the provider sends the browser back.
 *
 * <p>Held in memory on purpose. The link carries the flow's state, which the engine stores only hashed; keeping
 * it anywhere durable would keep a usable state. On another pod, or after a restart, the page says to start
 * again — the flow can always be started again.
 */
public class PendingConsents {

    private static final int MAX = 1_000;

    private final Map<String, OAuth2Service.AuthorizationStart> byCredential = new ConcurrentHashMap<>();
    private final Clock clock;

    public PendingConsents(Clock clock) {
        this.clock = clock;
    }

    void put(OAuth2Service.AuthorizationStart start) {
        purge();
        if (byCredential.size() < MAX) {
            byCredential.put(start.credential(), start);
        }
    }

    Optional<OAuth2Service.AuthorizationStart> get(String credential) {
        purge();
        return Optional.ofNullable(byCredential.get(credential));
    }

    void forget(String credential) {
        byCredential.remove(credential);
    }

    private void purge() {
        var now = clock.instant();
        byCredential.values().removeIf(start -> start.expiresAt() != null && start.expiresAt().isBefore(now));
    }
}
