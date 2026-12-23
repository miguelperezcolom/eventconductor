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
 *   <li>{@code GET} (or {@code HEAD}) to the worker task stream ({@code /workflow/api/workers/stream}) is judged like a
 *       {@code POST}: opening it leases tasks. A browser's request there ({@code User-Agent: Mozilla/…}) passes only when
 *       it is provably same-origin or comes from a trusted origin, since over plain HTTP nothing else identifies it.</li>
 *   <li>Mateu's own endpoints ({@code /mateu/**}) are left to Mateu, which accepts only JSON bodies there (a
 *       cross-site page cannot send one without a CORS preflight) and applies {@code mateu.cors.allowed-origins}.</li>
 * </ul>
 *
 * <p>Behind a reverse proxy the browser's {@code Sec-Fetch-Site} is unaffected by a rewritten {@code Host}; the
 * {@code Origin} fallback compares with {@code X-Forwarded-Host} or {@code Forwarded: host=} when present.
 */
public class CrossSiteRequestGuard extends OncePerRequestFilter {

    /** The status of a refusal. */
    public static final int REFUSED = HttpServletResponse.SC_FORBIDDEN;

    /** The (plain text) body of a refusal. */
    public static final String MESSAGE = "Cross-site request refused: this endpoint only accepts requests from its own"
            + " pages or from non-browser clients";

    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");

    /** GETs that change state: opening a worker task stream leases tasks to it. */
    private static final java.util.List<String> STATE_CHANGING_GETS = java.util.List.of("/workflow/api/workers/stream");

    private final Set<String> trustedOrigins;

    /** @param trustedOrigins origins ({@code https://ops.example.com}) whose pages may call the API from a browser */
    public CrossSiteRequestGuard(Collection<String> trustedOrigins) {
        this(trustedOrigins, false);
    }

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(CrossSiteRequestGuard.class);

    private final boolean enginePathsOnly;

    /**
     * @param trustedOrigins  origins whose pages may call the API from a browser; a trailing {@code /} is ignored, and an
     *                        entry that is not an origin is left out with a warning
     * @param enginePathsOnly judge only the engine's own API paths (an application that embeds the engine)
     */
    public CrossSiteRequestGuard(Collection<String> trustedOrigins, boolean enginePathsOnly) {
        this.enginePathsOnly = enginePathsOnly;
        var origins = new java.util.LinkedHashSet<String>();
        if (trustedOrigins != null) {
            for (var entry : trustedOrigins) {
                if (entry == null || entry.isBlank()) continue;
                var trimmed = entry.trim();
                while (trimmed.endsWith("/") && !trimmed.endsWith("://")) trimmed = trimmed.substring(0, trimmed.length() - 1);
                var origin = normalizedOrigin(trimmed);
                if (origin == null) {
                    log.warn("EventConductor: trusted origin '{}' ignored: an origin is scheme://host[:port] (http or https),"
                            + " with no path, query or user", entry);
                } else {
                    origins.add(origin);
                }
            }
        }
        this.trustedOrigins = Set.copyOf(origins);
    }

    /** The engine's own API: never handed to Mateu's rules, whatever the rest of the path says. */
    private static final java.util.List<String> ENGINE_PATHS =
            java.util.List.of("/workflow/api/", "/workflow/internal/", "/forms/api/", "/rules/api/");

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        if (concernsEnginePath(request)) return false;
        if (enginePathsOnly) return true;
        // Mateu's endpoints are left to Mateu — only when the path reads the same in every way, and plainly
        var container = containerPath(request);
        var clean = !suspicious(request.getRequestURI());
        return clean && (container.startsWith("/mateu/") || container.contains("/mateu/v3/") || container.endsWith("/mateu/mcp"));
    }

    /**
     * Whether a request may reach one of the engine's paths. Read three ways — as the container resolved it
     * ({@code servletPath + pathInfo}), as Spring's handler mapping reads it, and from the raw URI decoded with every
     * {@code ;} parameter taken out — and a path that is not plain ({@code ;}, an encoded slash, backslash or
     * percent, dot segments, doubled slashes) counts as one too. Over-including costs an honest caller nothing: the
     * check only ever refuses a request a browser sends for another site.
     */
    static boolean concernsEnginePath(HttpServletRequest request) {
        if (suspicious(request.getRequestURI())) return true;
        for (var path : java.util.List.of(containerPath(request), pathOf(request), rawPath(request))) {
            if (ENGINE_PATHS.stream().anyMatch(prefix -> path.startsWith(prefix) || path.contains(prefix))) return true;
        }
        return false;
    }

    /** What the container resolved: {@code servletPath + pathInfo}, decoded and normalised by it. */
    static String containerPath(HttpServletRequest request) {
        var servletPath = request.getServletPath() == null ? "" : request.getServletPath();
        var pathInfo = request.getPathInfo() == null ? "" : request.getPathInfo();
        return servletPath + pathInfo;
    }

    /** The raw URI, percent-decoded, with every {@code ;…} segment parameter taken out and slashes collapsed. */
    static String rawPath(HttpServletRequest request) {
        var uri = request.getRequestURI() == null ? "" : request.getRequestURI();
        var noParams = uri.replaceAll(";[^/]*", "");
        try {
            noParams = java.net.URLDecoder.decode(noParams.replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException unreadable) {
            return "/workflow/api/"; // cannot be read cleanly: treated as an engine path
        }
        return noParams.replaceAll("/{2,}", "/");
    }

    /** A raw URI that is not plain: {@code ;}, {@code %2f}, {@code %5c}, {@code %25}, {@code %2e}, a backslash, {@code //}, dot segments. */
    static boolean suspicious(String uri) {
        if (uri == null) return true;
        var lower = uri.toLowerCase(Locale.ROOT);
        return lower.indexOf(';') >= 0 || lower.contains("%2f") || lower.contains("%5c") || lower.contains("%25")
                || lower.contains("%2e") || lower.contains("%3b") || lower.indexOf('\\') >= 0 || lower.contains("//")
                || lower.contains("/./") || lower.contains("/../") || lower.endsWith("/.") || lower.endsWith("/..");
    }

    /**
     * The path as the handler mapping sees it: decoded, without {@code ;} parameters, within the application and —
     * when the dispatcher is mapped to a prefix ({@code spring.mvc.servlet.path}) — within that mapping.
     */
    static String pathOf(HttpServletRequest request) {
        var helper = new org.springframework.web.util.UrlPathHelper();
        helper.setRemoveSemicolonContent(true);
        helper.setUrlDecode(true);
        String path;
        try {
            path = helper.getPathWithinApplication(request);
        } catch (RuntimeException unreadable) {
            return "/workflow/api/";
        }
        if (path == null) return "";
        var servletPath = request.getServletPath();
        if (request.getPathInfo() != null && servletPath != null && !servletPath.isEmpty() && path.startsWith(servletPath)) {
            path = path.substring(servletPath.length()); // a prefix mapping: /api/* serves /api/workflow/api/…
            if (!path.startsWith("/")) path = "/" + path;
        }
        return path.replaceAll("/{2,}", "/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var method = request.getMethod();
        boolean stateChangingGet = ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method))
                && (STATE_CHANGING_GETS.stream().anyMatch(stream -> java.util.stream.Stream.of(containerPath(request),
                        pathOf(request), rawPath(request)).anyMatch(path -> path.startsWith(stream) || path.contains(stream)))
                    || (suspicious(request.getRequestURI()) && rawPath(request).contains("/stream")));
        if (stateChangingGet) {
            method = "POST"; // judged as what it does (Spring serves HEAD with the GET handler)
        }
        boolean refused = refuses(method, request.getHeader("Sec-Fetch-Site"), request.getHeader("Origin"),
                request.getHeader("Host"), forwardedHost(request));
        if (!refused && stateChangingGet) {
            refused = browserNotProvablySameOrigin(request.getHeader("User-Agent"), request.getHeader("Sec-Fetch-Site"),
                    request.getHeader("Origin"));
        }
        if (refused) {
            response.setStatus(REFUSED);
            response.setContentType("text/plain;charset=UTF-8");
            response.getWriter().write(MESSAGE);
            return;
        }
        chain.doFilter(request, response);
    }

    /** The host the browser used when a proxy rewrote {@code Host}: {@code X-Forwarded-Host}, else {@code Forwarded: host=}. */
    static String forwardedHost(HttpServletRequest request) {
        var xfh = request.getHeader("X-Forwarded-Host");
        if (xfh != null && !xfh.isBlank()) return xfh;
        var forwarded = request.getHeader("Forwarded");
        if (forwarded == null) return null;
        for (var part : forwarded.split(",")[0].split(";")) {
            var kv = part.trim();
            if (kv.regionMatches(true, 0, "host=", 0, 5)) {
                var value = kv.substring(5).trim();
                return value.startsWith("\"") && value.endsWith("\"") && value.length() > 1
                        ? value.substring(1, value.length() - 1) : value;
            }
        }
        return null;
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

    /**
     * For a state-changing GET: a browser's request passes only when it is provably same-origin ({@code Sec-Fetch-Site:
     * same-origin}) or names a trusted Origin. Over plain HTTP on a name other than localhost browsers send no fetch
     * metadata, and an {@code <img>} or a no-cors {@code fetch} GET carries no Origin, so nothing else tells a page's
     * request apart. Every browser's {@code User-Agent} starts with {@code Mozilla/}, and a page cannot change it for
     * such a request; worker clients (Java's and Python's HTTP clients, curl, Node, Go, OkHttp…) send their own.
     */
    boolean browserNotProvablySameOrigin(String userAgent, String secFetchSite, String origin) {
        if (userAgent == null || !userAgent.startsWith("Mozilla/")) return false;
        if (secFetchSite != null && secFetchSite.trim().equalsIgnoreCase("same-origin")) return false;
        return !trusted(origin);
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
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
        var parsed = parse(origin, false);
        return parsed == null ? "http" : parsed[0];
    }

    /** {@code host[:port]} of an origin, without a default port; null for "null" or anything unreadable. */
    private static String authority(String origin) {
        var parsed = parse(origin, false);
        return parsed == null ? null : parsed[1] + parsed[2];
    }

    /**
     * {scheme, host, ":port" or ""} of {@code scheme://host[:port]} (with a path only when {@code withPath}), read by
     * hand: {@link URI#getHost()} refuses host names with an underscore ({@code ec_engine}), which Docker Compose
     * service names often have, and an origin it could not read was refused.
     */
    private static String[] parse(String value, boolean withPath) {
        if (value == null) return null;
        var v = value.trim();
        var sep = v.indexOf("://");
        if (sep <= 0) return null;
        var scheme = v.substring(0, sep).toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) return null;
        var rest = v.substring(sep + 3);
        var end = rest.length();
        for (var stop : new char[] {'/', '?', '#'}) {
            var at = rest.indexOf(stop);
            if (at >= 0 && at < end) end = at;
        }
        if (!withPath && end != rest.length()) return null;
        var authority = rest.substring(0, end).toLowerCase(Locale.ROOT);
        if (authority.isEmpty() || authority.contains("@")) return null;
        String host = authority, port = "";
        if (authority.startsWith("[")) { // IPv6 literal
            var close = authority.indexOf(']');
            if (close < 0) return null;
            host = authority.substring(0, close + 1);
            var after = authority.substring(close + 1);
            if (!after.isEmpty() && !after.matches(":\\d{1,5}")) return null;
            port = after;
        } else {
            var colon = authority.lastIndexOf(':');
            if (colon >= 0) {
                host = authority.substring(0, colon);
                port = authority.substring(colon);
                if (!port.matches(":\\d{1,5}")) return null;
            }
            if (!host.matches("[a-z0-9._~-]+")) return null;
        }
        var defaultPort = scheme.equals("https") ? ":443" : ":80";
        if (port.equals(defaultPort)) port = "";
        return new String[] {scheme, host, port};
    }

    private static String withoutDefaultPort(String hostHeader, String scheme) {
        var h = hostHeader.trim().toLowerCase(Locale.ROOT);
        var defaultSuffix = scheme.equals("https") ? ":443" : ":80";
        return h.endsWith(defaultSuffix) ? h.substring(0, h.length() - defaultSuffix.length()) : h;
    }
}
