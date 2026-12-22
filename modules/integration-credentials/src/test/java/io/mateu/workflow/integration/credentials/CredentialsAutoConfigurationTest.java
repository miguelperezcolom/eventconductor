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
    void withAMongoDbAndNoDataSourceTheStoresAreInMongo() {
        var mongo = MongoCredentialStoresTest.freshDatabase();
        runner.withBean(org.springframework.data.mongodb.core.MongoTemplate.class, () -> mongo).run(context -> {
            assertThat(context.getBean(CredentialRepository.class)).isInstanceOf(MongoCredentialRepository.class);
            assertThat(context.getBean(OAuth2Repository.class)).isInstanceOf(MongoOAuth2Repository.class);
        });
        runner.withPropertyValues("workflow.credentials.persistence=memory")
                .withBean(org.springframework.data.mongodb.core.MongoTemplate.class, () -> mongo)
                .run(context -> assertThat(context.getBean(CredentialRepository.class)).isInstanceOf(InMemoryCredentialRepository.class));
        runner.withPropertyValues("workflow.credentials.persistence=mongo").run(context -> assertThat(context).hasFailed());
    }

    @Test
    void aBadKeyStopsTheApplication() {
        runner.withPropertyValues("workflow.credentials.master-key=short").run(context -> assertThat(context).hasFailed());
    }

    @Test
    void oauth2AppsFromConfigurationAndMetrics() {
        runner.withBean(io.micrometer.core.instrument.simple.SimpleMeterRegistry.class)
                .withPropertyValues("workflow.credentials.master-key=" + CredentialCipherTest.KEY_B,
                        "workflow.credentials.oauth2.apps.google.authorization-uri=https://accounts.google.com/o/oauth2/v2/auth",
                        "workflow.credentials.oauth2.apps.google.token-uri=https://oauth2.googleapis.com/token",
                        "workflow.credentials.oauth2.apps.google.client-id=id-1",
                        "workflow.credentials.oauth2.apps.google.client-secret=secret-1",
                        "workflow.credentials.oauth2.apps.google.authorization-parameters.access_type=offline")
                .run(context -> {
                    var apps = context.getBean(OAuth2McpTools.class).listOAuth2Apps();
                    assertThat(apps).extracting(OAuth2McpTools.OAuth2AppSummary::name).containsExactly("google");
                    assertThat(apps.toString()).doesNotContain("secret-1").doesNotContain("id-1");
                    assertThat(context.getBean(OAuth2Service.class).getApp("google").authorizationParameters())
                            .containsEntry("access_type", "offline");
                    var registry = context.getBean(io.micrometer.core.instrument.MeterRegistry.class);
                    assertThat(registry.get("workflow.credentials.needs.reauth").gauge().value()).isZero();
                });
        runner.withPropertyValues("workflow.credentials.oauth2.apps.bad.authorization-uri=http://idp.example.com/a",
                        "workflow.credentials.oauth2.apps.bad.token-uri=https://idp.example.com/t",
                        "workflow.credentials.oauth2.apps.bad.client-id=x")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void itCanBeSwitchedOff() {
        runner.withPropertyValues("workflow.credentials.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(CredentialService.class));
    }
}
