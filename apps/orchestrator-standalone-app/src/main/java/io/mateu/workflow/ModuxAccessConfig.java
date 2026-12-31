package io.mateu.workflow;

import com.nimbusds.jwt.SignedJWT;
import io.mateu.modux.permissions.InternalTokenDecoder;
import io.mateu.modux.permissions.PermissionCatalog;
import io.mateu.modux.permissions.PermissionCheck;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

import java.text.ParseException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Lets people in with the permissions they have in Modux Access, granted for this installation
 * ({@code ec:<installation>}) or for all ({@code *}). On only with {@code workflow.modux-access.installation}:
 * <pre>
 *   workflow.modux-access.installation = bookings
 *   workflow.modux-access.jwk-set-uri  = https://gateway.internal/.well-known/permissions/jwks.json
 *   workflow.modux-access.issuer       = gateway
 *   workflow.modux-access.audience     = eventconductor   (default)
 * </pre>
 *
 * A request with a token of that issuer gets a chain of its own, which opens the reading, the start and the
 * operations of processes, each with its permission, and nothing else. Every other request goes to the chain of
 * {@link SecurityConfig}, as without this configuration.
 */
@Configuration
@ConditionalOnProperty("workflow.modux-access.installation")
public class ModuxAccessConfig {

    private static final String PROCESSES = "/workflow/api/processes";

    @Bean
    @Order(1)
    SecurityFilterChain moduxAccessChain(HttpSecurity http, Environment environment) throws Exception {
        if (!environment.getProperty("eventconductor.security.enabled", Boolean.class, true)) {
            throw new IllegalStateException("workflow.modux-access.installation is set and eventconductor.security.enabled"
                    + " is false: without security nobody's permissions would be checked. Enable it, or remove the installation.");
        }
        var installation = required(environment, "installation");
        if (!installation.matches("[a-z0-9_-]+")) {
            throw new IllegalStateException("workflow.modux-access.installation may only have lower-case letters, digits, - and _: "
                    + installation);
        }
        var issuer = required(environment, "issuer");
        var decoder = InternalTokenDecoder.of(required(environment, "jwk-set-uri"), issuer,
                environment.getProperty("workflow.modux-access.audience", "eventconductor"));
        var permissions = new PermissionCheck(
                PermissionCatalog.read(ModuxAccessConfig.class.getResourceAsStream("/modux-access/permissions.json")),
                who -> who instanceof JwtAuthenticationToken jwt ? grants(jwt.getToken()) : Optional.empty());
        return http
                .securityMatcher(request -> issuedBy(issuer, request))
                .csrf(csrf -> csrf.disable()) // the credential is the token in the header: a browser never adds it by itself
                .sessionManagement(sessions -> sessions.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // no roles: a grant is a permission in an installation, and a role would hold in all of them
                .oauth2ResourceServer(server -> server.jwt(jwt -> jwt.decoder(decoder)
                        .jwtAuthenticationConverter(token -> new JwtAuthenticationToken(token, List.of(), token.getSubject()))))
                .authorizeHttpRequests(requests -> {
                    requests.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll(); // a 404 stays a 404
                    requests.requestMatchers(HttpMethod.GET, PROCESSES, PROCESSES + "/{id}", PROCESSES + "/{id}/steps",
                            PROCESSES + "/{id}/logs").access(may(permissions, "view", installation));
                    requests.requestMatchers(HttpMethod.POST, PROCESSES).access(may(permissions, "start", installation));
                    for (var operation : List.of("cancel", "pause", "resume", "retry", "restart")) {
                        requests.requestMatchers(HttpMethod.POST, PROCESSES + "/{id}/" + operation)
                                .access(may(permissions, operation, installation));
                    }
                    requests.anyRequest().denyAll();
                })
                .build();
    }

    private static AuthorizationManager<RequestAuthorizationContext> may(PermissionCheck permissions, String what, String installation) {
        return (who, request) -> new AuthorizationDecision(permissions.has(who.get(), "processes", what, "ec:" + installation));
    }

    @SuppressWarnings("unchecked")
    private static Optional<Map<String, Object>> grants(Jwt token) {
        return token.getClaims().get("perm") instanceof Map<?, ?> perm ? Optional.of((Map<String, Object>) perm) : Optional.empty();
    }

    /** Who the token says issued it, only to choose the chain: the chain then checks its signature. */
    static boolean issuedBy(String issuer, HttpServletRequest request) {
        var header = request.getHeader("Authorization");
        if (header == null || !header.regionMatches(true, 0, "Bearer ", 0, 7)) return false;
        try {
            return issuer.equals(SignedJWT.parse(header.substring(7).trim()).getJWTClaimsSet().getIssuer());
        } catch (ParseException | IllegalArgumentException e) {
            return false;
        }
    }

    private static String required(Environment environment, String name) {
        var value = environment.getProperty("workflow.modux-access." + name);
        if (value == null || value.isBlank()) throw new IllegalStateException("workflow.modux-access." + name + " is not set");
        return value.trim();
    }
}
