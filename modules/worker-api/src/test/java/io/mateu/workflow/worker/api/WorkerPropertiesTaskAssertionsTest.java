package io.mateu.workflow.worker.api;

import io.mateu.workflow.security.signing.SigningKeys;
import io.mateu.workflow.security.signing.TaskAssertionVerifier;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** eventconductor.worker.task-assertions.*: off builds nothing; warn/enforce need the engine's keys. */
class WorkerPropertiesTaskAssertionsTest {

    @Test
    void offBuildsNoVerifier() {
        var properties = new WorkerProperties();
        assertThat(properties.getTaskAssertions().getMode()).isEqualTo(TaskAssertionVerifier.Mode.OFF);
        assertThat(properties.taskAssertionVerifier("http://engine/jwks", null)).isNull();
        properties.getTaskAssertions().setMode(null);
        assertThat(properties.taskAssertionVerifier("http://engine/jwks", null)).isNull();
    }

    @Test
    void enforceVerifiesAgainstTheJwksUriTheDefaultOrLocalKeys() {
        var properties = new WorkerProperties();
        var assertions = properties.getTaskAssertions();
        assertions.setMode(TaskAssertionVerifier.Mode.ENFORCE);
        assertions.setIssuer("eventconductor");
        assertions.setAudiences(List.of("orders"));
        assertions.setClockSkew(Duration.ofSeconds(5));
        assertThat(assertions.getIssuer()).isEqualTo("eventconductor");
        assertThat(assertions.getAudiences()).containsExactly("orders");
        assertThat(assertions.getClockSkew()).isEqualTo(Duration.ofSeconds(5));

        assertThat(properties.taskAssertionVerifier(null, SigningKeys.generated()::publicJwks)).isNotNull();
        assertThat(properties.taskAssertionVerifier("http://engine/workflow/.well-known/jwks.json", null)).isNotNull();
        assertions.setJwksUri("http://other/jwks.json");
        assertThat(assertions.getJwksUri()).isEqualTo("http://other/jwks.json");
        assertThat(properties.taskAssertionVerifier(null, null)).isNotNull();

        assertions.setJwksUri(" ");
        assertThatThrownBy(() -> properties.taskAssertionVerifier(null, null))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("jwks-uri");
    }
}
