package io.mateu.workflow.security.signing;

import com.nimbusds.jose.jwk.JWKSet;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/**
 * Public keys read from a JWKS URL, cached for {@code ttl}: what a producer, a worker or an identity provider
 * publishes. A failed refresh keeps serving the keys it had (a key set does not go stale by an outage) and is
 * retried on the next call after a short pause.
 */
public final class RemoteJwks implements Supplier<JWKSet> {

    private final URI uri;
    private final Duration ttl;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private volatile JWKSet keys;
    private volatile Instant refreshAt = Instant.EPOCH;

    public RemoteJwks(String uri, Duration ttl) {
        this.uri = URI.create(uri);
        this.ttl = ttl == null ? Duration.ofMinutes(5) : ttl;
    }

    @Override
    public JWKSet get() {
        if (keys == null || Instant.now().isAfter(refreshAt)) {
            synchronized (this) {
                if (keys == null || Instant.now().isAfter(refreshAt)) refresh();
            }
        }
        if (keys == null) throw new IllegalStateException("No keys from " + uri);
        return keys;
    }

    /** Forces the next {@link #get} to fetch again (an unknown {@code kid}: the publisher may have rotated). */
    public void invalidate() {
        refreshAt = Instant.EPOCH;
    }

    private void refresh() {
        try {
            var response = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) throw new IllegalStateException("HTTP " + response.statusCode());
            keys = JWKSet.parse(response.body());
            refreshAt = Instant.now().plus(ttl);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            refreshAt = Instant.now().plusSeconds(10);
        } catch (Exception e) {
            refreshAt = Instant.now().plusSeconds(10);
            if (keys == null) throw new IllegalStateException("Cannot read keys from " + uri + ": " + e.getMessage(), e);
        }
    }
}
