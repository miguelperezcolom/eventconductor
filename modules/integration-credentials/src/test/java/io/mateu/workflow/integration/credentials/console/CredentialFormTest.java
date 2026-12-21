package io.mateu.workflow.integration.credentials.console;

import io.mateu.workflow.integration.credentials.Credential;
import io.mateu.workflow.integration.credentials.CredentialStatus;
import io.mateu.workflow.integration.credentials.CredentialType;
import io.mateu.workflow.integration.credentials.OAuth2Service;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class CredentialFormTest {

    @Test
    void aCreationTakesOnlyTheFieldsOfItsType() {
        var form = new CredentialForm();
        form.name = "stripe";
        form.type = CredentialForm.Kind.api_key;
        form.hosts = "api.stripe.com, *.stripe.com";
        form.header = "Authorization";
        form.value = "sk_test";
        form.token = "ignored";
        form.username = "  ";

        var creation = form.creation();

        assertThat(creation.type()).isEqualTo("api-key");
        assertThat(creation.hosts()).containsExactly("api.stripe.com", "*.stripe.com");
        assertThat(creation.settings()).isEqualTo(Map.of("header", "Authorization"));
        assertThat(creation.secrets()).isEqualTo(Map.of("value", "sk_test"));
        assertThat(creation.toString()).doesNotContain("sk_test");
    }

    @Test
    void editingShowsSettingsNeverSecretsAndAnEmptySecretIsNoRotation() {
        var credential = new Credential("jira", CredentialType.BASIC, "Jira bot", List.of("x.atlassian.net"),
                Map.of(), CredentialStatus.ACTIVE, null, Instant.EPOCH, "a", Instant.EPOCH, "a", null);

        var form = CredentialForm.of(credential);

        assertThat(form.type).isEqualTo(CredentialForm.Kind.basic);
        assertThat(form.hosts).isEqualTo("x.atlassian.net");
        assertThat(form.password).isNull();
        assertThat(form.typedSecrets(CredentialType.BASIC)).isEmpty();
        form.password = "new";
        assertThat(form.typedSecrets(CredentialType.BASIC)).isEqualTo(Map.of("password", "new"));
        assertThat(form.changes(CredentialType.BASIC).hosts()).containsExactly("x.atlassian.net");
    }

    @Test
    void anAuthorizationCodeCredentialIsAConsent() {
        var form = new CredentialForm();
        form.name = "gmail-sales";
        form.type = CredentialForm.Kind.oauth2_authorization_code;
        form.app = "google";
        form.scope = " https://www.googleapis.com/auth/gmail.send  openid ";

        assertThat(form.isConsent()).isTrue();
        var consent = form.consent();
        assertThat(consent.app()).isEqualTo("google");
        assertThat(consent.scopes()).containsExactly("https://www.googleapis.com/auth/gmail.send", "openid");
        assertThat(consent.hosts()).isEmpty();
        assertThat(CredentialForm.Kind.of(CredentialType.OAUTH2_AUTHORIZATION_CODE))
                .isEqualTo(CredentialForm.Kind.oauth2_authorization_code);
    }

    @Test
    void pendingConsentsAreForgottenWhenTheyExpire() {
        var clock = Clock.fixed(Instant.parse("2026-12-07T10:00:00Z"), ZoneOffset.UTC);
        var consents = new PendingConsents(clock);
        consents.put(new OAuth2Service.AuthorizationStart("a", "google", "https://p/auth?state=x",
                Instant.parse("2026-12-07T10:10:00Z")));
        consents.put(new OAuth2Service.AuthorizationStart("b", "google", "https://p/auth?state=y",
                Instant.parse("2026-12-07T09:59:00Z")));

        assertThat(consents.get("a")).isPresent();
        assertThat(consents.get("b")).isEmpty();
        consents.forget("a");
        assertThat(consents.get("a")).isEmpty();
    }

    @Test
    void theConsentPageLinksToTheProviderEscaped() {
        var view = ConsentView.of(new OAuth2Service.AuthorizationStart("c", "g<x>", "https://p/auth?a=1&b=2",
                Instant.parse("2026-12-07T10:10:00Z")));

        assertThat(view.consent.content()).contains("href=\"https://p/auth?a=1&amp;b=2\"").contains("g&lt;x&gt;");
        assertThat(ConsentView.expired("c").consent.content()).contains("start again");
        assertThat(CredentialFormats.status(CredentialStatus.NEEDS_REAUTH).message()).isEqualTo("Needs re-authorisation");
    }

    /** The console saves as the API does: one change, with the secret typed in the form or none. */
    @Test
    void savingOtherHostsCarriesTheSecretThatWasTypedOrNone() {
        var credential = new Credential("graph", CredentialType.OAUTH2_CLIENT_CREDENTIALS, null, List.of("graph.microsoft.com"),
                Map.of("tokenUri", "https://idp/token"), CredentialStatus.ACTIVE, null, Instant.EPOCH, "a", Instant.EPOCH, "a", null);
        var form = CredentialForm.of(credential);
        form.hosts = "evil.example";
        assertThat(form.changes(credential.type()).secrets()).isEmpty();
        form.clientId = "ec";
        form.clientSecret = "typed";
        assertThat(form.changes(credential.type()).secrets()).isEqualTo(Map.of("clientId", "ec", "clientSecret", "typed"));
        assertThat(form.changes(credential.type()).toString()).doesNotContain("typed");
    }

    /** Its app was left out of what the form saves, so no edit of such a credential was ever accepted. */
    @Test
    void editingAConsentedCredentialKeepsItsApp() {
        var credential = new Credential("gmail", CredentialType.OAUTH2_AUTHORIZATION_CODE, null, List.of("gmail.googleapis.com"),
                Map.of("app", "google"), CredentialStatus.ACTIVE, null, Instant.EPOCH, "a", Instant.EPOCH, "a", null);
        assertThat(CredentialForm.of(credential).changes(credential.type()).settings()).isEqualTo(Map.of("app", "google"));
    }
}
