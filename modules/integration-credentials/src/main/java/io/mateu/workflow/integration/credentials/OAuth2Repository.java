package io.mateu.workflow.integration.credentials;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Where OAuth2 apps created at runtime and consent flows in progress are kept — memory, or the engine's database
 * ({@code workflow_oauth2_app}, {@code workflow_oauth2_authorization}).
 */
public interface OAuth2Repository {

    /** An app and its sealed client id and secret. */
    record StoredApp(OAuth2App app, SealedSecrets client) {
    }

    /**
     * A consent flow that has been started and not yet completed: what the callback needs to finish it.
     * Kept by the <em>hash</em> of its {@code state}, so a copy of the table cannot complete a flow.
     *
     * @param mode     {@code create} (a new credential) or {@code reauthorize} (an existing one)
     * @param verifier the PKCE code verifier, sealed; null when the app does not use PKCE
     */
    record PendingAuthorization(String stateHash, String credentialName, String app, String mode, String description,
                                List<String> hosts, String scope, String redirectUri, SealedSecrets verifier,
                                String createdBy, Instant createdAt, Instant expiresAt) {

        public PendingAuthorization {
            hosts = hosts == null ? List.of() : List.copyOf(hosts);
        }
    }

    Optional<StoredApp> findApp(String name);

    List<OAuth2App> findAllApps();

    /** Inserts; false when the name is taken. */
    boolean insertApp(StoredApp app);

    void updateApp(StoredApp app);

    void deleteApp(String name);

    void insertAuthorization(PendingAuthorization authorization);

    /**
     * Removes and returns a pending authorization — once: of two concurrent callers with the same state, one gets
     * it and the other nothing, so a state cannot be replayed.
     */
    Optional<PendingAuthorization> takeAuthorization(String stateHash);

    /** Forgets the flows started for an app: it is not the app they were started for any more. */
    void discardAuthorizations(String app);

    /** Forgets the flows that expired before {@code now}. */
    void purgeAuthorizations(Instant now);
}
