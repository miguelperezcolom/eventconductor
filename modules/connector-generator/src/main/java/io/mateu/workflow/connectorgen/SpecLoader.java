package io.mateu.workflow.connectorgen;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import org.yaml.snakeyaml.LoaderOptions;

import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reads an OpenAPI document from a file or a URL — JSON or YAML, whichever it is.
 *
 * <p>A URL is untrusted input (it may come from a pull request, a build parameter, a colleague's README), so
 * fetching it is careful, as {@code HTTP_CALL} is with definition URLs:
 * <ul>
 *   <li>https only; plain http with {@code allowHttp};</li>
 *   <li>the host must resolve, and to public addresses only — loopback, private, link-local (the cloud metadata
 *       endpoint), carrier-grade NAT and the like are refused unless {@code allowInternalHosts} (an internal
 *       API's spec: or download it and pass the file);</li>
 *   <li>redirects are followed by hand, at most {@value #MAX_REDIRECTS}, each target checked again (and never
 *       from https down to http without {@code allowHttp});</li>
 *   <li>no user info in the URL, no cookies, no credentials sent; bounded time and size
 *       ({@value #MAX_BYTES} bytes);</li>
 *   <li>only the one document is read: its references to other files or URLs are never followed.</li>
 * </ul>
 * The check runs on the addresses resolved before each request; a resolver that answers differently by the
 * time the connection is made (DNS rebinding) is a residual risk.
 */
public final class SpecLoader {

    public static final int MAX_BYTES = 20 * 1024 * 1024;
    static final int MAX_REDIRECTS = 5;
    private static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final ObjectMapper YAML = new YAMLMapper(YAMLFactory.builder().loaderOptions(loaderOptions()).build());

    /** Name resolution, replaceable in tests. */
    public interface Resolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    /**
     * @param allowHttp          fetch plain http URLs too
     * @param allowInternalHosts fetch from hosts that resolve to loopback, private or link-local addresses
     */
    public record FetchPolicy(boolean allowHttp, boolean allowInternalHosts) {

        public static FetchPolicy strict() {
            return new FetchPolicy(false, false);
        }
    }

    private final FetchPolicy policy;
    private final Resolver resolver;
    private final HttpClient client;
    private final Duration timeout;

    public SpecLoader(FetchPolicy policy) {
        this(policy, InetAddress::getAllByName, HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(TIMEOUT).build());
    }

    SpecLoader(FetchPolicy policy, Resolver resolver, HttpClient client) {
        this(policy, resolver, client, TIMEOUT);
    }

    SpecLoader(FetchPolicy policy, Resolver resolver, HttpClient client, Duration timeout) {
        this.timeout = timeout;
        this.policy = policy == null ? FetchPolicy.strict() : policy;
        this.resolver = resolver;
        this.client = client;
    }

    /** Whether {@code location} names a URL rather than a file. */
    public static boolean isUrl(String location) {
        return location != null && location.trim().matches("(?i)[a-z][a-z0-9+.-]*://.*");
    }

    /** The document at {@code location}: an http(s) URL, a {@code file:} URL or a file path. */
    public OpenApiSpec load(String location) {
        if (location == null || location.isBlank()) {
            throw new GenerationException("Give the OpenAPI document: a file or an https URL (spec).");
        }
        var trimmed = location.trim();
        if (isUrl(trimmed)) {
            URI uri;
            try {
                uri = URI.create(trimmed);
            } catch (IllegalArgumentException e) {
                throw new GenerationException("'" + trimmed + "' is not a valid URL.");
            }
            if ("file".equalsIgnoreCase(uri.getScheme())) {
                return loadFile(Path.of(uri));
            }
            return fetch(uri);
        }
        return loadFile(Path.of(trimmed));
    }

    /** Parses a document's text (JSON or YAML). */
    public static OpenApiSpec parse(String text, String source, URI location) {
        try {
            return new OpenApiSpec(YAML.readTree(text), source, location);
        } catch (IOException e) {
            throw new GenerationException(source + " is neither JSON nor YAML: " + (e instanceof com.fasterxml.jackson.core.JsonProcessingException j ? j.getOriginalMessage() : e.getMessage()));
        }
    }

    private OpenApiSpec loadFile(Path file) {
        if (!Files.isRegularFile(file)) {
            throw new GenerationException("No file " + file + ".");
        }
        try {
            if (Files.size(file) > MAX_BYTES) {
                throw new GenerationException(file + " is larger than " + MAX_BYTES + " bytes.");
            }
            return parse(Files.readString(file, StandardCharsets.UTF_8), String.valueOf(file.getFileName()), null);
        } catch (IOException e) {
            throw new GenerationException("Could not read " + file + ": " + e.getMessage(), e);
        }
    }

    private OpenApiSpec fetch(URI first) {
        var uri = first;
        for (int hop = 0; ; hop++) {
            check(uri, first);
            var request = HttpRequest.newBuilder(uri).timeout(timeout).GET()
                    .header("Accept", "application/json, application/yaml;q=0.9, text/yaml;q=0.9, */*;q=0.5")
                    .header("User-Agent", "eventconductor-connector-generator")
                    .build();
            var deadline = System.nanoTime() + timeout.toNanos();
            HttpResponse<InputStream> response;
            try {
                response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            } catch (IOException e) {
                throw new GenerationException("Could not fetch " + display(uri) + ": " + e.getMessage(), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new GenerationException("Interrupted while fetching " + display(uri), e);
            }
            var status = response.statusCode();
            if (status >= 300 && status < 400 && response.headers().firstValue("Location").isPresent()) {
                close(response);
                if (hop >= MAX_REDIRECTS) {
                    throw new GenerationException(display(first) + " redirects more than " + MAX_REDIRECTS + " times.");
                }
                try {
                    uri = uri.resolve(response.headers().firstValue("Location").get().trim());
                } catch (IllegalArgumentException e) {
                    throw new GenerationException(display(uri) + " redirects to an invalid URL.");
                }
                continue;
            }
            if (status / 100 != 2) {
                close(response);
                throw new GenerationException("Fetching " + display(uri) + " answered " + status + ".");
            }
            // The request's own timeout ends with the headers. Closing the body ends a read that waits for more.
            var late = new AtomicBoolean();
            var timer = CompletableFuture.runAsync(() -> {
                late.set(true);
                close(response);
            }, CompletableFuture.delayedExecutor(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
            byte[] bytes = null;
            IOException failure = null;
            try (var in = response.body()) {
                bytes = in.readNBytes(MAX_BYTES + 1);
            } catch (IOException e) {
                failure = e;
            } finally {
                timer.cancel(false);
            }
            if (late.get() || bytes == null) {
                throw new GenerationException("Could not read " + display(uri) + ": " + (late.get()
                        ? "no complete answer within " + timeout.toMillis() + " ms" : failure.getMessage()), failure);
            }
            if (bytes.length > MAX_BYTES) {
                throw new GenerationException(display(uri) + " is larger than " + MAX_BYTES + " bytes.");
            }
            return parse(new String(bytes, StandardCharsets.UTF_8), display(first), uri);
        }
    }

    /** Refuses a URL the policy does not allow; see the class comment. */
    void check(URI uri, URI first) {
        var scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("https") && !(scheme.equals("http") && policy.allowHttp())) {
            throw new GenerationException(display(uri) + (uri.equals(first) ? "" : " (redirected from " + display(first) + ")")
                    + ": only https URLs are fetched" + (scheme.equals("http") ? " (allowHttp fetches plain http)" : "") + ".");
        }
        if (uri.getRawUserInfo() != null) {
            throw new GenerationException("Put no credentials in the spec URL: fetch a protected document yourself"
                    + " and pass the file.");
        }
        var host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new GenerationException(display(uri) + " has no host.");
        }
        if (policy.allowInternalHosts()) {
            return;
        }
        InetAddress[] addresses;
        try {
            addresses = resolver.resolve(host);
        } catch (UnknownHostException e) {
            addresses = null;
        }
        if (addresses == null || addresses.length == 0) {
            throw new GenerationException("Host '" + host + "' could not be resolved, so it cannot be checked.");
        }
        for (var address : addresses) {
            if (isInternal(address)) {
                throw new GenerationException("Host '" + host + "' resolves to an internal address ("
                        + address.getHostAddress() + "): download the document and pass the file, or, when you trust"
                        + " the URL, allow internal hosts (allowInternalHosts).");
            }
        }
    }

    /** Loopback, private, link-local, any-local, multicast, CGNAT, benchmarking, reserved — and IPv4 inside IPv6. */
    static boolean isInternal(InetAddress address) {
        if (address.isLoopbackAddress() || address.isSiteLocalAddress() || address.isLinkLocalAddress()
                || address.isAnyLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        var b = address.getAddress();
        if (address instanceof Inet4Address) {
            var first = b[0] & 0xff;
            var second = b[1] & 0xff;
            return first == 0 || (first == 100 && (second & 0xc0) == 64) || (first == 198 && (second & 0xfe) == 18)
                    || first >= 240;
        }
        if ((b[0] & 0xfe) == 0xfc) {
            return true; // fc00::/7 unique local
        }
        byte[] embedded = null;
        if (zero(b, 0, 10) && (((b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff) || zero(b, 10, 12))) {
            embedded = new byte[] {b[12], b[13], b[14], b[15]};            // ::ffff:a.b.c.d, ::a.b.c.d
        } else if (b[0] == 0x00 && b[1] == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b && zero(b, 4, 12)) {
            embedded = new byte[] {b[12], b[13], b[14], b[15]};            // 64:ff9b::/96 NAT64
        } else if (b[0] == 0x20 && b[1] == 0x02) {
            embedded = new byte[] {b[2], b[3], b[4], b[5]};                // 2002::/16 6to4
        }
        if (embedded == null) {
            return false;
        }
        try {
            return isInternal(InetAddress.getByAddress(embedded));
        } catch (UnknownHostException impossible) {
            return true;
        }
    }

    private static boolean zero(byte[] b, int from, int to) {
        for (int i = from; i < to; i++) {
            if (b[i] != 0) {
                return false;
            }
        }
        return true;
    }

    /** The URL without user info, query or fragment — they may carry a token. */
    static String display(URI uri) {
        return uri.getScheme() + "://" + (uri.getHost() == null ? "" : uri.getHost())
                + (uri.getPort() < 0 ? "" : ":" + uri.getPort()) + (uri.getRawPath() == null ? "" : uri.getRawPath());
    }

    private static void close(HttpResponse<InputStream> response) {
        try {
            response.body().close();
        } catch (IOException ignored) {
            // nothing to do
        }
    }

    private static LoaderOptions loaderOptions() {
        var options = new LoaderOptions();
        options.setCodePointLimit(MAX_BYTES);
        options.setMaxAliasesForCollections(50);
        options.setAllowDuplicateKeys(false);
        return options;
    }
}
