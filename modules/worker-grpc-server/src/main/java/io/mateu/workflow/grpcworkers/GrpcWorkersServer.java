package io.mateu.workflow.grpcworkers;

import io.grpc.InsecureServerCredentials;
import io.grpc.Server;
import io.grpc.ServerCredentials;
import io.grpc.ServerInterceptors;
import io.grpc.TlsServerCredentials;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

import java.io.File;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

/**
 * The gRPC server of the worker door, on {@code workflow.workers.grpc.port}, started and stopped with the
 * application. Stopping ends every worker stream first (workers reconnect with back-off), then gives calls a
 * few seconds to finish. Phase: stopped before the HTTP worker beans it uses are destroyed.
 */
public class GrpcWorkersServer implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(GrpcWorkersServer.class);

    private final GrpcWorkersProperties properties;
    private final WorkerStreamService service;
    private final GrpcWorkerAuthInterceptor auth;
    private volatile Server server;

    public GrpcWorkersServer(GrpcWorkersProperties properties, WorkerStreamService service,
                             GrpcWorkerAuthInterceptor auth) {
        this.properties = properties;
        this.service = service;
        this.auth = auth;
    }

    @Override
    public synchronized void start() {
        if (server != null) {
            return;
        }
        var builder = NettyServerBuilder.forPort(properties.getPort(), credentials())
                .addService(ServerInterceptors.intercept(service, auth))
                .maxInboundMessageSize((int) Math.min(Integer.MAX_VALUE, properties.getMaxInboundMessageSize().toBytes()))
                .permitKeepAliveTime(properties.getPermitKeepAliveTime().toMillis(), TimeUnit.MILLISECONDS)
                .permitKeepAliveWithoutCalls(true);
        if (properties.pings()) {
            // Netty's own default is two hours: a worker lost without closing its connection kept being given tasks.
            builder.keepAliveTime(properties.getKeepAliveTime().toMillis(), TimeUnit.MILLISECONDS)
                    .keepAliveTimeout(properties.getKeepAliveTimeout().toMillis(), TimeUnit.MILLISECONDS);
        }
        try {
            server = builder.build().start();
        } catch (IOException e) {
            throw new IllegalStateException("Cannot start the gRPC worker server on port " + properties.getPort(), e);
        }
        log.info("Workers over gRPC: listening on port {} ({}), up to {} worker streams", server.getPort(),
                properties.getTls().isEnabled() ? "TLS" : "plaintext", properties.getMaxStreams());
        if (!properties.getTls().isEnabled()) {
            log.warn("The gRPC worker port {} is plaintext: worker api-keys and task variables travel unencrypted."
                    + " Enable workflow.workers.grpc.tls.* or put it behind a service mesh (mTLS).", server.getPort());
        }
    }

    private ServerCredentials credentials() {
        var tls = properties.getTls();
        if (!tls.isEnabled()) {
            return InsecureServerCredentials.create();
        }
        if (blank(tls.getCertChain()) || blank(tls.getPrivateKey())) {
            throw new IllegalStateException("workflow.workers.grpc.tls.enabled is true: set "
                    + "workflow.workers.grpc.tls.cert-chain and workflow.workers.grpc.tls.private-key (PEM files)");
        }
        try {
            return TlsServerCredentials.create(new File(tls.getCertChain()), new File(tls.getPrivateKey()));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read the gRPC worker server's TLS certificate or key", e);
        }
    }

    @Override
    public synchronized void stop() {
        var running = server;
        if (running == null) {
            return;
        }
        service.shutdown();
        running.shutdown();
        try {
            if (!running.awaitTermination(5, TimeUnit.SECONDS)) {
                running.shutdownNow();
            }
        } catch (InterruptedException e) {
            running.shutdownNow();
            Thread.currentThread().interrupt();
        }
        server = null;
        log.info("Workers over gRPC: server stopped");
    }

    @Override
    public boolean isRunning() {
        return server != null;
    }

    /** The port the server listens on (the real one when configured with 0), or -1 when stopped. */
    public int port() {
        var running = server;
        return running == null ? -1 : running.getPort();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
