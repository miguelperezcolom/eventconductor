package io.mateu.workflow.security.browser;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;

class CrossSiteRequestGuardAutoConfigurationTest {

    final WebApplicationContextRunner runner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(CrossSiteRequestGuardAutoConfiguration.class));

    @Test
    void offByDefault() {
        runner.run(context -> assertThat(context).doesNotHaveBean("eventConductorCrossSiteRequestGuard"));
    }

    @Test
    void onWhenTheApiNeedsNoCredentials() {
        runner.withPropertyValues("workflow.message-api.allow-anonymous=true").run(context -> {
            FilterRegistrationBean<?> registration = context.getBean("eventConductorCrossSiteRequestGuard",
                    FilterRegistrationBean.class);
            // every path: the guard picks the engine's own once the context and servlet paths are off
            assertThat(registration.getUrlPatterns()).containsExactly("/*");
        });
    }

    @Test
    void onWhenAnApplicationAsksForIt() {
        runner.withPropertyValues("workflow.security.cross-site-guard.enabled=true",
                        "workflow.security.cross-site-guard.trusted-origins=https://ops.example.com",
                        "mateu.cors.allowed-origins=https://shell.example.com")
                .run(context -> {
                    assertThat(context).hasBean("eventConductorCrossSiteRequestGuard");
                    var guard = (CrossSiteRequestGuard) context.getBean("eventConductorCrossSiteRequestGuard",
                            FilterRegistrationBean.class).getFilter();
                    assertThat(guard.refuses("POST", "cross-site", "https://ops.example.com", "e", null)).isFalse();
                    assertThat(guard.refuses("POST", "cross-site", "https://shell.example.com", "e", null)).isFalse();
                    assertThat(guard.refuses("POST", "cross-site", "https://evil.example", "e", null)).isTrue();
                });
    }
}
