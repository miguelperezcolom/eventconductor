package io.mateu.workflow;

import io.mateu.workflow.infra.config.HttpWorkersProperties;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * HTTP Basic auth — and, when configured, OAuth2 bearer tokens — for the orchestrator app.
 *
 * Disabled when {@code eventconductor.security.enabled=false}. In that case
 * the filter chain is permitAll — useful for tests and local development.
 *
 * Configuration:
 * <pre>
 *   eventconductor.security.enabled = true|false  (default true)
 *   eventconductor.security.user    = admin       (default)
 *   eventconductor.security.password = &lt;secret&gt;  (mandatory; if blank a random
 *                                                  one is generated and NOT shown,
 *                                                  so nobody can log in)
 *   # more Basic users, each with a BCrypt hash (never a clear password) and roles:
 *   eventconductor.security.users.ci.password = {bcrypt}$2a$10$...
 *   eventconductor.security.users.ci.roles    = eventconductor-deployer
 *   # OAuth2 bearer tokens (JWT), on when either is set:
 *   spring.security.oauth2.resourceserver.jwt.issuer-uri  = https://idp.example.com/realms/acme
 *   spring.security.oauth2.resourceserver.jwt.jwk-set-uri = https://idp.example.com/.../certs
 * </pre>
 *
 * A token's {@code scope}/{@code scp} claim becomes its scopes ({@code SCOPE_x}) and the claims named by
 * {@code workflow.security.claims.roles} (default {@code realm_access.roles,roles}) its roles
 * ({@code ROLE_x}) — what {@code workflow.deployment.required-scopes}/{@code required-roles} and flow
 * authorization compare against.
 *
 * The deployment API ({@code PUT/DELETE /workflow/api/definitions/{id}}) is let through the chain
 * unauthenticated so a deployment API key ({@code X-Api-Key}) can reach it: Basic credentials or a token
 * sent with it are still authenticated, and the endpoint itself refuses a caller without a key, an
 * identity holding the deploy role, or the explicit local-only opt-in.
 *
 * The worker API ({@code /workflow/api/workers/**}) is let through when the request carries a key listed in
 * {@code workflow.workers.http.api-keys}: HTTP workers authenticate with that key alone, and the chain would
 * otherwise answer 401 before the engine could check it. A worker request without such a key is authenticated
 * by the chain like any other.
 *
 * The git-import webhook ({@code POST /workflow/webhooks/{provider}}) is let through when a webhook secret is set
 * ({@code workflow.git-import.webhook-secret} or {@code tasks.git-import.webhook-secret}): the endpoint then refuses
 * anything not signed with it (401). Without a secret it stays behind HTTP Basic.
 */
@Configuration
@ConfigurationProperties(prefix = "eventconductor.security")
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

    /** Extra Basic users: name → BCrypt hash and roles (bound from eventconductor.security.users.*). */
    private Map<String, UserEntry> users = new LinkedHashMap<>();

    public Map<String, UserEntry> getUsers() { return users; }
    public void setUsers(Map<String, UserEntry> users) { this.users = users == null ? new LinkedHashMap<>() : users; }

    /** One configured Basic user. */
    public static class UserEntry {
        private String password;
        private List<String> roles = new ArrayList<>();
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
        public List<String> getRoles() { return roles; }
        public void setRoles(List<String> roles) { this.roles = roles == null ? new ArrayList<>() : roles; }
    }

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
                log.warn("EventConductor: no SECURITY_PASSWORD (eventconductor.security.password) is set, so user '{}'"
                        + " got a random password that is not shown anywhere: nobody can log in. Set SECURITY_PASSWORD"
                        + " to a password of your choosing (in Kubernetes, from a Secret), or SECURITY_ENABLED=false"
                        + " for local experimentation only.", user);
            }
        }
        UserDetails admin = User.withUsername(user)
            .password(encoder.encode(effectivePassword))
            .roles("ADMIN")
            .build();
        var manager = new InMemoryUserDetailsManager(admin);
        users.forEach((name, entry) -> manager.createUser(User.withUsername(name)
            .password(bcryptHash(name, entry.getPassword()))
            .roles(entry.getRoles().stream().filter(r -> r != null && !r.isBlank()).map(String::trim).toArray(String[]::new))
            .build()));
        return manager;
    }

    /**
     * The BCrypt hash a configured user's password must be — {@code {bcrypt}$2a$...} or {@code $2a$...}. A
     * clear password is refused at startup: configuration ends up in repositories and dashboards.
     */
    static String bcryptHash(String name, String configured) {
        var value = configured == null ? "" : configured.trim();
        if (value.startsWith("{bcrypt}")) value = value.substring("{bcrypt}".length());
        if (!value.matches("\\$2[aby]?\\$\\d{2}\\$[./A-Za-z0-9]{53}")) {
            throw new IllegalStateException("eventconductor.security.users." + name + ".password must be a BCrypt hash"
                + " ({bcrypt}$2a$10$...), not a clear password. Generate one with: htpasswd -bnBC 10 '' <password> | tr -d ':'");
        }
        return value;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http, Environment environment,
            ObjectProvider<HttpWorkersProperties> httpWorkers) throws Exception {
        if (!enabled) {
            // Open to anyone, so open to any page in a browser on a machine that reaches it: the same check applies.
            return http
                .csrf(csrf -> csrf.disable())
                .addFilterBefore(crossSiteGuard(), org.springframework.security.web.authentication.AnonymousAuthenticationFilter.class)
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .build();
        }
        http
            // No CSRF tokens: the API is for machines. But a browser that signed in to the consoles with HTTP Basic
            // sends those credentials with whatever another site makes it post, so state-changing requests a browser
            // sends for another site are refused (Sec-Fetch-Site / Origin); machine clients send neither header.
            .csrf(csrf -> csrf.disable())
            .addFilterBefore(crossSiteGuard(), org.springframework.security.web.authentication.www.BasicAuthenticationFilter.class)
            .authorizeHttpRequests(auth -> auth
                // Publicly readable health probes for Kubernetes / load balancers.
                .requestMatchers("/actuator/health/**", "/actuator/info").permitAll()
                // The engine's public signing keys. Workers verify task assertions against them, and an identity
                // provider verifies the engine's subject tokens for token exchange. Neither has credentials for
                // this chain; behind it, every assertion was "unreadable" and every exchange refused.
                .requestMatchers(HttpMethod.GET, "/workflow/.well-known/jwks.json").permitAll()
                // The deployment API decides itself (API key, deploy role, or 404 when disabled).
                .requestMatchers(HttpMethod.PUT, "/workflow/api/definitions/*").permitAll()
                .requestMatchers(HttpMethod.DELETE, "/workflow/api/definitions/*").permitAll()
                // HTTP workers with a worker key: the engine checks the key and the key opens nothing else.
                .requestMatchers(request -> carriesWorkerKey(request, httpWorkers.getIfAvailable())).permitAll()
                // The git-import webhook, when it has a secret of its own: a git provider cannot answer a Basic
                // challenge, and the endpoint checks the signature (or token) itself. Without a secret it stays
                // behind the chain, where a provider has to send Basic credentials in the payload URL.
                .requestMatchers(request -> gitWebhookSigned(environment) && isWebhookPost(request, "/workflow/webhooks/")).permitAll()
                .anyRequest().authenticated())
            .httpBasic(httpBasic -> {});
        if (jwtConfigured(environment)) {
            List<String> roleClaims = List.of(environment.getProperty("workflow.security.claims.roles",
                "realm_access.roles,roles").split(","));
            http.oauth2ResourceServer(oauth2 -> oauth2.jwt(jwt -> jwt.jwtAuthenticationConverter(
                token -> new JwtAuthenticationToken(token, authorities(token, roleClaims), subject(token)))));
            log.info("EventConductor: OAuth2 bearer tokens (JWT) are accepted beside HTTP Basic.");
        }
        return http.build();
    }

    /** A request to the worker API whose {@code X-Api-Key} is one of {@code workflow.workers.http.api-keys}. */
    static boolean carriesWorkerKey(HttpServletRequest request, HttpWorkersProperties httpWorkers) {
        if (httpWorkers == null) {
            return false;
        }
        var path = request.getRequestURI().substring(request.getContextPath().length());
        return path.startsWith("/workflow/api/workers/")
                && httpWorkers.workerCredential(request.getHeader("X-Api-Key")) != null;
    }

    /**
     * Whether the git-import webhook checks a signature of its own: {@code workflow.git-import.webhook-secret}, or
     * {@code tasks.git-import.webhook-secret}, which the endpoint falls back to. Only then is it let past Basic.
     */
    static boolean gitWebhookSigned(Environment environment) {
        return hasText(environment.getProperty("workflow.git-import.webhook-secret"))
            || hasText(environment.getProperty("tasks.git-import.webhook-secret"));
    }

    /** A {@code POST <prefix><provider>}: one path segment after the prefix, nothing else. */
    static boolean isWebhookPost(HttpServletRequest request, String prefix) {
        if (!"POST".equals(request.getMethod())) return false;
        var path = request.getRequestURI().substring(request.getContextPath().length());
        if (!path.startsWith(prefix)) return false;
        var provider = path.substring(prefix.length());
        return provider.matches("[A-Za-z0-9_-]+");
    }

    static boolean jwtConfigured(Environment environment) {
        return hasText(environment.getProperty("spring.security.oauth2.resourceserver.jwt.issuer-uri"))
            || hasText(environment.getProperty("spring.security.oauth2.resourceserver.jwt.jwk-set-uri"));
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    /** {@code preferred_username}, else {@code sub}: the name the audit log and the console show. */
    static String subject(Jwt token) {
        var preferred = token.getClaimAsString("preferred_username");
        return hasText(preferred) ? preferred : token.getSubject();
    }

    /** Scopes as {@code SCOPE_x} (claims scope / scp), roles as {@code ROLE_x} (the configured claims, dotted paths). */
    static Collection<GrantedAuthority> authorities(Jwt token, List<String> roleClaims) {
        var granted = new ArrayList<GrantedAuthority>();
        for (var claim : List.of("scope", "scp")) {
            for (var scope : values(token.getClaims().get(claim))) granted.add(new SimpleGrantedAuthority("SCOPE_" + scope));
        }
        for (var path : roleClaims) {
            Object value = token.getClaims();
            for (var part : path.trim().split("\\.")) {
                value = value instanceof Map<?, ?> map ? map.get(part) : null;
            }
            for (var role : values(value)) granted.add(new SimpleGrantedAuthority("ROLE_" + role));
        }
        return granted;
    }

    private static List<String> values(Object claim) {
        if (claim instanceof Collection<?> many) {
            return many.stream().filter(v -> v != null).map(String::valueOf).filter(v -> !v.isBlank()).toList();
        }
        if (claim instanceof String text) {
            return java.util.Arrays.stream(text.split("[ ,]+")).filter(v -> !v.isBlank()).toList();
        }
        return List.of();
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
