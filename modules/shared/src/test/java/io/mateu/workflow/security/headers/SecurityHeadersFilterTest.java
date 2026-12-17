package io.mateu.workflow.security.headers;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class SecurityHeadersFilterTest {

    @Test
    void sendsTheSecureDefaults() throws Exception {
        var response = run(new SecurityHeadersProperties(), Map.of());
        var csp = response.getHeader("Content-Security-Policy");
        assertThat(csp).contains("default-src 'self'", "script-src 'self';", "object-src 'none'",
                "frame-ancestors 'self'").doesNotContain("unsafe-eval", "{");
        assertThat(response.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(response.getHeader("Referrer-Policy")).isEqualTo("strict-origin-when-cross-origin");
        assertThat(response.getHeader("Permissions-Policy")).contains("camera=()");
        assertThat(response.getHeader("Cross-Origin-Opener-Policy")).isEqualTo("same-origin");
        assertThat(response.getHeader("Cross-Origin-Resource-Policy")).isEqualTo("same-site");
        assertThat(response.getHeader("X-Frame-Options")).isEqualTo("SAMEORIGIN");
    }

    @Test
    void allowsTheOriginsOfRegisteredWebComponents() throws Exception {
        var csp = run(new SecurityHeadersProperties(), Map.of(
                "star-rating", "https://cdn.example.com/c/star-rating.js",
                "local-one", "/components/local.js",
                "evil", "javascript:alert(1)")).getHeader("Content-Security-Policy");
        assertThat(csp).contains("script-src 'self' https://cdn.example.com;").doesNotContain("javascript:");
    }

    @Test
    void isConfigurable() throws Exception {
        var p = new SecurityHeadersProperties();
        p.setFrameAncestors("'self' vscode-webview:");
        p.setCrossOriginResourcePolicy("");
        p.setExtraScriptSources("https://scripts.example.org");
        var response = run(p, Map.of());
        assertThat(response.getHeader("Content-Security-Policy"))
                .contains("frame-ancestors 'self' vscode-webview:", "script-src 'self' https://scripts.example.org;");
        assertThat(response.containsHeader("Cross-Origin-Resource-Policy")).isFalse();
    }

    @Test
    void leavesAHeaderTheApplicationAlreadySet() throws Exception {
        var request = new MockHttpServletRequest();
        var response = new MockHttpServletResponse();
        response.setHeader("Content-Security-Policy", "default-src 'none'");
        new SecurityHeadersFilter(new SecurityHeadersProperties(), Map.of())
                .doFilter(request, response, new MockFilterChain());
        assertThat(response.getHeaders("Content-Security-Policy")).containsExactly("default-src 'none'");
    }

    private static MockHttpServletResponse run(SecurityHeadersProperties p, Map<String, String> components)
            throws Exception {
        var response = new MockHttpServletResponse();
        new SecurityHeadersFilter(p, components).doFilter(new MockHttpServletRequest(), response, new MockFilterChain());
        return response;
    }
}
