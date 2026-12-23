package io.mateu.workflow;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

import java.util.UUID;

/**
 * HTTP Basic auth for the forms app. See orchestrator's SecurityConfig for
 * configuration details — same property keys apply.
 */
@Configuration
public class SecurityConfig {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(SecurityConfig.class);

    /** Read for the trusted origins: a comma-separated value or a YAML list both bind. */
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.core.env.Environment environment;

    @Value("${eventconductor.security.enabled:true}")
    private boolean enabled;

    @Value("${eventconductor.security.user:admin}")
    private String user;

    @Value("${eventconductor.security.password:}")
    private String password;

    /**
     * The task admin roles ({@code forms.tasks.admin-roles}), given to the built-in login and to nobody else: it is
     * this app's one operator, who corrects and deletes task records. A user forwarded by a gateway keeps only the
     * roles their token names.
     */
    @Value("${forms.tasks.admin-roles:task-admin}")
    private java.util.List<String> taskAdminRoles;

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public InMemoryUserDetailsManager userDetailsManager(PasswordEncoder encoder) {
        String effectivePassword = password;
        if (effectivePassword == null || effectivePassword.isBlank()) {
            effectivePassword = UUID.randomUUID().toString();
            // The password is not shown: stdout ends up in log aggregators, where anyone reading the
            // logs would hold an admin credential. Nobody can log in until one is set.
            if (enabled) {
                log.warn("EventConductor (forms): no SECURITY_PASSWORD (eventconductor.security.password) is set, so user '{}'"
                        + " got a random password that is not shown anywhere: nobody can log in. Set SECURITY_PASSWORD"
                        + " to a password of your choosing (in Kubernetes, from a Secret), or SECURITY_ENABLED=false"
                        + " for local experimentation only.", user);
            }
        }
        UserDetails admin = User.withUsername(user)
            .password(encoder.encode(effectivePassword))
            .roles(builtInLoginRoles())
            .build();
        return new InMemoryUserDetailsManager(admin);
    }

    /** {@code ADMIN} and the task admin roles, as Spring wants them (without the {@code ROLE_} prefix). */
    String[] builtInLoginRoles() {
        var roles = new java.util.LinkedHashSet<String>();
        roles.add("ADMIN");
        if (taskAdminRoles != null) {
            taskAdminRoles.stream()
                    .filter(java.util.Objects::nonNull)
                    .map(String::strip)
                    .map(role -> role.startsWith("ROLE_") ? role.substring("ROLE_".length()) : role)
                    .filter(role -> !role.isEmpty())
                    .forEach(roles::add);
        }
        return roles.toArray(String[]::new);
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        if (!enabled) {
            // Open to anyone, so open to any page in a browser on a machine that reaches it: the same check applies.
            return http
                .csrf(csrf -> csrf.disable())
                .addFilterBefore(crossSiteGuard(), org.springframework.security.web.authentication.AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .build();
        }
        return http
            // No CSRF tokens: the API is for machines. But a browser that signed in to the consoles with HTTP Basic
            // sends those credentials with whatever another site makes it post, so state-changing requests a browser
            // sends for another site are refused (Sec-Fetch-Site / Origin); machine clients send neither header.
            .csrf(csrf -> csrf.disable())
            .addFilterBefore(crossSiteGuard(), org.springframework.security.web.authentication.www.BasicAuthenticationFilter.class)
            .authorizeHttpRequests(auth -> auth
                .requestMatchers("/actuator/health/**", "/actuator/info").permitAll()
                // The git-import webhook, when it has a secret of its own: a git provider cannot answer a Basic
                // challenge, and the endpoint checks the signature (or token) itself. Without a secret it stays
                // behind the chain, where a provider has to send Basic credentials in the payload URL.
                .requestMatchers(request -> gitWebhookSigned() && isWebhookPost(request)).permitAll()
                .anyRequest().authenticated())
            .httpBasic(httpBasic -> {})
            .build();
    }

    /** Whether {@code forms.git-import.webhook-secret} is set: only then is the git-import webhook let past Basic. */
    boolean gitWebhookSigned() {
        var secret = environment.getProperty("forms.git-import.webhook-secret");
        return secret != null && !secret.isBlank();
    }

    /** A {@code POST /forms/webhooks/<provider>}: one path segment after the prefix, nothing else. */
    static boolean isWebhookPost(jakarta.servlet.http.HttpServletRequest request) {
        if (!"POST".equals(request.getMethod())) return false;
        var path = request.getRequestURI().substring(request.getContextPath().length());
        if (!path.startsWith("/forms/webhooks/")) return false;
        return path.substring("/forms/webhooks/".length()).matches("[A-Za-z0-9_-]+");
    }

    /**
     * Refuses state-changing requests a browser sends for another site. Trusted: {@code
     * eventconductor.security.trusted-origins} (whose pages may call the API from a browser) and Mateu's CORS
     * allow-list {@code mateu.cors.allowed-origins}.
     */
    private io.mateu.workflow.security.browser.CrossSiteRequestGuard crossSiteGuard() {
        var binder = org.springframework.boot.context.properties.bind.Binder.get(environment);
        var origins = new java.util.ArrayList<String>();
        for (var name : java.util.List.of("eventconductor.security.trusted-origins", "mateu.cors.allowed-origins")) {
            binder.bind(name, org.springframework.boot.context.properties.bind.Bindable.listOf(String.class))
                    .ifBound(origins::addAll);
        }
        return new io.mateu.workflow.security.browser.CrossSiteRequestGuard(origins);
    }
}
