package io.mateu.workflow.integration.credentials;

import io.mateu.workflow.analysis.HttpCallRules;
import io.mateu.workflow.worker.api.credentials.CredentialAccess;
import io.mateu.workflow.worker.api.credentials.CredentialUnavailableException;
import lombok.extern.slf4j.Slf4j;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The credential store: create, update, rotate, disable, delete — each audited — and {@link #access}, which
 * turns a stored credential into headers-ready material for one call.
 *
 * <p>Secrets go in and never come out again over the API: what is returned is a {@link Credential}, which has
 * none. Only {@link #access} opens them, for a worker, and then only as the material a request needs.
 */
@Slf4j
public class CredentialService {

    private static final Pattern HOST = Pattern.compile("(\\*\\.)?[A-Za-z0-9]([A-Za-z0-9-]{0,62}[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,62}[A-Za-z0-9])?)*");
    private static final Duration TOUCH_EVERY = Duration.ofMinutes(1);

    private final CredentialRepository repository;
    private final CredentialCipher cipher;
    private final Function<String, List<String>> definitionsUsing;
    private final ClientCredentialsTokens tokens;
    private final Clock clock;
    private volatile AuthorizationCode authorizationCode;

    /**
     * What {@code oauth2-authorization-code} credentials need from the OAuth2 side ({@link OAuth2Service}): their
     * app checked, and their access token — refreshed by the engine when it is about to expire.
     */
    interface AuthorizationCode {
        void checkApp(String app);

        CredentialAccess access(Credential credential, Map<String, String> secrets);
    }

    /** Plugs in OAuth2 authorization-code support; without it such credentials cannot be created or used. */
    void authorizationCode(AuthorizationCode authorizationCode) {
        this.authorizationCode = authorizationCode;
    }

    /**
     * @param cipher           null when no master key is configured: the store is disabled — listing works,
     *                         nothing can be created or resolved
     * @param definitionsUsing credential name → ids of the definitions that name it (refuses a delete)
     */
    public CredentialService(CredentialRepository repository, CredentialCipher cipher,
                             Function<String, List<String>> definitionsUsing, java.net.http.HttpClient tokenClient,
                             Clock clock) {
        this.repository = repository;
        this.cipher = cipher;
        this.definitionsUsing = definitionsUsing == null ? name -> List.of() : definitionsUsing;
        this.tokens = new ClientCredentialsTokens(tokenClient, clock);
        this.clock = clock;
    }

    /** Whether credentials can be created and used (a master key is configured). */
    public boolean enabled() {
        return cipher != null;
    }

    /** What a new credential is made of. {@code secrets} are the type's secret fields, in clear, once. */
    public record NewCredential(String name, String type, String description, List<String> hosts,
                                Map<String, String> settings, Map<String, String> secrets) {
        @Override
        public String toString() {
            return "NewCredential[" + name + ", " + type + ", hosts=" + hosts + "]";
        }
    }

    /**
     * What may change on an existing credential; null fields are left as they are. {@code secrets} — all of the
     * type's, in clear — are needed when the change says where the secret goes: other hosts, another token endpoint.
     */
    public record CredentialChanges(String description, List<String> hosts, Map<String, String> settings,
                                    Map<String, String> secrets) {
        public CredentialChanges(String description, List<String> hosts, Map<String, String> settings) {
            this(description, hosts, settings, null);
        }

        @Override
        public String toString() {
            return "CredentialChanges[" + description + ", hosts=" + hosts + ", settings=" + settings + ", secrets="
                    + (secrets == null ? "" : secrets.keySet()) + "]";
        }
    }

    public List<Credential> list() {
        return repository.findAll();
    }

    public Credential get(String name) {
        return repository.find(name).map(CredentialRepository.Stored::credential)
                .orElseThrow(() -> new CredentialException.NotFound(name));
    }

    public List<CredentialAuditEntry> audit(String name, int limit) {
        get(name);
        return repository.auditOf(name, limit <= 0 ? 100 : limit);
    }

    /** The definitions that name a credential. */
    public List<String> usedBy(String name) {
        return definitionsUsing.apply(name);
    }

    public Credential create(NewCredential request, String actor) {
        requireEnabled();
        if (request == null) {
            throw new CredentialException.Invalid("No credential given.");
        }
        var name = request.name();
        if (name == null || !HttpCallRules.CREDENTIAL_NAME.matcher(name).matches()) {
            throw new CredentialException.Invalid("A credential's name is 1–100 letters, digits, '.', '_' or '-',"
                    + " starting with a letter or digit (was '" + name + "').");
        }
        var type = CredentialType.of(request.type());
        var hosts = hosts(request.hosts());
        var settings = settings(type, request.settings());
        var secrets = secrets(type, request.secrets(), true);
        checkAuthorizationCode(type, settings, secrets);
        var now = clock.instant();
        var credential = new Credential(name, type, request.description(), hosts, settings, CredentialStatus.ACTIVE,
                null, now, actor, now, actor, null);
        if (!repository.insert(new CredentialRepository.Stored(credential, cipher.seal(name, secrets)))) {
            throw new CredentialException.Conflict("A credential named '" + name + "' already exists.");
        }
        audit(name, "created", actor, type.id() + " for " + hosts);
        log.info("Credential '{}' ({}) created by {} for hosts {}", name, type.id(), actor, hosts);
        return credential;
    }

    /**
     * Changes a credential. The secret stays as it is — unless the change sends it somewhere else (other hosts,
     * another token endpoint): then it has to be entered again. Whoever may edit a credential could otherwise point
     * a secret they cannot read at a server of theirs and read it there.
     *
     * @throws CredentialException.Invalid the destination changes and the secrets were not given
     */
    public Credential update(String name, CredentialChanges changes, String actor) {
        requireEnabled();
        var edit = repository.locked(name, found -> edited(name, found, changes, actor));
        if (edit.refusedMove() != null) {
            log.warn("Refused to change the {} of credential '{}' without its secret, asked by {}", edit.refusedMove(), name, actor);
            audit(name, "update-refused", actor, edit.refusedMove() + " changed without the secret");
            throw new CredentialException.Invalid(secretNeeded(edit.before(), edit.refusedMove()));
        }
        tokens.invalidate(name);
        var before = edit.before().hosts();
        var after = edit.after().hosts();
        audit(name, "updated", actor, after.equals(before) ? null : "hosts " + before + " → " + after);
        if (edit.rotated()) {
            audit(name, "rotated", actor, null);
        }
        return edit.after();
    }

    /** What an update did; {@code refusedMove}: what it would have moved without the secret, and then nothing was done. */
    private record Edit(Credential before, Credential after, boolean rotated, String refusedMove) {
    }

    /** Under the credential's lock: a token refreshed since the caller read the credential is not written over. */
    private Edit edited(String name, java.util.Optional<CredentialRepository.Stored> found, CredentialChanges changes, String actor) {
        var stored = found.orElseThrow(() -> new CredentialException.NotFound(name));
        var current = stored.credential();
        var hosts = changes == null || changes.hosts() == null ? current.hosts() : hosts(changes.hosts());
        var settings = changes == null || changes.settings() == null ? current.settings()
                : settings(current.type(), changes.settings());
        if (current.type() == CredentialType.OAUTH2_AUTHORIZATION_CODE
                && !java.util.Objects.equals(settings.get("app"), current.settings().get("app"))) {
            throw new CredentialException.Invalid("An oauth2-authorization-code credential's app cannot change: its"
                    + " tokens were granted to that app. Authorise a new credential instead.");
        }
        var typed = secrets(current.type(), changes == null ? null : changes.secrets(), false);
        var moved = moved(current, hosts, settings);
        if (moved != null && typed.isEmpty()) {
            return new Edit(current, current, false, moved);
        }
        var sealed = stored.secrets();
        if (!typed.isEmpty()) {
            typed = secrets(current.type(), typed, true);
            checkAuthorizationCode(current.type(), settings, typed);
            sealed = cipher.seal(name, typed);
        }
        var description = changes == null || changes.description() == null ? current.description() : changes.description();
        var now = clock.instant();
        var renewed = !typed.isEmpty() && current.status() == CredentialStatus.NEEDS_REAUTH;
        var updated = new Credential(name, current.type(), description, hosts, settings,
                renewed ? CredentialStatus.ACTIVE : current.status(), renewed ? null : current.statusReason(),
                current.createdAt(), current.createdBy(), now, actor, current.lastUsedAt());
        repository.update(new CredentialRepository.Stored(updated, sealed));
        return new Edit(current, updated, !typed.isEmpty(), null);
    }

    /** What of where the secret is sent a change alters, or null when it goes where it went (in whatever order they are listed). */
    private static String moved(Credential current, List<String> hosts, Map<String, String> settings) {
        if (!new java.util.HashSet<>(hosts).equals(new java.util.HashSet<>(current.hosts()))) {
            return "hosts";
        }
        return java.util.Objects.equals(settings.get("tokenUri"), current.settings().get("tokenUri")) ? null : "token endpoint";
    }

    private static String secretNeeded(Credential credential, String moved) {
        var type = credential.type();
        var how = type == CredentialType.OAUTH2_AUTHORIZATION_CODE
                ? "authorise it again for the new hosts (POST /workflow/api/credentials/" + credential.name()
                        + "/reauthorize with \"hosts\"), or send its refreshToken in secrets"
                : "enter " + type.requiredSecrets() + " together with the change (secrets, or the secret fields of the form)";
        return "Changing the " + moved + " of credential '" + credential.name() + "' sends its secret somewhere else, so"
                + " the secret has to be entered again: " + how + ". Nothing was changed.";
    }

    /** Replaces the secrets — every secret field of the type — and re-seals them under the active key. */
    public Credential rotate(String name, Map<String, String> secrets, String actor) {
        requireEnabled();
        var updated = repository.locked(name, found -> {
            var current = found.orElseThrow(() -> new CredentialException.NotFound(name)).credential();
            var given = secrets(current.type(), secrets, true);
            checkAuthorizationCode(current.type(), current.settings(), given);
            var renewed = new Credential(name, current.type(), current.description(), current.hosts(), current.settings(),
                    current.status() == CredentialStatus.NEEDS_REAUTH ? CredentialStatus.ACTIVE : current.status(),
                    current.status() == CredentialStatus.NEEDS_REAUTH ? null : current.statusReason(),
                    current.createdAt(), current.createdBy(), clock.instant(), actor, current.lastUsedAt());
            repository.update(new CredentialRepository.Stored(renewed, cipher.seal(name, given)));
            return renewed;
        });
        tokens.invalidate(name);
        audit(name, "rotated", actor, null);
        log.info("Credential '{}' rotated by {}", name, actor);
        return updated;
    }

    public Credential disable(String name, String reason, String actor) {
        return setStatus(name, CredentialStatus.DISABLED, reason, actor, "disabled");
    }

    public Credential enable(String name, String actor) {
        return setStatus(name, CredentialStatus.ACTIVE, null, actor, "enabled");
    }

    /** Marks a credential as needing a person (a refresh failed for good): steps that name it fail at once. */
    public Credential needsReauth(String name, String reason) {
        return setStatus(name, CredentialStatus.NEEDS_REAUTH, reason, "system", "needs-reauth");
    }

    /** Deletes a credential no definition names; one in use is refused with the list of those that do. */
    public void delete(String name, String actor) {
        stored(name);
        var users = usedBy(name);
        if (!users.isEmpty()) {
            audit(name, "delete-refused", actor, "used by " + users);
            throw new CredentialException.Conflict("Credential '" + name + "' is used by " + String.join(", ", users)
                    + ": change those definitions first.");
        }
        repository.locked(name, found -> {
            repository.delete(name);
            return null;
        });
        tokens.invalidate(name);
        audit(name, "deleted", actor, null);
        log.info("Credential '{}' deleted by {}", name, actor);
    }

    /**
     * The material for one call: opened, an OAuth2 token fetched if the type needs one, and the use recorded.
     *
     * @throws CredentialUnavailableException unknown, disabled, needing re-authorisation, store disabled, or
     *                                        a token endpoint that refuses or cannot be reached
     */
    public CredentialAccess access(String name) {
        if (cipher == null) {
            throw new CredentialUnavailableException("STORE_DISABLED", "credential '" + name
                    + "': the credential store is disabled (no workflow.credentials.master-key)");
        }
        var stored = repository.find(name).orElseThrow(() -> new CredentialUnavailableException("UNKNOWN",
                "credential '" + name + "' does not exist (create it under Workflow → Credentials or"
                        + " POST /workflow/api/credentials)"));
        var credential = stored.credential();
        if (credential.status() != CredentialStatus.ACTIVE) {
            audit(name, "use-denied", "system", credential.status().name());
            throw unavailable(credential);
        }
        Map<String, String> secrets;
        try {
            secrets = cipher.open(name, stored.secrets());
        } catch (CredentialException.Unreadable e) {
            throw new CredentialUnavailableException("UNREADABLE", e.getMessage(), e);
        }
        var settings = credential.settings();
        var hosts = credential.hosts();
        CredentialAccess access = switch (credential.type()) {
            case BASIC -> CredentialAccess.basic(name, secrets.get("username"), secrets.get("password"), hosts);
            case BEARER -> CredentialAccess.bearer(name, secrets.get("token"), hosts, null);
            case API_KEY -> CredentialAccess.apiKey(name, settings.get("header"), secrets.get("value"), settings.get("in"), hosts);
            case OAUTH2_CLIENT_CREDENTIALS -> {
                ClientCredentialsTokens.Token token;
                try {
                    token = tokens.token(name, settings.get("tokenUri"), secrets.get("clientId"),
                            secrets.get("clientSecret"), settings.get("scope"));
                } catch (CredentialUnavailableException e) {
                    if ("TOKEN_REFUSED".equals(e.reason()) && !refused(stored, e.getMessage())) {
                        yield access(name); // changed while the endpoint answered: what it refused is not there any more
                    }
                    throw e;
                }
                yield CredentialAccess.bearer(name, token.value(), hosts, token.expiresAt());
            }
            case OAUTH2_AUTHORIZATION_CODE -> {
                var oauth2 = authorizationCode;
                if (oauth2 == null) {
                    throw new CredentialUnavailableException("UNSUPPORTED", "credential '" + name
                            + "': OAuth2 authorization-code support is not configured");
                }
                yield oauth2.access(credential, secrets);
            }
        };
        var now = clock.instant();
        if (credential.lastUsedAt() == null || credential.lastUsedAt().plus(TOUCH_EVERY).isBefore(now)) {
            repository.touch(name, now);
        }
        return access;
    }

    /**
     * Why a credential that is not {@code ACTIVE} cannot be used — the message the step that names it fails with,
     * and so what its incident shows: what happened, and what a person does about it.
     */
    static CredentialUnavailableException unavailable(Credential credential) {
        var name = credential.name();
        var reason = credential.statusReason() == null ? "" : " (" + credential.statusReason() + ")";
        if (credential.status() == CredentialStatus.NEEDS_REAUTH) {
            var fix = credential.type() == CredentialType.OAUTH2_AUTHORIZATION_CODE
                    ? "re-authorise it (POST /workflow/api/credentials/" + name + "/reauthorize, then open the"
                    + " authorizationUrl it returns)"
                    : "rotate its secrets (PUT /workflow/api/credentials/" + name + "/secrets)";
            return new CredentialUnavailableException("NEEDS_REAUTH", "credential '" + name + "' needs re-authorisation"
                    + reason + ": " + fix + ", then retry the step");
        }
        return new CredentialUnavailableException(credential.status().name(), "credential '" + name + "' is "
                + credential.status().name().toLowerCase().replace('_', '-') + reason);
    }

    // ------------------------------------------------------------------------------------- for OAuth2Service

    CredentialRepository repository() {
        return repository;
    }

    CredentialCipher cipher() {
        requireEnabled();
        return cipher;
    }

    Clock clock() {
        return clock;
    }

    void recordAudit(String name, String action, String actor, String detail) {
        audit(name, action, actor, detail);
    }

    // ------------------------------------------------------------------------------------- helpers

    private void checkAuthorizationCode(CredentialType type, Map<String, String> settings, Map<String, String> secrets) {
        if (type != CredentialType.OAUTH2_AUTHORIZATION_CODE) {
            return;
        }
        var oauth2 = authorizationCode;
        if (oauth2 == null) {
            throw new CredentialException.Invalid("OAuth2 authorization-code support is not configured.");
        }
        oauth2.checkApp(settings.get("app"));
        if (!secrets.containsKey("refreshToken") && !secrets.containsKey("accessToken")) {
            throw new CredentialException.Invalid("An imported oauth2-authorization-code credential needs a refreshToken"
                    + " (or at least an accessToken) in secrets. To authorise a new one, start a consent flow:"
                    + " POST /workflow/api/oauth2/authorizations.");
        }
    }

    private Credential setStatus(String name, CredentialStatus status, String reason, String actor, String action) {
        var updated = repository.locked(name, found -> {
            var stored = found.orElseThrow(() -> new CredentialException.NotFound(name));
            var changed = stored.credential().withStatus(status, reason, clock.instant(), actor);
            repository.update(new CredentialRepository.Stored(changed, stored.secrets()));
            return changed;
        });
        tokens.invalidate(name);
        audit(name, action, actor, reason);
        return updated;
    }

    /**
     * Marks {@code used} as needing a person: the token endpoint refused it. Not when the credential is another by
     * now (rotated, disabled, deleted while the endpoint answered): the refusal says nothing about that one.
     *
     * @return whether it was marked
     */
    private boolean refused(CredentialRepository.Stored used, String reason) {
        var name = used.credential().name();
        boolean marked = repository.locked(name, found -> {
            var same = found.filter(now -> now.credential().status() == CredentialStatus.ACTIVE
                    && now.secrets().equals(used.secrets())
                    && now.credential().settings().equals(used.credential().settings()));
            same.ifPresent(now -> repository.update(new CredentialRepository.Stored(now.credential()
                    .withStatus(CredentialStatus.NEEDS_REAUTH, reason, clock.instant(), "system"), now.secrets())));
            return same.isPresent();
        });
        if (marked) {
            tokens.invalidate(name);
            audit(name, "needs-reauth", "system", reason);
        }
        return marked;
    }

    private CredentialRepository.Stored stored(String name) {
        return repository.find(name).orElseThrow(() -> new CredentialException.NotFound(name));
    }

    private void requireEnabled() {
        if (cipher == null) {
            throw new CredentialException.StoreDisabled();
        }
    }

    private void audit(String name, String action, String actor, String detail) {
        repository.audit(new CredentialAuditEntry(UUID.randomUUID().toString(), name, action, actor, clock.instant(), detail));
    }

    static List<String> hosts(List<String> hosts) {
        if (hosts == null || hosts.isEmpty()) {
            throw new CredentialException.Invalid("A credential must list the hosts it may be sent to (exact names or"
                    + " *.suffix): a credential with no hosts could be sent anywhere a definition points.");
        }
        var out = new ArrayList<String>();
        for (var host : hosts) {
            var trimmed = host == null ? "" : host.strip().toLowerCase();
            // 253 is the longest DNS name; the length check also keeps the pattern from recursing deep
            if (trimmed.equals("*") || trimmed.length() > 255 || !HOST.matcher(trimmed).matches()) {
                throw new CredentialException.Invalid("'" + host + "' is not a host name or a *.suffix pattern.");
            }
            out.add(trimmed);
        }
        return List.copyOf(out);
    }

    private static Map<String, String> settings(CredentialType type, Map<String, String> given) {
        var settings = new LinkedHashMap<String, String>();
        if (given != null) {
            given.forEach((key, value) -> {
                if (!type.settings().contains(key)) {
                    throw new CredentialException.Invalid("'" + key + "' is not a setting of a " + type.id()
                            + " credential" + (type.secrets().contains(key) ? " (it is a secret: send it in secrets)" : "")
                            + "; settings: " + type.settings());
                }
                if (value != null && !value.isBlank()) {
                    settings.put(key, value.strip());
                }
            });
        }
        if (type == CredentialType.API_KEY) {
            var in = settings.getOrDefault("in", "header");
            if (!in.equals("header") && !in.equals("query")) {
                throw new CredentialException.Invalid("An api-key credential's 'in' is header or query (was '" + in + "').");
            }
        }
        if (type == CredentialType.OAUTH2_CLIENT_CREDENTIALS) {
            var tokenUri = settings.get("tokenUri");
            if (tokenUri == null) {
                throw new CredentialException.Invalid("An oauth2-client-credentials credential needs settings.tokenUri.");
            }
            secureEndpoint(tokenUri, "settings.tokenUri", "the client secret is sent to it");
        }
        if (type == CredentialType.OAUTH2_AUTHORIZATION_CODE && settings.get("app") == null) {
            throw new CredentialException.Invalid("An oauth2-authorization-code credential needs settings.app: the"
                    + " OAuth2 app its tokens were granted to.");
        }
        return settings;
    }

    /** An endpoint secrets are sent to: https, or plain http on the loopback interface only (a laptop, a test). */
    static URI secureEndpoint(String value, String what, String why) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            throw new CredentialException.Invalid(what + " is not a URL: " + value);
        }
        var loopback = "localhost".equals(uri.getHost()) || "127.0.0.1".equals(uri.getHost());
        if (uri.getHost() == null || !"https".equals(uri.getScheme()) && !("http".equals(uri.getScheme()) && loopback)) {
            throw new CredentialException.Invalid(what + " must be https (" + why + ").");
        }
        return uri;
    }

    private static Map<String, String> secrets(CredentialType type, Map<String, String> given, boolean complete) {
        var secrets = new LinkedHashMap<String, String>();
        if (given != null) {
            given.forEach((key, value) -> {
                if (!type.secrets().contains(key)) {
                    throw new CredentialException.Invalid("'" + key + "' is not a secret of a " + type.id()
                            + " credential; secrets: " + type.secrets());
                }
                if (value != null && !value.isEmpty()) {
                    secrets.put(key, value);
                }
            });
        }
        if (complete) {
            var missing = type.requiredSecrets().stream().filter(key -> !secrets.containsKey(key)).toList();
            if (!missing.isEmpty()) {
                throw new CredentialException.Invalid("A " + type.id() + " credential needs " + missing + " in secrets.");
            }
        }
        return secrets;
    }
}
