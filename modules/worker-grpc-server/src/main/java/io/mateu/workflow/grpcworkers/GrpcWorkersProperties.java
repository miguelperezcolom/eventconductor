package io.mateu.workflow.grpcworkers;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

import java.time.Duration;

/**
 * Workers over gRPC: one bidirectional stream per worker on a port of its own, serving the HTTP worker
 * queue ({@code workflow.workers.http.*}: the same topics, leases, limits and api-keys).
 *
 * <pre>
 *   workflow:
 *     workers:
 *       http:
 *         enabled: true                # the queue gRPC serves
 *         topics: [payments]
 *         api-keys:
 *           payments: ${PAYMENTS_WORKER_KEY}   # sent as x-api-key metadata
 *       grpc:
 *         enabled: true
 *         port: 9095
 *         max-streams: 100
 *         tls:
 *           enabled: true
 *           cert-chain: /etc/tls/tls.crt
 *           private-key: /etc/tls/tls.key
 * </pre>
 */
@ConfigurationProperties(prefix = "workflow.workers.grpc")
public class GrpcWorkersProperties {

    /** Whether the gRPC door is open. Off by default; needs {@code workflow.workers.http.enabled=true}. */
    private boolean enabled;

    /** The port of the gRPC server (0: a free one, for tests). */
    private int port = 9095;

    /**
     * How many worker streams may be open on this node at once; past it a new one is refused with
     * {@code RESOURCE_EXHAUSTED}. Each open stream also holds one of {@code workflow.workers.http.max-waiting}
     * while it waits for tasks.
     */
    private int maxStreams = 100;

    /** The largest message a worker may send (a completion's variables travel in one). */
    private DataSize maxInboundMessageSize = DataSize.ofMegabytes(16);

    /** The most frequent keep-alive ping a worker may send; workers ping every 30 s by default. */
    private Duration permitKeepAliveTime = Duration.ofSeconds(20);

    private final Tls tls = new Tls();

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getPort() {
        return port;
    }

    public void setPort(int port) {
        this.port = port;
    }

    public int getMaxStreams() {
        return maxStreams;
    }

    public void setMaxStreams(int maxStreams) {
        this.maxStreams = maxStreams;
    }

    public DataSize getMaxInboundMessageSize() {
        return maxInboundMessageSize;
    }

    public void setMaxInboundMessageSize(DataSize maxInboundMessageSize) {
        this.maxInboundMessageSize = maxInboundMessageSize;
    }

    public Duration getPermitKeepAliveTime() {
        return permitKeepAliveTime;
    }

    public void setPermitKeepAliveTime(Duration permitKeepAliveTime) {
        this.permitKeepAliveTime = permitKeepAliveTime;
    }

    public Tls getTls() {
        return tls;
    }

    /** The server's own TLS. Off by default (plaintext: a service mesh, or a trusted network). */
    public static class Tls {

        private boolean enabled;

        /** PEM file with the server's certificate chain. */
        private String certChain;

        /** PEM file with the server's private key (PKCS#8). */
        private String privateKey;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getCertChain() {
            return certChain;
        }

        public void setCertChain(String certChain) {
            this.certChain = certChain;
        }

        public String getPrivateKey() {
            return privateKey;
        }

        public void setPrivateKey(String privateKey) {
            this.privateKey = privateKey;
        }
    }
}
