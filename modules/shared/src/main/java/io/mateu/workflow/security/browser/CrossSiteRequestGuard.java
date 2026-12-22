package io.mateu.workflow.security.browser;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.Collection;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Refuses a state-changing request that a browser sends on behalf of another site.
 *
 * <p>A browser attaches credentials it holds for a site — HTTP Basic credentials typed at a prompt, cookies — to
 * requests other sites make it send. A filter chain that authenticates with HTTP Basic and has no CSRF tokens (the
 * standalone apps: their API is for machines) would act on such a request. This guard tells them apart by the
 * headers browsers add and pages cannot forge: {@code Sec-Fetch-Site}, and {@code Origin} where an older browser
 * sends no fetch metadata. Machine clients (workers, plugins, scripts, webhooks) send neither and are not affected.
 *
 * <ul>
 *   <li>{@code GET}, {@code HEAD}, {@code OPTIONS} and {@code TRACE} always pass.</li>
 *   <li>{@code Sec-Fetch-Site: same-origin} or {@code none} (typed by the user) passes; {@code same-site} and
 *       {@code cross-site} pass only from a trusted origin.</li>
 *   <li>Without {@code Sec-Fetch-Site}, an {@code Origin} must name this host (the {@code Host}, or the first
 *       {@code X-Forwarded-Host}) or a trusted origin; {@code Origin: null} never passes.</li>
 *   <li>A request with neither header passes: it does not come from a browser page.</li>
 * </ul>
 */
public class CrossSiteRequestGuard extends OncePerRequestFilter {

    /** The status of a refusal. */
    public static final int REFUSED = HttpServletResponse.SC_FORBIDDEN;

    /** The (plain text) body of a refusal. */
    public static final String MESSAGE = "Cross-site request refused: this endpoint only accepts requests from its own"
            + " pages or from non-browser clients";

    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");

    private final Set<String> trustedOrigins;

    /** @param trustedOrigins origins ({@code https://ops.example.com}) whose pages may call the API from a browser */
    public CrossSiteRequestGuard(Collection<String> trustedOrigins) {
        this.trustedOrigins = trustedOrigins == null ? Set.of() : trustedOrigins.stream()
                .map(CrossSiteRequestGuard::normalizedOrigin).filter(o -> o != null)
                .collect(Collectors.toUnmodifiableSet());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (refuses(request.getMethod(), request.getHeader("Sec-Fetch-Site"), request.getHeader("Origin"),
                request.getHeader("Host"), request.getHeader("X-Forwarded-Host"))) {
            response.setStatus(REFUSED);
            response.setContentType("text/plain;charset=UTF-8");
            response.getWriter().write(MESSAGE);
            return;
        }
        chain.doFilter(request, response);
    }

    /** Whether a request with this method and these headers must be refused. */
    public boolean refuses(String method, String secFetchSite, String origin, String host, String forwardedHost) {
        if (method == null || SAFE_METHODS.contains(method.toUpperCase(Locale.ROOT))) {
            return false;
        }
        if (secFetchSite != null && !secFetchSite.isBlank()) {
            var site = secFetchSite.trim().toLowerCase(Locale.ROOT);
            if (site.equals("same-origin") || site.equals("none")) {
                return false;
            }
            return !trusted(origin);
        }
        if (origin == null || origin.isBlank()) {
            return false;
        }
        if (trusted(origin)) {
            return false;
        }
        var originAuthority = authority(origin);
        if (originAuthority == null) {
            return true; // "null" (sandboxed frames, file:) or unreadable
        }
        var own = forwardedHost != null && !forwardedHost.isBlank() ? forwardedHost.split(",")[0].trim() : host;
        return own == null || !originAuthority.equalsIgnoreCase(withoutDefaultPort(own, originScheme(origin)));
    }

    private boolean trusted(String origin) {
        var normalized = normalizedOrigin(origin);
        return normalized != null && trustedOrigins.contains(normalized);
    }

    /** {@code scheme://host[:port]} in lower case without a default port, or null when it is not an origin. */
    static String normalizedOrigin(String origin) {
        var authority = authority(origin);
        return authority == null ? null : originScheme(origin) + "://" + authority;
    }

    private static String originScheme(String origin) {
        return URI.create(origin.trim()).getScheme().toLowerCase(Locale.ROOT);
    }

    /** {@code host[:port]} of an origin, without a default port; null for "null" or anything unreadable. */
    private static String authority(String origin) {
        if (origin == null) {
            return null;
        }
        try {
            var uri = URI.create(origin.trim());
            var scheme = uri.getScheme();
            if (uri.getHost() == null || scheme == null
                    || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
                return null;
            }
            var host = uri.getHost().toLowerCase(Locale.ROOT);
            var port = uri.getPort();
            var defaultPort = scheme.equalsIgnoreCase("https") ? 443 : 80;
            return port < 0 || port == defaultPort ? host : host + ":" + port;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String withoutDefaultPort(String hostHeader, String scheme) {
        var h = hostHeader.trim().toLowerCase(Locale.ROOT);
        var defaultSuffix = scheme.equals("https") ? ":443" : ":80";
        return h.endsWith(defaultSuffix) ? h.substring(0, h.length() - defaultSuffix.length()) : h;
    }
}
