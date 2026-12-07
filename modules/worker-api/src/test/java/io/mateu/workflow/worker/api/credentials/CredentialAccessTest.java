package io.mateu.workflow.worker.api.credentials;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class CredentialAccessTest {

    @Test
    void factoriesAndDefaults() {
        var basic = CredentialAccess.basic("b", "u", "p", null);
        assertThat(basic.type()).isEqualTo("basic");
        assertThat(basic.hosts()).isEmpty();
        var bearer = CredentialAccess.bearer("t", "tok", List.of("a.com"), Instant.EPOCH);
        assertThat(bearer.token()).isEqualTo("tok");
        assertThat(bearer.expiresAt()).isEqualTo(Instant.EPOCH);
        var key = CredentialAccess.apiKey("k", null, "v", null, List.of("a.com"));
        assertThat(key.header()).isEqualTo("X-Api-Key");
        assertThat(key.in()).isEqualTo("header");
    }

    @Test
    void toStringNeverShowsASecret() {
        assertThat(CredentialAccess.basic("b", "user", "pa55", List.of("a.com")).toString()).doesNotContain("pa55");
        assertThat(CredentialAccess.bearer("t", "tok3n", List.of(), null).toString()).doesNotContain("tok3n");
        assertThat(CredentialAccess.apiKey("k", "H", "k3y", "query", List.of()).toString()).doesNotContain("k3y");
    }

    @Test
    void onlyAnUnreachableStoreIsRetryable() {
        assertThat(new CredentialUnavailableException("UNREACHABLE", "down", new RuntimeException()).retryable()).isTrue();
        var disabled = new CredentialUnavailableException("DISABLED", "off");
        assertThat(disabled.retryable()).isFalse();
        assertThat(disabled.reason()).isEqualTo("DISABLED");
    }
}
