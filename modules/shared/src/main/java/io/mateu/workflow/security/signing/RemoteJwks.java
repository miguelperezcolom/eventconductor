package io.mateu.workflow.security.signing;

import com.nimbusds.jose.jwk.JWKSet;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Supplier;

/**
 * Public keys read from a JWKS URL, cached for {@code ttl}: what a producer, a worker or an identity provider
 * publishes. A failed refresh keeps serving the keys it had (a key set does not go stale by an outage) and is
 * retried on the next call after a short pause.
 *
 * <p>A token naming a key the set does not hold asks for an early refresh ({@link #invalidate}): the publisher
 * may have rotated. That request comes from whoever sends a token, before any signature is checked, so it is
 * honoured at most once per {@link #MIN_REFETCH}: a stream of made-up key ids costs the publisher one request
 * in that time, not one each, and a real rotation is still picked up within it.
 */
public final class RemoteJwks implements Supplier<JWKSet> {

    /** The least time between two fetches asked for by an unknown key id. */
    public static final Duration MIN_REFETCH = Duration.ofSeconds(10);

    private final URI uri;
    private final Duration ttl;
    private final Duration minRefetch;
    private final Clock clock;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private volatile JWKSet keys;
    private volatile Instant refreshAt = Instant.EPOCH;
    private volatile Instant fetchedAt = Instant.EPOCH;

    public RemoteJwks(String uri, Duration ttl) {
        this(uri, ttl, MIN_REFETCH, Clock.systemUTC());
    }

    RemoteJwks(String uri, Duration ttl, Duration minRefetch, Clock clock) {
        this.uri = URI.create(uri);
        this.ttl = ttl == null ? Duration.ofMinutes(5) : ttl;
        this.minRefetch = minRefetch;
        this.clock = clock;
    }

    @Override
    public JWKSet get() {
        if (keys == null || clock.instant().isAfter(refreshAt)) {
            synchronized (this) {
                if (keys == null || clock.instant().isAfter(refreshAt)) refresh();
            }
        }
        if (keys == null) throw new IllegalStateException("No keys from " + uri);
        return keys;
    }

    /**
     * Asks the next {@link #get} to fetch again (an unknown {@code kid}: the publisher may have rotated). Ignored
     * while the last fetch, successful or not, is younger than the minimum refetch interval: the keys just read
     * are the answer, and the caller refuses the token on them.
     */
    public void invalidate() {
        synchronized (this) {
            if (!clock.instant().isBefore(fetchedAt.plus(minRefetch))) refreshAt = Instant.EPOCH;
        }
    }

    private void refresh() {
        fetchedAt = clock.instant();
        try {
            var response = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) throw new IllegalStateException("HTTP " + response.statusCode());
            keys = JWKSet.parse(response.body());
            refreshAt = clock.instant().plus(ttl);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            refreshAt = clock.instant().plusSeconds(10);
        } catch (Exception e) {
            refreshAt = clock.instant().plusSeconds(10);
            if (keys == null) throw new IllegalStateException("Cannot read keys from " + uri + ": " + e.getMessage(), e);
        }
    }
}
