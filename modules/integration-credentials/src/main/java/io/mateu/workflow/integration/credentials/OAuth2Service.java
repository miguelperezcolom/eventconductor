package io.mateu.workflow.integration.credentials;

import io.mateu.workflow.analysis.HttpCallRules;
import io.mateu.workflow.worker.api.credentials.CredentialAccess;
import io.mateu.workflow.worker.api.credentials.CredentialUnavailableException;
import lombok.extern.slf4j.Slf4j;

import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * OAuth2 authorization code, on top of the credential store: OAuth2 apps (client registrations), the consent flow
 * that turns a user's consent into an {@code oauth2-authorization-code} credential, and the refresh of its access
 * token — by the engine, and by one node at a time.
 *
 * <p><b>Consent.</b> {@link #startAuthorization} returns the provider's consent URL with a {@code state} (256 random
 * bits, single-use, expiring after {@code authorization-ttl}, kept only as its SHA-256) and a PKCE S256 challenge
 * whose verifier never leaves the engine. The provider redirects the browser to {@code /workflow/oauth2/callback},
 * and {@link #complete} exchanges the code — so a code injected from another flow cannot be redeemed, and a
 * replayed or forged state is refused. A flow is bound to the person who started it: when the callback request
 * carries an identity, it must be theirs.
 *
 * <p><b>Refresh.</b> {@link #access} hands out the stored access token while it has more than a minute to live.
 * Past that, one thread per node, and one node per credential (the store's row lock,
 * {@link CredentialRepository#locked}), refreshes it; the others wait and read what it stored. A rotated refresh
 * token replaces the old one in the same write. A refresh the provider refuses for good ({@code invalid_grant}:
 * the user revoked the app, the token expired) marks the credential {@code NEEDS_REAUTH}: the steps that name it
 * fail at once, without retrying, with a message saying how to re-authorise it. Workers only ever receive the
 * access token.
 */
@Slf4j
public class OAuth2Service implements CredentialService.AuthorizationCode {

    static final String CREATE = "create";
    static final String REAUTHORIZE = "reauthorize";
    public static final String CALLBACK_PATH = "/workflow/oauth2/callback";
    private static final Duration SKEW = Duration.ofSeconds(60);
    private static final String NEVER = "never";
    private static final String APP_AUDIT_PREFIX = "oauth2-app/";
    private static final Set<String> RESERVED_PARAMETERS = Set.of("response_type", "client_id", "redirect_uri", "state",
            "scope", "code_challenge", "code_challenge_method");

    private final CredentialService credentials;
    private final OAuth2Repository repository;
    private final OAuth2TokenEndpoint endpoint;
    private final CredentialsProperties.OAuth2 properties;
    private final Map<String, ConfiguredApp> configured;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Object> refreshLocks = new ConcurrentHashMap<>();
    private volatile Consumer<String> refreshOutcomes = outcome -> { };

    private record ConfiguredApp(OAuth2App app, OAuth2TokenEndpoint.Client client) {
    }

    /** Registers itself with {@code credentials}, which then creates and resolves authorization-code credentials. */
    public OAuth2Service(CredentialService credentials, OAuth2Repository repository, HttpClient http,
                         CredentialsProperties.OAuth2 properties) {
        this.credentials = credentials;
        this.repository = repository;
        this.endpoint = new OAuth2TokenEndpoint(http);
        this.properties = properties == null ? new CredentialsProperties.OAuth2() : properties;
        this.configured = configuredApps(this.properties);
        credentials.authorizationCode(this);
    }

    /** Called with the outcome of every refresh attempt (refreshed, rotated, fresh, needs_reauth, unreachable…). */
    public void onRefresh(Consumer<String> outcomes) {
        this.refreshOutcomes = outcomes == null ? outcome -> { } : outcomes;
    }

    // ------------------------------------------------------------------------------------------- apps

    /** What a new app is made of. The client id and secret go in once and are never returned. */
    public record NewApp(String name, String description, String authorizationUri, String tokenUri, List<String> scopes,
                         Boolean pkce, String clientAuthentication, Map<String, String> authorizationParameters,
                         List<String> hosts, String clientId, String clientSecret) {
        @Override
        public String toString() {
            return "NewApp[" + name + ", " + tokenUri + "]";
        }
    }

    /**
     * What may change on an app; null fields are left as they are. {@code clientSecret} is needed when
     * {@code tokenUri} changes: the client secret is sent there.
     */
    public record AppChanges(String description, String authorizationUri, String tokenUri, List<String> scopes,
                             Boolean pkce, String clientAuthentication, Map<String, String> authorizationParameters,
                             List<String> hosts, String clientId, String clientSecret) {
        public AppChanges(String description, String authorizationUri, String tokenUri, List<String> scopes,
                          Boolean pkce, String clientAuthentication, Map<String, String> authorizationParameters,
                          List<String> hosts) {
            this(description, authorizationUri, tokenUri, scopes, pkce, clientAuthentication, authorizationParameters,
                    hosts, null, null);
        }

        @Override
        public String toString() {
            return "AppChanges[" + description + ", tokenUri=" + tokenUri + "]";
        }
    }

    /** A new client id and/or secret (a null id keeps the current one). */
    public record ClientRotation(String clientId, String clientSecret) {
        @Override
        public String toString() {
            return "ClientRotation[" + clientId + "]";
        }
    }

    public List<OAuth2App> listApps() {
        return Stream.concat(configured.values().stream().map(ConfiguredApp::app), repository.findAllApps().stream())
                .sorted(java.util.Comparator.comparing(OAuth2App::name)).toList();
    }

    public OAuth2App getApp(String name) {
        var config = configured.get(name);
        if (config != null) {
            return config.app();
        }
        return repository.findApp(name).map(OAuth2Repository.StoredApp::app)
                .orElseThrow(() -> CredentialException.NotFound.app(name));
    }

    /** The credentials granted to an app. */
    public List<String> credentialsOf(String app) {
        return credentials.list().stream()
                .filter(c -> c.type() == CredentialType.OAUTH2_AUTHORIZATION_CODE && app.equals(c.settings().get("app")))
                .map(Credential::name).toList();
    }

    public List<CredentialAuditEntry> appAudit(String name, int limit) {
        getApp(name);
        return credentials.repository().auditOf(APP_AUDIT_PREFIX + name, limit <= 0 ? 100 : limit);
    }

    public OAuth2App createApp(NewApp request, String actor) {
        var cipher = credentials.cipher();
        if (request == null) {
            throw new CredentialException.Invalid("No OAuth2 app given.");
        }
        var name = request.name();
        if (name == null || name.length() > 80 || !HttpCallRules.CREDENTIAL_NAME.matcher(name).matches()) {
            throw new CredentialException.Invalid("An OAuth2 app's name is 1–80 letters, digits, '.', '_' or '-',"
                    + " starting with a letter or digit (was '" + name + "').");
        }
        if (configured.containsKey(name)) {
            throw new CredentialException.Conflict("OAuth2 app '" + name + "' is defined in configuration.");
        }
        var now = credentials.clock().instant();
        var app = validated(new OAuth2App(name, request.description(), request.authorizationUri(), request.tokenUri(),
                request.scopes(), request.pkce() == null || request.pkce(), request.clientAuthentication(),
                request.authorizationParameters(), request.hosts(), OAuth2App.STORE, now, actor, now, actor),
                request.clientSecret());
        var client = client(request.clientId(), request.clientSecret());
        if (!repository.insertApp(new OAuth2Repository.StoredApp(app, cipher.seal(APP_AUDIT_PREFIX + name, client)))) {
            throw new CredentialException.Conflict("An OAuth2 app named '" + name + "' already exists.");
        }
        credentials.recordAudit(APP_AUDIT_PREFIX + name, "created", actor, app.tokenUri());
        log.info("OAuth2 app '{}' created by {}", name, actor);
        return app;
    }

    /**
     * Changes an app. Another token endpoint is another place for the client secret — and for the refresh tokens
     * granted to the app — to be sent to: it needs the client secret entered again, and no credential granted to it.
     */
    public OAuth2App updateApp(String name, AppChanges changes, String actor) {
        credentials.cipher();
        var stored = storedApp(name);
        var current = stored.app();
        var c = changes == null ? new AppChanges(null, null, null, null, null, null, null, null) : changes;
        var client = credentials.cipher().open(APP_AUDIT_PREFIX + name, stored.client());
        var moved = c.tokenUri() != null && !c.tokenUri().equals(current.tokenUri());
        if (moved) {
            refuseToMove(name, client.get("clientSecret") != null && blank(c.clientSecret()), actor);
        }
        var secret = blank(c.clientSecret()) ? client.get("clientSecret") : c.clientSecret();
        var updated = validated(new OAuth2App(name, or(c.description(), current.description()),
                or(c.authorizationUri(), current.authorizationUri()), or(c.tokenUri(), current.tokenUri()),
                or(c.scopes(), current.scopes()), c.pkce() == null ? current.pkce() : c.pkce(),
                or(c.clientAuthentication(), current.clientAuthentication()),
                or(c.authorizationParameters(), current.authorizationParameters()), or(c.hosts(), current.hosts()),
                OAuth2App.STORE, current.createdAt(), current.createdBy(), credentials.clock().instant(), actor), secret);
        var entered = !blank(c.clientSecret()) || !blank(c.clientId());
        if (moved) {
            // A consent under way was given for the old endpoint: its code is not for the new one.
            repository.discardAuthorizations(name);
        }
        repository.updateApp(new OAuth2Repository.StoredApp(updated, entered ? credentials.cipher().seal(APP_AUDIT_PREFIX + name,
                client(blank(c.clientId()) ? client.get("clientId") : c.clientId(), secret)) : stored.client()));
        credentials.recordAudit(APP_AUDIT_PREFIX + name, "updated", actor,
                moved ? "token endpoint " + current.tokenUri() + " → " + updated.tokenUri() : null);
        if (entered) {
            credentials.recordAudit(APP_AUDIT_PREFIX + name, "rotated", actor, null);
        }
        return updated;
    }

    private void refuseToMove(String name, boolean secretMissing, String actor) {
        var users = credentialsOf(name);
        if (!users.isEmpty()) {
            credentials.recordAudit(APP_AUDIT_PREFIX + name, "update-refused", actor, "token endpoint changed; credentials " + users);
            throw new CredentialException.Conflict("The token endpoint of OAuth2 app '" + name + "' cannot change while"
                    + " credentials are granted to it (" + String.join(", ", users) + "): their refresh tokens would be"
                    + " sent to the new one. Register another app and authorise them there, or delete them first.");
        }
        if (secretMissing) {
            log.warn("Refused to change the token endpoint of OAuth2 app '{}' without its client secret, asked by {}", name, actor);
            credentials.recordAudit(APP_AUDIT_PREFIX + name, "update-refused", actor, "token endpoint changed without the client secret");
            throw new CredentialException.Invalid("Changing the token endpoint of OAuth2 app '" + name + "' sends its client"
                    + " secret somewhere else, so the secret has to be entered again: send clientSecret together with the"
                    + " change. Nothing was changed.");
        }
    }

    /** Replaces the client secret (and the client id, when given): after the provider rotated it. */
    public OAuth2App rotateClient(String name, ClientRotation rotation, String actor) {
        var cipher = credentials.cipher();
        var stored = storedApp(name);
        var current = cipher.open(APP_AUDIT_PREFIX + name, stored.client());
        var clientId = rotation == null || rotation.clientId() == null ? current.get("clientId") : rotation.clientId();
        var secret = rotation == null ? null : rotation.clientSecret();
        if (secret == null && !stored.app().pkce()) {
            throw new CredentialException.Invalid("A client without a secret (a public client) must use PKCE.");
        }
        var app = stored.app();
        var updated = new OAuth2App(name, app.description(), app.authorizationUri(), app.tokenUri(), app.scopes(),
                app.pkce(), app.clientAuthentication(), app.authorizationParameters(), app.hosts(), OAuth2App.STORE,
                app.createdAt(), app.createdBy(), credentials.clock().instant(), actor);
        repository.updateApp(new OAuth2Repository.StoredApp(updated,
                cipher.seal(APP_AUDIT_PREFIX + name, client(clientId, secret))));
        credentials.recordAudit(APP_AUDIT_PREFIX + name, "rotated", actor, null);
        log.info("OAuth2 app '{}': client rotated by {}", name, actor);
        return updated;
    }

    /** Deletes an app no credential was granted to; otherwise refused with their names. */
    public void deleteApp(String name, String actor) {
        storedApp(name);
        var users = credentialsOf(name);
        if (!users.isEmpty()) {
            credentials.recordAudit(APP_AUDIT_PREFIX + name, "delete-refused", actor, "credentials " + users);
            throw new CredentialException.Conflict("OAuth2 app '" + name + "' has credentials granted to it: "
                    + String.join(", ", users) + ". Delete those first.");
        }
        repository.deleteApp(name);
        credentials.recordAudit(APP_AUDIT_PREFIX + name, "deleted", actor, null);
    }

    // ------------------------------------------------------------------------------------------- consent

    /**
     * A consent flow for a new credential.
     *
     * @param credential the name the credential will have
     * @param hosts      where it may be sent; empty: the app's {@code hosts}
     * @param scopes     the scopes to ask for; empty: the app's {@code scopes}
     */
    public record AuthorizationRequest(String credential, String app, String description, List<String> hosts,
                                       List<String> scopes) {
    }

    /** Where to send the person's browser, and until when the flow can be completed. */
    public record AuthorizationStart(String credential, String app, String authorizationUrl, Instant expiresAt) {
    }

    /**
     * Starts a consent flow for a new {@code oauth2-authorization-code} credential: open {@code authorizationUrl}
     * in a browser, sign in to the provider and consent; the credential exists once the provider has redirected
     * back to the callback.
     *
     * @param requestRedirectUri the callback as reached through the current request; used when
     *                           {@code workflow.credentials.oauth2.redirect-uri} is not set
     */
    public AuthorizationStart startAuthorization(AuthorizationRequest request, String actor, String requestRedirectUri) {
        credentials.cipher();
        if (request == null) {
            throw new CredentialException.Invalid("No authorization given.");
        }
        var name = request.credential();
        if (name == null || !HttpCallRules.CREDENTIAL_NAME.matcher(name).matches()) {
            throw new CredentialException.Invalid("A credential's name is 1–100 letters, digits, '.', '_' or '-',"
                    + " starting with a letter or digit (was '" + name + "').");
        }
        if (credentials.repository().find(name).isPresent()) {
            throw new CredentialException.Conflict("A credential named '" + name + "' already exists: re-authorise it"
                    + " (POST /workflow/api/credentials/" + name + "/reauthorize) or choose another name.");
        }
        if (request.app() == null) {
            throw new CredentialException.Invalid("Name the OAuth2 app to authorise (app).");
        }
        var app = getApp(request.app());
        var hosts = CredentialService.hosts(request.hosts() == null || request.hosts().isEmpty() ? app.hosts() : request.hosts());
        var scopes = request.scopes() == null || request.scopes().isEmpty() ? app.scopes() : scopes(request.scopes());
        return start(name, app, CREATE, request.description(), hosts, String.join(" ", scopes), actor, requestRedirectUri);
    }

    /**
     * Starts a consent flow that renews an existing credential's grant — after {@code NEEDS_REAUTH}, or to change
     * its scopes. The credential keeps working with its current tokens until the flow completes.
     */
    public AuthorizationStart reauthorize(String name, List<String> scopes, String actor, String requestRedirectUri) {
        return reauthorize(name, scopes, null, actor, requestRedirectUri);
    }

    /** {@link #reauthorize(String, List, String, String)}, for other hosts: they are the credential's once the flow completes. */
    public AuthorizationStart reauthorize(String name, List<String> scopes, List<String> hosts, String actor,
                                          String requestRedirectUri) {
        credentials.cipher();
        var credential = credentials.get(name);
        if (credential.type() != CredentialType.OAUTH2_AUTHORIZATION_CODE) {
            throw new CredentialException.Invalid("Credential '" + name + "' is " + credential.type().id()
                    + ", not oauth2-authorization-code: rotate its secrets instead.");
        }
        var app = getApp(credential.settings().get("app"));
        var scope = scopes != null && !scopes.isEmpty() ? String.join(" ", scopes(scopes))
                : credential.settings().getOrDefault("scope", String.join(" ", app.scopes()));
        return start(name, app, REAUTHORIZE, credential.description(),
                hosts == null || hosts.isEmpty() ? credential.hosts() : CredentialService.hosts(hosts), scope, actor,
                requestRedirectUri);
    }

    private AuthorizationStart start(String name, OAuth2App app, String mode, String description, List<String> hosts,
                                     String scope, String actor, String requestRedirectUri) {
        var redirectUri = blank(properties.getRedirectUri()) ? requestRedirectUri : properties.getRedirectUri();
        if (blank(redirectUri)) {
            throw new CredentialException.Invalid("Set workflow.credentials.oauth2.redirect-uri to the engine's public"
                    + " URL + " + CALLBACK_PATH + ".");
        }
        var now = credentials.clock().instant();
        repository.purgeAuthorizations(now);
        var state = randomToken();
        var stateHash = sha256Hex(state);
        String challenge = null;
        SealedSecrets verifier = null;
        if (app.pkce()) {
            var codeVerifier = randomToken();
            challenge = base64Url(sha256(codeVerifier));
            verifier = credentials.cipher().seal("oauth2-authorization/" + stateHash, Map.of("codeVerifier", codeVerifier));
        }
        var expiresAt = now.plus(properties.getAuthorizationTtl() == null ? Duration.ofMinutes(10) : properties.getAuthorizationTtl());
        repository.insertAuthorization(new OAuth2Repository.PendingAuthorization(stateHash, name, app.name(), mode,
                description, hosts, scope, redirectUri, verifier, actor, now, expiresAt));
        var query = new LinkedHashMap<String, String>();
        query.put("response_type", "code");
        query.put("client_id", client(app).clientId());
        query.put("redirect_uri", redirectUri);
        if (!blank(scope)) {
            query.put("scope", scope);
        }
        query.put("state", state);
        if (challenge != null) {
            query.put("code_challenge", challenge);
            query.put("code_challenge_method", "S256");
        }
        app.authorizationParameters().forEach(query::putIfAbsent);
        var url = new StringBuilder(app.authorizationUri()).append(app.authorizationUri().contains("?") ? '&' : '?');
        query.forEach((key, value) -> url.append(encode(key)).append('=').append(encode(value)).append('&'));
        url.setLength(url.length() - 1);
        credentials.recordAudit(name, "authorization-started", actor, app.name() + (blank(scope) ? "" : " [" + scope + "]"));
        return new AuthorizationStart(name, app.name(), url.toString(), expiresAt);
    }

    /** How a consent flow ended, for the callback to tell the browser. */
    public record Completion(String credential, boolean authorized, String error, String message) {
    }

    /**
     * Completes a consent flow from the provider's redirect: checks the state, exchanges the code, and stores the
     * credential (created, or re-authorised: {@code ACTIVE} again). Never throws for what the provider or the
     * browser sent: a refused or broken flow comes back as a {@link Completion} that is not {@code authorized}.
     *
     * @param callerSubject who the callback request is authenticated as, if anyone: it must be who started the flow
     */
    public Completion complete(String state, String code, String error, String errorDescription, String callerSubject) {
        if (blank(state)) {
            return new Completion(null, false, "invalid_request", "The callback has no state.");
        }
        var pending = repository.takeAuthorization(sha256Hex(state)).orElse(null);
        if (pending == null) {
            return new Completion(null, false, "invalid_state", "This authorization is unknown, was already used, or"
                    + " expired. Start it again.");
        }
        var name = pending.credentialName();
        var now = credentials.clock().instant();
        if (now.isAfter(pending.expiresAt())) {
            credentials.recordAudit(name, "authorization-failed", "system", "expired");
            return new Completion(name, false, "expired", "This authorization expired. Start it again.");
        }
        if (callerSubject != null && pending.createdBy() != null && !"api".equals(pending.createdBy())
                && !callerSubject.equals(pending.createdBy())) {
            credentials.recordAudit(name, "authorization-failed", callerSubject, "started by " + pending.createdBy());
            return new Completion(name, false, "wrong_user", "This authorization was started by someone else.");
        }
        if (!blank(error) || blank(code)) {
            var reason = blank(error) ? "no_code" : clean(error);
            credentials.recordAudit(name, "authorization-failed", pending.createdBy(), reason
                    + (blank(errorDescription) ? "" : ": " + clean(errorDescription)));
            return new Completion(name, false, reason, "The provider did not grant access (" + reason + ").");
        }
        OAuth2App app;
        OAuth2TokenEndpoint.Tokens tokens;
        try {
            app = getApp(pending.app());
            var verifier = pending.verifier() == null ? null : credentials.cipher()
                    .open("oauth2-authorization/" + pending.stateHash(), pending.verifier()).get("codeVerifier");
            tokens = endpoint.exchange(app, client(app), code, pending.redirectUri(), verifier);
        } catch (OAuth2TokenEndpoint.Refused | CredentialException e) {
            credentials.recordAudit(name, "authorization-failed", pending.createdBy(), e.getMessage());
            // The browser gets the error code only; the exception's text stays in the audit log.
            var reason = e instanceof OAuth2TokenEndpoint.Refused r ? r.error() : "invalid_app";
            return new Completion(name, false, reason, "The code could not be exchanged (" + reason
                    + "). The credential's audit log has the details.");
        }
        var secrets = secrets(tokens, null, now);
        var scope = blank(tokens.scope()) ? pending.scope() : tokens.scope();
        var settings = new LinkedHashMap<String, String>();
        settings.put("app", app.name());
        if (!blank(scope)) {
            settings.put("scope", scope);
        }
        if (CREATE.equals(pending.mode())) {
            var credential = new Credential(name, CredentialType.OAUTH2_AUTHORIZATION_CODE, pending.description(),
                    pending.hosts(), settings, CredentialStatus.ACTIVE, null, now, pending.createdBy(), now,
                    pending.createdBy(), null);
            if (!credentials.repository().insert(new CredentialRepository.Stored(credential, credentials.cipher().seal(name, secrets)))) {
                credentials.recordAudit(name, "authorization-failed", pending.createdBy(), "name taken meanwhile");
                return new Completion(name, false, "conflict", "A credential named '" + name
                        + "' was created meanwhile; the grant was not stored.");
            }
            credentials.recordAudit(name, "authorized", pending.createdBy(), app.name() + (blank(scope) ? "" : " [" + scope + "]")
                    + (tokens.refreshToken() == null ? "; no refresh token" : ""));
        } else {
            var updated = credentials.repository().locked(name, found -> {
                if (found.isEmpty() || found.get().credential().type() != CredentialType.OAUTH2_AUTHORIZATION_CODE) {
                    return false;
                }
                var current = found.get().credential();
                credentials.repository().update(new CredentialRepository.Stored(new Credential(name, current.type(),
                        current.description(), pending.hosts().isEmpty() ? current.hosts() : pending.hosts(), settings,
                        CredentialStatus.ACTIVE, null,
                        current.createdAt(), current.createdBy(), now, pending.createdBy(), current.lastUsedAt()),
                        credentials.cipher().seal(name, secrets)));
                return true;
            });
            if (!updated) {
                credentials.recordAudit(name, "authorization-failed", pending.createdBy(), "credential gone meanwhile");
                return new Completion(name, false, "gone", "Credential '" + name + "' no longer exists.");
            }
            credentials.recordAudit(name, "reauthorized", pending.createdBy(), app.name() + (blank(scope) ? "" : " [" + scope + "]"));
        }
        log.info("Credential '{}' authorised through OAuth2 app '{}' by {}", name, app.name(), pending.createdBy());
        return new Completion(name, true, null, "Credential '" + name + "' is authorised.");
    }

    // ------------------------------------------------------------------------------------------- tokens

    @Override
    public void checkApp(String app) {
        if (app == null) {
            throw new CredentialException.Invalid("Name the OAuth2 app (settings.app).");
        }
        if (!configured.containsKey(app) && repository.findApp(app).isEmpty()) {
            throw new CredentialException.Invalid("There is no OAuth2 app named '" + app + "'.");
        }
    }

    @Override
    public CredentialAccess access(Credential credential, Map<String, String> secrets) {
        if (usable(secrets, credentials.clock().instant())) {
            return bearer(credential, secrets);
        }
        var name = credential.name();
        RefreshOutcome outcome;
        synchronized (refreshLocks.computeIfAbsent(name, key -> new Object())) {
            outcome = credentials.repository().locked(name, this::refreshLocked);
        }
        refreshOutcomes.accept(outcome.metric());
        if (outcome.failure() != null) {
            throw outcome.failure();
        }
        return outcome.access();
    }

    private record RefreshOutcome(CredentialAccess access, CredentialUnavailableException failure, String metric) {
        static RefreshOutcome ok(CredentialAccess access, String metric) {
            return new RefreshOutcome(access, null, metric);
        }

        static RefreshOutcome failed(CredentialUnavailableException failure, String metric) {
            return new RefreshOutcome(null, failure, metric);
        }
    }

    /** Under the credential's lock: whatever this writes is committed when it returns, whatever it returns. */
    private RefreshOutcome refreshLocked(Optional<CredentialRepository.Stored> found) {
        if (found.isEmpty()) {
            return RefreshOutcome.failed(new CredentialUnavailableException("UNKNOWN", "a credential was deleted while"
                    + " it was being refreshed"), "unknown");
        }
        var stored = found.get();
        var credential = stored.credential();
        var name = credential.name();
        if (credential.status() != CredentialStatus.ACTIVE) {
            return RefreshOutcome.failed(CredentialService.unavailable(credential), credential.status().name().toLowerCase());
        }
        var now = credentials.clock().instant();
        Map<String, String> secrets;
        try {
            secrets = credentials.cipher().open(name, stored.secrets());
        } catch (CredentialException.Unreadable e) {
            return RefreshOutcome.failed(new CredentialUnavailableException("UNREADABLE", e.getMessage(), e), "unreadable");
        }
        if (usable(secrets, now)) {
            // Another thread or node refreshed it while this one waited for the lock.
            return RefreshOutcome.ok(bearer(credential, secrets), "fresh");
        }
        var refreshToken = secrets.get("refreshToken");
        if (refreshToken == null) {
            return needsReauth(stored, "its access token expired and the provider gave no refresh token");
        }
        OAuth2App app;
        OAuth2TokenEndpoint.Client client;
        try {
            app = getApp(credential.settings().get("app"));
            client = client(app);
        } catch (CredentialException e) {
            return RefreshOutcome.failed(new CredentialUnavailableException("UNKNOWN_APP", "credential '" + name
                    + "': its OAuth2 app '" + credential.settings().get("app") + "' is missing or unreadable ("
                    + e.getMessage() + ")"), "unknown_app");
        }
        OAuth2TokenEndpoint.Tokens tokens;
        try {
            tokens = endpoint.refresh(app, client, refreshToken);
        } catch (OAuth2TokenEndpoint.Refused refused) {
            if (refused.permanent()) {
                var current = credentials.repository().find(name);
                if (!current.map(CredentialRepository.Stored::secrets).equals(Optional.of(stored.secrets()))
                        || !client.equals(currentClient(app.name()))) {
                    // Not what was refused: the app's client was changed meanwhile, or a node of 2.60.0 or earlier,
                    // which takes no lock on MongoDB, refreshed the credential.
                    return refreshLocked(current);
                }
                return needsReauth(stored, "the provider refused its refresh token: " + refused.getMessage());
            }
            var expiresAt = expiresAt(secrets);
            if (secrets.get("accessToken") != null && (expiresAt == null || now.isBefore(expiresAt))) {
                log.warn("Credential '{}': refresh failed ({}); its access token is still valid, using it", name,
                        refused.getMessage());
                return RefreshOutcome.ok(bearer(credential, secrets), "refresh_failed_token_valid");
            }
            return RefreshOutcome.failed(new CredentialUnavailableException("UNREACHABLE", "credential '" + name
                    + "': its access token expired and could not be refreshed: " + refused.getMessage()
                    + " (retried)", refused), "unreachable");
        }
        var renewed = secrets(tokens, refreshToken, now);
        var rotated = tokens.refreshToken() != null && !tokens.refreshToken().equals(refreshToken);
        var settings = credential.settings();
        if (!blank(tokens.scope()) && !tokens.scope().equals(settings.get("scope"))) {
            var changed = new LinkedHashMap<>(settings);
            changed.put("scope", tokens.scope());
            settings = changed;
        }
        var updated = new Credential(name, credential.type(), credential.description(), credential.hosts(), settings,
                credential.status(), credential.statusReason(), credential.createdAt(), credential.createdBy(),
                credential.updatedAt(), credential.updatedBy(), credential.lastUsedAt());
        credentials.repository().update(new CredentialRepository.Stored(updated, credentials.cipher().seal(name, renewed)));
        credentials.recordAudit(name, "refreshed", "system", rotated ? "refresh token rotated" : null);
        log.debug("Credential '{}' refreshed{}", name, rotated ? " (refresh token rotated)" : "");
        return RefreshOutcome.ok(bearer(updated, renewed), rotated ? "rotated" : "refreshed");
    }

    private OAuth2TokenEndpoint.Client currentClient(String app) {
        try {
            return client(getApp(app));
        } catch (CredentialException gone) {
            return null;
        }
    }

    private RefreshOutcome needsReauth(CredentialRepository.Stored stored, String reason) {
        var credential = stored.credential();
        var marked = credential.withStatus(CredentialStatus.NEEDS_REAUTH, reason, credentials.clock().instant(), "system");
        credentials.repository().update(new CredentialRepository.Stored(marked, stored.secrets()));
        credentials.recordAudit(credential.name(), "needs-reauth", "system", reason);
        log.warn("Credential '{}' needs re-authorisation: {}", credential.name(), reason);
        return RefreshOutcome.failed(CredentialService.unavailable(marked), "needs_reauth");
    }

    private boolean usable(Map<String, String> secrets, Instant now) {
        if (secrets.get("accessToken") == null) {
            return false;
        }
        var refreshAt = secrets.get("refreshAt");
        if (refreshAt != null) {
            return now.isBefore(Instant.parse(refreshAt));
        }
        var expiresAt = secrets.get("expiresAt");
        if (expiresAt == null) {
            // Imported: with a refresh token, refresh once to learn the expiry; without one, all there is is this token.
            return !secrets.containsKey("refreshToken");
        }
        return NEVER.equals(expiresAt) || now.isBefore(Instant.parse(expiresAt).minus(SKEW));
    }

    private static Instant expiresAt(Map<String, String> secrets) {
        var value = secrets.get("expiresAt");
        return value == null || NEVER.equals(value) ? null : Instant.parse(value);
    }

    private static CredentialAccess bearer(Credential credential, Map<String, String> secrets) {
        return CredentialAccess.bearer(credential.name(), secrets.get("accessToken"), credential.hosts(), expiresAt(secrets));
    }

    /** What is sealed: the tokens, the access token's expiry and when to refresh it. A refresh that rotates nothing keeps the old refresh token. */
    private static Map<String, String> secrets(OAuth2TokenEndpoint.Tokens tokens, String previousRefreshToken, Instant now) {
        var secrets = new LinkedHashMap<String, String>();
        secrets.put("accessToken", tokens.accessToken());
        var refresh = tokens.refreshToken() != null ? tokens.refreshToken() : previousRefreshToken;
        if (refresh != null) {
            secrets.put("refreshToken", refresh);
        }
        if (tokens.expiresIn() == null) {
            secrets.put("expiresAt", NEVER);
        } else {
            var lifetime = tokens.expiresIn();
            secrets.put("expiresAt", now.plusSeconds(lifetime).toString());
            // A minute before it expires — or half-way, for a token that lives less than two minutes, so a short-lived
            // token is not refreshed on every use.
            secrets.put("refreshAt", now.plusSeconds(Math.max(lifetime - SKEW.toSeconds(), lifetime / 2)).toString());
        }
        return secrets;
    }

    // ------------------------------------------------------------------------------------------- helpers

    private OAuth2Repository.StoredApp storedApp(String name) {
        if (configured.containsKey(name)) {
            throw new CredentialException.Conflict("OAuth2 app '" + name + "' is defined in configuration"
                    + " (workflow.credentials.oauth2.apps): change it there.");
        }
        return repository.findApp(name).orElseThrow(() -> CredentialException.NotFound.app(name));
    }

    private OAuth2TokenEndpoint.Client client(OAuth2App app) {
        var config = configured.get(app.name());
        if (config != null) {
            return config.client();
        }
        var stored = storedApp(app.name());
        var opened = credentials.cipher().open(APP_AUDIT_PREFIX + app.name(), stored.client());
        return new OAuth2TokenEndpoint.Client(opened.get("clientId"), opened.get("clientSecret"));
    }

    private static Map<String, String> client(String clientId, String clientSecret) {
        if (blank(clientId)) {
            throw new CredentialException.Invalid("An OAuth2 app needs its clientId.");
        }
        var client = new LinkedHashMap<String, String>();
        client.put("clientId", clientId);
        if (!blank(clientSecret)) {
            client.put("clientSecret", clientSecret);
        }
        return client;
    }

    private static OAuth2App validated(OAuth2App app, String clientSecret) {
        if (blank(app.authorizationUri()) || blank(app.tokenUri())) {
            throw new CredentialException.Invalid("OAuth2 app '" + app.name() + "' needs authorizationUri and tokenUri.");
        }
        CredentialService.secureEndpoint(app.authorizationUri(), "authorizationUri", "users sign in there");
        CredentialService.secureEndpoint(app.tokenUri(), "tokenUri", "the client secret and tokens are sent to it");
        if (!Set.of("basic", "post").contains(app.clientAuthentication())) {
            throw new CredentialException.Invalid("clientAuthentication is basic or post (was '" + app.clientAuthentication() + "').");
        }
        if (blank(clientSecret) && !app.pkce()) {
            throw new CredentialException.Invalid("A client without a secret (a public client) must use PKCE.");
        }
        for (var key : app.authorizationParameters().keySet()) {
            if (RESERVED_PARAMETERS.contains(key)) {
                throw new CredentialException.Invalid("authorizationParameters may not set '" + key + "': the engine sets it.");
            }
        }
        scopes(app.scopes());
        var hosts = app.hosts().isEmpty() ? List.<String>of() : CredentialService.hosts(app.hosts());
        return new OAuth2App(app.name(), app.description(), app.authorizationUri(), app.tokenUri(), app.scopes(), app.pkce(),
                app.clientAuthentication(), app.authorizationParameters(), hosts, app.source(), app.createdAt(),
                app.createdBy(), app.updatedAt(), app.updatedBy());
    }

    private static List<String> scopes(List<String> scopes) {
        var out = new ArrayList<String>();
        for (var scope : scopes == null ? List.<String>of() : scopes) {
            if (scope == null || scope.isBlank() || !scope.strip().matches("[\\x21\\x23-\\x5B\\x5D-\\x7E]+")) {
                throw new CredentialException.Invalid("'" + scope + "' is not an OAuth2 scope (RFC 6749 §3.3: no spaces"
                        + " or quotes).");
            }
            out.add(scope.strip());
        }
        return out;
    }

    private static Map<String, ConfiguredApp> configuredApps(CredentialsProperties.OAuth2 properties) {
        var apps = new LinkedHashMap<String, ConfiguredApp>();
        properties.getApps().forEach((name, config) -> {
            try {
                var app = validated(new OAuth2App(name, config.getDescription(), config.getAuthorizationUri(),
                        config.getTokenUri(), config.getScopes(), config.isPkce(), config.getClientAuthentication(),
                        config.getAuthorizationParameters(), config.getHosts(), OAuth2App.CONFIGURATION, null, null,
                        null, null), config.getClientSecret());
                if (blank(config.getClientId())) {
                    throw new CredentialException.Invalid("client-id is missing.");
                }
                apps.put(name, new ConfiguredApp(app, new OAuth2TokenEndpoint.Client(config.getClientId(),
                        blank(config.getClientSecret()) ? null : config.getClientSecret())));
            } catch (CredentialException.Invalid e) {
                throw new IllegalStateException("workflow.credentials.oauth2.apps." + name + ": " + e.getMessage(), e);
            }
        });
        return Map.copyOf(apps);
    }

    private String randomToken() {
        var bytes = new byte[32];
        random.nextBytes(bytes);
        return base64Url(bytes);
    }

    static String sha256Hex(String value) {
        return HexFormat.of().formatHex(sha256(value));
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String base64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String clean(String text) {
        var flat = text.replaceAll("[^\\x20-\\x7E]", " ");
        return flat.length() > 200 ? flat.substring(0, 200) + "…" : flat;
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static <T> T or(T value, T fallback) {
        return value == null ? fallback : value;
    }
}
