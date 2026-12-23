package io.mateu.workflow.security.browser;

import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;

/**
 * {@link CrossSiteRequestGuard} on the engine's own API paths of an application that embeds the engine, when:
 *
 * <ul>
 *   <li>{@code workflow.message-api.allow-anonymous=true} — the API needs no credentials, so any page open in a
 *       browser on that machine could call it; or</li>
 *   <li>{@code workflow.security.cross-site-guard.enabled=true} — an application whose own Spring Security setup
 *       authenticates browsers (session cookie, HTTP Basic) and turns CSRF tokens off for the engine's paths.</li>
 * </ul>
 *
 * Trusted origins: {@code workflow.security.cross-site-guard.trusted-origins}, plus Mateu's
 * {@code mateu.cors.allowed-origins}. The standalone apps put the same guard in their own filter chain.
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(CrossSiteRequestGuardAutoConfiguration.Wanted.class)
public class CrossSiteRequestGuardAutoConfiguration {

    @Bean
    FilterRegistrationBean<CrossSiteRequestGuard> eventConductorCrossSiteRequestGuard(Environment environment) {
        // on every path: the guard itself picks the engine's paths once the context and servlet paths are taken off
        // (a pattern here would see them, and miss /api/workflow/api/… under spring.mvc.servlet.path=/api)
        var registration = new FilterRegistrationBean<>(new CrossSiteRequestGuard(trustedOrigins(environment), true));
        registration.setName("eventConductorCrossSiteRequestGuard");
        registration.addUrlPatterns("/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return registration;
    }

    static List<String> trustedOrigins(Environment environment) {
        var binder = Binder.get(environment);
        var origins = new ArrayList<String>();
        for (var name : List.of("workflow.security.cross-site-guard.trusted-origins", "mateu.cors.allowed-origins")) {
            binder.bind(name, Bindable.listOf(String.class)).ifBound(origins::addAll);
        }
        return origins;
    }

    static class Wanted extends AnyNestedCondition {
        Wanted() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnProperty(name = "workflow.message-api.allow-anonymous", havingValue = "true")
        static class Anonymous {
        }

        @ConditionalOnProperty(name = "workflow.security.cross-site-guard.enabled", havingValue = "true")
        static class OptedIn {
        }
    }
}
