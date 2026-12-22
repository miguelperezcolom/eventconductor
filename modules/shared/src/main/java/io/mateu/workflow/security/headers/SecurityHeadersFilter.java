package io.mateu.workflow.security.headers;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Adds the browser security headers of {@link SecurityHeadersProperties} to every response, before
 * the request is handled, so whatever the handler (or Spring Security) sets later still wins for
 * that header. Headers are computed once: the configuration is fixed at start-up.
 */
public class SecurityHeadersFilter extends OncePerRequestFilter {

    private final Map<String, String> headers;

    public SecurityHeadersFilter(SecurityHeadersProperties p, Map<String, String> webComponents) {
        var h = new LinkedHashMap<String, String>();
        put(h, "Content-Security-Policy", csp(p, webComponents));
        put(h, "Permissions-Policy", p.getPermissionsPolicy());
        put(h, "Referrer-Policy", p.getReferrerPolicy());
        put(h, "X-Content-Type-Options", p.getContentTypeOptions());
        put(h, "Cross-Origin-Opener-Policy", p.getCrossOriginOpenerPolicy());
        put(h, "Cross-Origin-Resource-Policy", p.getCrossOriginResourcePolicy());
        put(h, "X-Frame-Options", p.getFrameOptions());
        this.headers = Map.copyOf(h);
    }

    Map<String, String> headers() {
        return headers;
    }

    private static void put(Map<String, String> h, String name, String value) {
        if (value != null && !value.isBlank()) h.put(name, value.trim());
    }

    static String csp(SecurityHeadersProperties p, Map<String, String> webComponents) {
        var policy = p.getContentSecurityPolicy();
        if (policy == null || policy.isBlank()) return null;
        var sources = new LinkedHashSet<String>();
        webComponents.values().forEach(url -> origin(url).ifPresent(sources::add));
        if (p.getExtraScriptSources() != null) {
            for (var s : p.getExtraScriptSources().trim().split("\\s+")) if (!s.isBlank()) sources.add(s);
        }
        var scriptSources = sources.isEmpty() ? "" : " " + String.join(" ", sources);
        var frameAncestors = p.getFrameAncestors() == null || p.getFrameAncestors().isBlank()
                ? "'none'" : p.getFrameAncestors().trim();
        return policy.replace("{script-sources}", scriptSources).replace("{frame-ancestors}", frameAncestors);
    }

    /** The origin of an absolute https module url; relative ones are covered by 'self'. */
    private static java.util.Optional<String> origin(String url) {
        if (url == null || !url.startsWith("https://")) return java.util.Optional.empty();
        try {
            var u = URI.create(url.trim());
            if (u.getHost() == null || u.getHost().isBlank()) return java.util.Optional.empty();
            return java.util.Optional.of("https://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : ""));
        } catch (IllegalArgumentException e) {
            return java.util.Optional.empty();
        }
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        headers.forEach((name, value) -> {
            if (!response.containsHeader(name)) response.setHeader(name, value);
        });
        chain.doFilter(request, response);
    }
}
