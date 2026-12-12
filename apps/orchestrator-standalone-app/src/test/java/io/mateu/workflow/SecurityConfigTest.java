package io.mateu.workflow;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.NoOpPasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecurityConfigTest {

    @Test
    @SuppressWarnings("deprecation")
    void aGeneratedPasswordIsNeverPrinted() {
        var config = new SecurityConfig();
        ReflectionTestUtils.setField(config, "enabled", true);
        ReflectionTestUtils.setField(config, "user", "admin");
        ReflectionTestUtils.setField(config, "password", "");
        var out = new ByteArrayOutputStream();
        var original = System.out;
        System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
        String generated;
        try {
            // NoOp keeps the generated password readable, so the test can look for it in the output.
            generated = config.userDetailsManager(NoOpPasswordEncoder.getInstance())
                    .loadUserByUsername("admin").getPassword();
        } finally {
            System.setOut(original);
        }
        assertThat(generated).isNotBlank();
        assertThat(out.toString(StandardCharsets.UTF_8)).doesNotContain(generated);
    }

    static final String HASH = new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder().encode("ci-password");

    @Test
    void configuredUsersLogInWithTheirBCryptHashAndRoles() {
        var config = new SecurityConfig();
        ReflectionTestUtils.setField(config, "enabled", true);
        ReflectionTestUtils.setField(config, "user", "admin");
        ReflectionTestUtils.setField(config, "password", "admin-password");
        var ci = new SecurityConfig.UserEntry();
        ci.setPassword("{bcrypt}" + HASH);
        ci.setRoles(java.util.List.of("eventconductor-deployer"));
        config.setUsers(java.util.Map.of("ci", ci));
        var encoder = new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder();
        var loaded = config.userDetailsManager(encoder).loadUserByUsername("ci");
        assertThat(encoder.matches("ci-password", loaded.getPassword())).isTrue();
        assertThat(loaded.getAuthorities()).extracting(Object::toString).containsExactly("ROLE_eventconductor-deployer");
    }

    @Test
    void aClearPasswordForAConfiguredUserIsRefused() {
        assertThatThrownBy(() -> SecurityConfig.bcryptHash("ci", "ci-password"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("BCrypt");
        assertThat(SecurityConfig.bcryptHash("ci", HASH)).isEqualTo(HASH);
    }

    @Test
    void aTokenGivesItsScopesAndItsRealmRoles() {
        var token = org.springframework.security.oauth2.jwt.Jwt.withTokenValue("t").header("alg", "RS256")
                .subject("4f1c").claim("preferred_username", "ci-bot")
                .claim("scope", "openid eventconductor.deploy")
                .claim("realm_access", java.util.Map.of("roles", java.util.List.of("eventconductor-deployer")))
                .build();
        var authorities = SecurityConfig.authorities(token, java.util.List.of("realm_access.roles", "roles"));
        assertThat(authorities).extracting(Object::toString).containsExactlyInAnyOrder(
                "SCOPE_openid", "SCOPE_eventconductor.deploy", "ROLE_eventconductor-deployer");
        assertThat(SecurityConfig.subject(token)).isEqualTo("ci-bot");
    }
}
