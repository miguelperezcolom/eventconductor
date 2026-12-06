package io.mateu.workflow.integration.credentials;

import io.mateu.workflow.worker.api.credentials.CredentialResolver;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class CredentialsAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CredentialsAutoConfiguration.class));

    @Test
    void withoutAMasterKeyTheStoreIsPresentButDisabled() {
        runner.run(context -> {
            assertThat(context.getBean(CredentialService.class).enabled()).isFalse();
            assertThat(context).hasSingleBean(CredentialResolver.class).hasSingleBean(CredentialMcpTools.class);
            assertThat(context.getBean(CredentialRepository.class)).isInstanceOf(InMemoryCredentialRepository.class);
        });
    }

    @Test
    void aMasterKeyEnablesIt() {
        runner.withPropertyValues("workflow.credentials.master-key=" + CredentialCipherTest.KEY_B)
                .run(context -> assertThat(context.getBean(CredentialService.class).enabled()).isTrue());
        runner.withPropertyValues("workflow.credentials.keys.k1=" + CredentialCipherTest.KEY_A,
                        "workflow.credentials.keys.k2=" + CredentialCipherTest.KEY_B, "workflow.credentials.active-key=k2")
                .run(context -> assertThat(context.getBean(CredentialService.class).enabled()).isTrue());
    }

    @Test
    void aBadKeyStopsTheApplication() {
        runner.withPropertyValues("workflow.credentials.master-key=short").run(context -> assertThat(context).hasFailed());
    }

    @Test
    void itCanBeSwitchedOff() {
        runner.withPropertyValues("workflow.credentials.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(CredentialService.class));
    }
}
