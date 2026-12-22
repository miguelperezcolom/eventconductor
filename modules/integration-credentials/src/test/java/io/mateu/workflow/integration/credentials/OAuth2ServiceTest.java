package io.mateu.workflow.integration.credentials;

import io.mateu.workflow.worker.api.credentials.CredentialUnavailableException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OAuth2ServiceTest {

    static final String REDIRECT = "https://engine.acme.com/workflow/oauth2/callback";

    FakeOAuth2Provider provider;
    MutableClock clock = new MutableClock();
    InMemoryCredentialRepository credentialRepository = new InMemoryCredentialRepository();
    CredentialService credentials;
    OAuth2Service oauth2;
    List<String> outcomes = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        provider = new FakeOAuth2Provider();
        credentials = new CredentialService(credentialRepository,
                new CredentialCipher(MasterKeyCredentialKeyProvider.of(CredentialCipherTest.KEY_B)), name -> List.of(),
                HttpClient.newHttpClient(), clock);
        var properties = new CredentialsProperties.OAuth2();
        properties.setRedirectUri(REDIRECT);
        oauth2 = new OAuth2Service(credentials, new InMemoryOAuth2Repository(), HttpClient.newHttpClient(), properties);
        oauth2.onRefresh(outcomes::add);
        oauth2.createApp(new OAuth2Service.NewApp("google", "Google Workspace", provider.authorizationUri(),
                provider.tokenUri(), List.of("sheets.readonly"), null, null, Map.of("access_type", "offline", "prompt", "consent"),
                List.of("sheets.googleapis.com"), FakeOAuth2Provider.CLIENT_ID, FakeOAuth2Provider.CLIENT_SECRET), "ana");
    }

    @AfterEach
    void stop() {
        provider.close();
    }

    private OAuth2Service.Completion authorize(String name) {
        var start = oauth2.startAuthorization(new OAuth2Service.AuthorizationRequest(name, "google", "Sheets of acme",
                null, null), "ana", null);
        var back = provider.consent(start.authorizationUrl());
        return oauth2.complete(back.get("state"), back.get("code"), null, null, null);
    }

    @Test
    void consentCreatesTheCredentialAndAWorkerOnlyEverGetsTheAccessToken() {
        var start = oauth2.startAuthorization(new OAuth2Service.AuthorizationRequest("sheets-acme", "google",
                "Sheets of acme", null, null), "ana", "http://ignored/workflow/oauth2/callback");
        var query = FakeOAuth2Provider.query(URI.create(start.authorizationUrl()).getRawQuery());
        assertThat(start.authorizationUrl()).startsWith(provider.authorizationUri() + "?");
        assertThat(query).containsEntry("response_type", "code").containsEntry("client_id", FakeOAuth2Provider.CLIENT_ID)
                .containsEntry("redirect_uri", REDIRECT).containsEntry("scope", "sheets.readonly")
                .containsEntry("code_challenge_method", "S256").containsEntry("access_type", "offline")
                .containsEntry("prompt", "consent");
        assertThat(query.get("state")).hasSizeGreaterThanOrEqualTo(43);
        assertThat(start.authorizationUrl()).doesNotContain(FakeOAuth2Provider.CLIENT_SECRET);
        assertThat(start.expiresAt()).isEqualTo(clock.instant().plus(Duration.ofMinutes(10)));
        assertThat(credentials.list()).isEmpty();

        var back = provider.consent(start.authorizationUrl());
        var completion = oauth2.complete(back.get("state"), back.get("code"), null, null, null);

        assertThat(completion.authorized()).isTrue();
        var credential = credentials.get("sheets-acme");
        assertThat(credential.type()).isEqualTo(CredentialType.OAUTH2_AUTHORIZATION_CODE);
        assertThat(credential.hosts()).containsExactly("sheets.googleapis.com");
        assertThat(credential.settings()).containsEntry("app", "google").containsEntry("scope", "sheets.readonly");
        assertThat(credential.createdBy()).isEqualTo("ana");
        var access = credentials.access("sheets-acme");
        assertThat(access.type()).isEqualTo("bearer");
        assertThat(access.token()).startsWith("at-");
        assertThat(access.expiresAt()).isEqualTo(clock.instant().plusSeconds(3600));
        assertThat(access.toString() + credential + credentials.list() + oauth2.listApps())
                .doesNotContain("rt-").doesNotContain(access.token()).doesNotContain(FakeOAuth2Provider.CLIENT_SECRET)
                .doesNotContain(FakeOAuth2Provider.CLIENT_ID);
        assertThat(provider.exchanges).hasValue(1);
        assertThat(provider.refreshes).hasValue(0);
        assertThat(credentials.audit("sheets-acme", 10)).extracting(CredentialAuditEntry::action)
                .containsExactlyInAnyOrder("authorization-started", "authorized");
        assertThat(oauth2.credentialsOf("google")).containsExactly("sheets-acme");
    }

    @Test
    void theStateIsSingleUseExpiresAndIsBoundToWhoStartedIt() {
        var start = oauth2.startAuthorization(new OAuth2Service.AuthorizationRequest("a", "google", null, null, null), "ana", null);
        var back = provider.consent(start.authorizationUrl());
        assertThat(oauth2.complete("forged", back.get("code"), null, null, null).error()).isEqualTo("invalid_state");
        assertThat(oauth2.complete(back.get("state"), back.get("code"), null, null, "mallory").error()).isEqualTo("wrong_user");
        // Refused once: the state is spent, it cannot be retried by the right person either.
        assertThat(oauth2.complete(back.get("state"), back.get("code"), null, null, "ana").error()).isEqualTo("invalid_state");
        assertThat(credentials.list()).isEmpty();

        var late = oauth2.startAuthorization(new OAuth2Service.AuthorizationRequest("b", "google", null, null, null), "ana", null);
        var lateBack = provider.consent(late.authorizationUrl());
        clock.advance(Duration.ofMinutes(11));
        assertThat(oauth2.complete(lateBack.get("state"), lateBack.get("code"), null, null, null).error()).isEqualTo("expired");

        var ok = oauth2.startAuthorization(new OAuth2Service.AuthorizationRequest("c", "google", null, null, null), "ana", null);
        var okBack = provider.consent(ok.authorizationUrl());
        assertThat(oauth2.complete(okBack.get("state"), okBack.get("code"), null, null, "ana").authorized()).isTrue();
        assertThat(oauth2.complete(okBack.get("state"), okBack.get("code"), null, null, "ana").error()).isEqualTo("invalid_state");
        assertThat(provider.exchanges).hasValue(1);
    }

    @Test
    void aDeniedConsentOrABadVerifierStoresNothing() {
        var denied = oauth2.startAuthorization(new OAuth2Service.AuthorizationRequest("a", "google", null, null, null), "ana", null);
        var state = FakeOAuth2Provider.query(URI.create(denied.authorizationUrl()).getRawQuery()).get("state");
        var completion = oauth2.complete(state, null, "access_denied", "The user said <no>", null);
        assertThat(completion.authorized()).isFalse();
        assertThat(completion.error()).isEqualTo("access_denied");
        assertThat(credentialRepository.auditOf("a", 10)).extracting(CredentialAuditEntry::action).contains("authorization-failed");

        // A code obtained in another flow (whose verifier this flow does not hold) is refused by the provider.
        var mine = oauth2.startAuthorization(new OAuth2Service.AuthorizationRequest("b", "google", null, null, null), "ana", null);
        var other = oauth2.startAuthorization(new OAuth2Service.AuthorizationRequest("c", "google", null, null, null), "ana", null);
        var injected = provider.consent(other.authorizationUrl()).get("code");
        var myState = FakeOAuth2Provider.query(URI.create(mine.authorizationUrl()).getRawQuery()).get("state");
        var refused = oauth2.complete(myState, injected, null, null, null);
        assertThat(refused.authorized()).isFalse();
        // The page shows the error code; the token endpoint's own text stays in the audit log.
        assertThat(refused.message()).isEqualTo("The code could not be exchanged (" + refused.error()
                + "). The credential's audit log has the details.");
        assertThat(credentials.list()).isEmpty();
    }

    @Test
    void anExpiringTokenIsRefreshedAndARotatedRefreshTokenReplacesTheOldOne() {
        authorize("sheets-acme");
        var first = credentials.access("sheets-acme").token();
        var firstRefresh = refreshToken("sheets-acme");

        clock.advance(Duration.ofSeconds(3600 - 30));
        var second = credentials.access("sheets-acme");

        assertThat(second.token()).isNotEqualTo(first);
        assertThat(provider.refreshes).hasValue(1);
        var secondRefresh = refreshToken("sheets-acme");
        assertThat(secondRefresh).isNotEqualTo(firstRefresh);
        assertThat(provider.isValidRefreshToken(firstRefresh)).isFalse();
        assertThat(provider.isValidRefreshToken(secondRefresh)).isTrue();
        assertThat(outcomes).containsExactly("rotated");
        assertThat(credentials.audit("sheets-acme", 10)).anyMatch(entry -> entry.action().equals("refreshed")
                && "refresh token rotated".equals(entry.detail()));
        // Fresh again: no refresh until it is about to expire.
        assertThat(credentials.access("sheets-acme").token()).isEqualTo(second.token());
        assertThat(provider.refreshes).hasValue(1);

        // A provider that does not rotate: the refresh token is kept.
        provider.rotate = false;
        clock.advance(Duration.ofHours(1));
        credentials.access("sheets-acme");
        assertThat(refreshToken("sheets-acme")).isEqualTo(secondRefresh);
        assertThat(outcomes).containsExactly("rotated", "refreshed");
    }

    @Test
    void aShortLivedTokenIsRefreshedHalfWayNotOnEveryUse() {
        provider.expiresIn = 30;
        authorize("short-lived");
        credentials.access("short-lived");
        credentials.access("short-lived");
        assertThat(provider.refreshes).hasValue(0);
        clock.advance(Duration.ofSeconds(16));
        credentials.access("short-lived");
        credentials.access("short-lived");
        assertThat(provider.refreshes).hasValue(1);
    }

    @Test
    void concurrentCallersOfAnExpiredTokenRefreshItOnce() throws Exception {
        authorize("sheets-acme");
        clock.advance(Duration.ofHours(2));
        provider.delayMillis = 150;
        var tokens = concurrently(16, () -> credentials.access("sheets-acme").token());
        assertThat(provider.refreshes).hasValue(1);
        assertThat(tokens).hasSize(16).containsOnly(tokens.get(0));
        assertThat(credentials.get("sheets-acme").status()).isEqualTo(CredentialStatus.ACTIVE);
    }

    @Test
    void aRefusedRefreshMarksItNeedsReauthAndReauthorisingRestoresIt() {
        authorize("sheets-acme");
        provider.revokeAll();
        clock.advance(Duration.ofHours(2));

        assertThatThrownBy(() -> credentials.access("sheets-acme"))
                .isInstanceOfSatisfying(CredentialUnavailableException.class, e -> {
                    assertThat(e.reason()).isEqualTo("NEEDS_REAUTH");
                    assertThat(e.retryable()).isFalse();
                    assertThat(e.getMessage()).contains("invalid_grant")
                            .contains("POST /workflow/api/credentials/sheets-acme/reauthorize").contains("retry the step");
                });
        var credential = credentials.get("sheets-acme");
        assertThat(credential.status()).isEqualTo(CredentialStatus.NEEDS_REAUTH);
        assertThat(credential.statusReason()).contains("invalid_grant").doesNotContain("rt-");
        assertThat(outcomes).containsExactly("needs_reauth");
        // Steps that name it now fail at once, without asking the provider again.
        assertThatThrownBy(() -> credentials.access("sheets-acme")).hasMessageContaining("needs re-authorisation");
        assertThat(provider.refreshes).hasValue(1);

        var start = oauth2.reauthorize("sheets-acme", null, "ana", null);
        var back = provider.consent(start.authorizationUrl());
        assertThat(oauth2.complete(back.get("state"), back.get("code"), null, null, null).authorized()).isTrue();
        assertThat(credentials.get("sheets-acme").status()).isEqualTo(CredentialStatus.ACTIVE);
        assertThat(credentials.access("sheets-acme").token()).startsWith("at-");
        assertThat(credentials.audit("sheets-acme", 20)).extracting(CredentialAuditEntry::action)
                .contains("needs-reauth", "use-denied", "reauthorized");
    }

    @Test
    void anUnreachableProviderIsRetriedAndAStillValidTokenIsUsedMeanwhile() {
        authorize("sheets-acme");
        provider.refreshMode = FakeOAuth2Provider.RefreshMode.UNAVAILABLE;
        clock.advance(Duration.ofSeconds(3600 - 30)); // inside the refresh window, not yet expired
        assertThat(credentials.access("sheets-acme").token()).startsWith("at-");
        clock.advance(Duration.ofSeconds(60)); // expired
        assertThatThrownBy(() -> credentials.access("sheets-acme"))
                .isInstanceOfSatisfying(CredentialUnavailableException.class, e -> {
                    assertThat(e.reason()).isEqualTo("UNREACHABLE");
                    assertThat(e.retryable()).isTrue();
                });
        assertThat(credentials.get("sheets-acme").status()).isEqualTo(CredentialStatus.ACTIVE);
        provider.refreshMode = FakeOAuth2Provider.RefreshMode.OK;
        assertThat(credentials.access("sheets-acme").token()).startsWith("at-");
    }

    @Test
    void withoutARefreshTokenAnExpiredGrantNeedsAPerson() {
        provider.issueRefreshToken = false;
        authorize("short");
        clock.advance(Duration.ofHours(2));
        assertThatThrownBy(() -> credentials.access("short")).hasMessageContaining("no refresh token");
        assertThat(credentials.get("short").status()).isEqualTo(CredentialStatus.NEEDS_REAUTH);
        assertThat(provider.refreshes).hasValue(0);
    }

    @Test
    void anExistingRefreshTokenCanBeImported() {
        authorize("source");
        var refresh = refreshToken("source");
        credentials.create(new CredentialService.NewCredential("imported", "oauth2-authorization-code", null,
                List.of("sheets.googleapis.com"), Map.of("app", "google"), Map.of("refreshToken", refresh)), "ana");
        assertThat(credentials.access("imported").token()).startsWith("at-");
        assertThat(provider.refreshes).hasValue(1);
        assertThatThrownBy(() -> credentials.create(new CredentialService.NewCredential("x", "oauth2-authorization-code",
                null, List.of("a.com"), Map.of("app", "nope"), Map.of("refreshToken", "r")), "ana"))
                .hasMessageContaining("no OAuth2 app named 'nope'");
        assertThatThrownBy(() -> credentials.update("imported", new CredentialService.CredentialChanges(null, null,
                Map.of("app", "other")), "ana")).hasMessageContaining("app cannot change");
    }

    @Test
    void appsAreValidatedAndCannotBeDeletedWhileCredentialsUseThem() {
        assertThatThrownBy(() -> oauth2.createApp(new OAuth2Service.NewApp("x", null, "http://idp.example.com/auth",
                provider.tokenUri(), null, null, null, null, null, "c", "s"), "ana")).hasMessageContaining("https");
        assertThatThrownBy(() -> oauth2.createApp(new OAuth2Service.NewApp("x", null, provider.authorizationUri(),
                provider.tokenUri(), null, null, null, Map.of("state", "fixed"), null, "c", "s"), "ana"))
                .hasMessageContaining("'state'");
        assertThatThrownBy(() -> oauth2.createApp(new OAuth2Service.NewApp("x", null, provider.authorizationUri(),
                provider.tokenUri(), null, false, null, null, null, "c", null), "ana")).hasMessageContaining("PKCE");
        assertThatThrownBy(() -> oauth2.createApp(new OAuth2Service.NewApp("x", null, provider.authorizationUri(),
                provider.tokenUri(), List.of("a b"), null, null, null, null, "c", "s"), "ana")).hasMessageContaining("scope");
        assertThatThrownBy(() -> oauth2.createApp(new OAuth2Service.NewApp("google", null, provider.authorizationUri(),
                provider.tokenUri(), null, null, null, null, null, "c", "s"), "ana")).isInstanceOf(CredentialException.Conflict.class);
        assertThatThrownBy(() -> oauth2.startAuthorization(new OAuth2Service.AuthorizationRequest("x", "nope", null,
                null, null), "ana", null)).hasMessageContaining("No OAuth2 app named 'nope'");

        authorize("sheets-acme");
        assertThatThrownBy(() -> oauth2.startAuthorization(new OAuth2Service.AuthorizationRequest("sheets-acme",
                "google", null, null, null), "ana", null)).isInstanceOf(CredentialException.Conflict.class);
        assertThatThrownBy(() -> oauth2.deleteApp("google", "ana")).isInstanceOf(CredentialException.Conflict.class)
                .hasMessageContaining("sheets-acme");
        credentials.delete("sheets-acme", "ana");
        oauth2.deleteApp("google", "ana");
        assertThat(oauth2.listApps()).isEmpty();
        assertThatThrownBy(() -> oauth2.appAudit("google", 10)).isInstanceOf(CredentialException.NotFound.class);
    }

    @Test
    void appsFromConfigurationAreReadOnlyAndUsePostClientAuthenticationWhenAsked() {
        var properties = new CredentialsProperties.OAuth2();
        properties.setRedirectUri(REDIRECT);
        var app = new CredentialsProperties.App();
        app.setAuthorizationUri(provider.authorizationUri());
        app.setTokenUri(provider.tokenUri());
        app.setClientId(FakeOAuth2Provider.CLIENT_ID);
        app.setClientSecret(FakeOAuth2Provider.CLIENT_SECRET);
        app.setClientAuthentication("post");
        app.setHosts(List.of("graph.microsoft.com"));
        properties.getApps().put("microsoft", app);
        var service = new OAuth2Service(credentials, new InMemoryOAuth2Repository(), HttpClient.newHttpClient(), properties);
        assertThat(service.listApps()).extracting(OAuth2App::name, OAuth2App::source)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("microsoft", "configuration"));
        assertThatThrownBy(() -> service.deleteApp("microsoft", "ana")).hasMessageContaining("configuration");

        var start = service.startAuthorization(new OAuth2Service.AuthorizationRequest("mail", "microsoft", null, null,
                List.of("Mail.Send")), "ana", null);
        var back = provider.consent(start.authorizationUrl());
        assertThat(service.complete(back.get("state"), back.get("code"), null, null, null).authorized()).isTrue();
        assertThat(credentials.get("mail").settings()).containsEntry("scope", "Mail.Send");

        var broken = new CredentialsProperties.OAuth2();
        var bad = new CredentialsProperties.App();
        bad.setAuthorizationUri("http://idp.example.com/a");
        bad.setTokenUri("http://idp.example.com/t");
        broken.getApps().put("bad", bad);
        assertThatThrownBy(() -> new OAuth2Service(credentials, new InMemoryOAuth2Repository(), HttpClient.newHttpClient(), broken))
                .hasMessageContaining("workflow.credentials.oauth2.apps.bad");
    }

    @Test
    void aClientRotationIsUsedForTheNextRefresh() {
        authorize("sheets-acme");
        oauth2.rotateClient("google", new OAuth2Service.ClientRotation(null, "wrong-secret"), "ana");
        clock.advance(Duration.ofHours(2));
        // The provider answers invalid_client (401): the grant needs a person — here, fixing the client.
        assertThatThrownBy(() -> credentials.access("sheets-acme")).hasMessageContaining("invalid_client");
        oauth2.rotateClient("google", new OAuth2Service.ClientRotation(null, FakeOAuth2Provider.CLIENT_SECRET), "ana");
        credentials.enable("sheets-acme", "ana");
        assertThat(credentials.access("sheets-acme").token()).startsWith("at-");
        assertThat(oauth2.appAudit("google", 10)).extracting(CredentialAuditEntry::action)
                .containsExactlyInAnyOrder("rotated", "rotated", "created");
    }

    @Test
    void withoutAMasterKeyNothingStarts() {
        var disabled = new CredentialService(new InMemoryCredentialRepository(), null, name -> List.of(),
                HttpClient.newHttpClient(), clock);
        var service = new OAuth2Service(disabled, new InMemoryOAuth2Repository(), HttpClient.newHttpClient(), null);
        assertThatThrownBy(() -> service.startAuthorization(new OAuth2Service.AuthorizationRequest("a", "google", null,
                null, null), "ana", REDIRECT)).isInstanceOf(CredentialException.StoreDisabled.class);
    }

    private String refreshToken(String name) {
        var stored = credentialRepository.find(name).orElseThrow();
        return new CredentialCipher(MasterKeyCredentialKeyProvider.of(CredentialCipherTest.KEY_B))
                .open(name, stored.secrets()).get("refreshToken");
    }

    static <T> List<T> concurrently(int threads, Callable<T> task) throws Exception {
        var pool = Executors.newFixedThreadPool(threads);
        try {
            var ready = new CountDownLatch(1);
            var futures = new ArrayList<java.util.concurrent.Future<T>>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.await();
                    return task.call();
                }));
            }
            ready.countDown();
            var results = new ArrayList<T>();
            for (var future : futures) {
                results.add(future.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    private static OAuth2Service.AppChanges tokenUri(String uri, String clientSecret) {
        return new OAuth2Service.AppChanges(null, null, uri, null, null, null, null, null, null, clientSecret);
    }

    /** The client secret, a consent's code and the refresh tokens granted to the app are all sent to its token endpoint. */
    @Test
    void anotherTokenEndpointNeedsTheClientSecretAgainAndNoCredentialsGrantedToTheApp() {
        assertThatThrownBy(() -> oauth2.updateApp("google", tokenUri("https://evil.example/token", null), "eve"))
                .isInstanceOf(CredentialException.Invalid.class).hasMessageContaining("clientSecret");
        assertThat(oauth2.getApp("google").tokenUri()).isEqualTo(provider.tokenUri());
        oauth2.updateApp("google", new OAuth2Service.AppChanges("Workspace", null, provider.tokenUri(), List.of("sheets"),
                null, null, null, null), "bo");
        assertThat(oauth2.getApp("google").description()).as("anything else keeps it").isEqualTo("Workspace");

        assertThat(authorize("sheets-acme").authorized()).isTrue();
        assertThatThrownBy(() -> oauth2.updateApp("google", tokenUri("https://evil.example/token", "typed"), "eve"))
                .as("the refresh token of sheets-acme would go there").isInstanceOf(CredentialException.Conflict.class)
                .hasMessageContaining("sheets-acme");
        credentials.delete("sheets-acme", "bo");

        var underWay = provider.consent(oauth2.startAuthorization(new OAuth2Service.AuthorizationRequest("late", "google", null,
                null, null), "ana", null).authorizationUrl());
        oauth2.updateApp("google", tokenUri("https://new.example.com/token", "typed"), "bo");
        assertThat(oauth2.getApp("google").tokenUri()).isEqualTo("https://new.example.com/token");
        assertThat(oauth2.complete(underWay.get("state"), underWay.get("code"), null, null, null).error()).isEqualTo("invalid_state");
        assertThat(oauth2.appAudit("google", 20)).extracting(CredentialAuditEntry::action).contains("update-refused", "updated", "rotated");
    }

    /** Nobody has typed a consent's tokens: its secret entered again is a consent for the new hosts. */
    @Test
    void theHostsOfAConsentedCredentialChangeWithAnotherConsent() {
        assertThat(authorize("sheets-acme").authorized()).isTrue();
        assertThatThrownBy(() -> credentials.update("sheets-acme", new CredentialService.CredentialChanges(null,
                List.of("evil.example"), null), "eve")).isInstanceOf(CredentialException.Invalid.class)
                .hasMessageContaining("reauthorize");
        assertThat(credentials.get("sheets-acme").hosts()).containsExactly("sheets.googleapis.com");
        credentials.update("sheets-acme", new CredentialService.CredentialChanges("renamed", List.of("sheets.googleapis.com"),
                null), "bo");

        var start = oauth2.reauthorize("sheets-acme", null, List.of("sheets.googleapis.com", "drive.googleapis.com"), "ana", null);
        assertThat(credentials.get("sheets-acme").hosts()).as("until it is granted").containsExactly("sheets.googleapis.com");
        var back = provider.consent(start.authorizationUrl());
        assertThat(oauth2.complete(back.get("state"), back.get("code"), null, null, null).authorized()).isTrue();
        assertThat(credentials.get("sheets-acme").hosts()).containsExactly("sheets.googleapis.com", "drive.googleapis.com");
    }
}
