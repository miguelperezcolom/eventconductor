package io.mateu.workflow.security.headers;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.env.Environment;

/**
 * Browser security headers ({@link SecurityHeadersFilter}) for every servlet application that
 * carries an EventConductor module: the engine, the consoles, the forms app. Runs first, so a
 * framework filter later in the chain (Mateu's, Spring Security's) does not add a second policy.
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(prefix = "workflow.security.headers", name = "enabled", matchIfMissing = true)
@EnableConfigurationProperties(SecurityHeadersProperties.class)
public class SecurityHeadersAutoConfiguration {

    @Bean
    FilterRegistrationBean<SecurityHeadersFilter> eventConductorSecurityHeadersFilter(
            SecurityHeadersProperties properties, Environment environment) {
        var binder = Binder.get(environment);
        var map = Bindable.mapOf(String.class, String.class);
        var components = new LinkedHashMap<String, String>();
        binder.bind("forms.web-components", map).ifBound(components::putAll);
        binder.bind("workflow.forms.web-components", map).ifBound(components::putAll);
        var registration = new FilterRegistrationBean<>(new SecurityHeadersFilter(properties, Map.copyOf(components)));
        registration.setName("eventConductorSecurityHeaders");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 5);
        return registration;
    }
}
