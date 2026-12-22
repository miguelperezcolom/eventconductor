package io.mateu.workflow.grpcworkers;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.mateu.workflow.infra.config.HttpWorkersProperties;
import io.mateu.workflow.infra.config.MessageApiProperties;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Who may open a worker stream: the {@code x-api-key} metadata must be one of
 * {@code workflow.workers.http.api-keys} (a worker credential) or the engine's
 * {@code workflow.message-api.api-key} — the credentials the HTTP worker API takes, compared in constant
 * time. Without a key it gets in only when the engine API itself is open to anonymous callers
 * ({@code workflow.message-api.allow-anonymous=true} and no engine api-key).
 *
 * <p>Unlike the HTTP door ({@code EngineApiAccess}), the application's Spring Security filter chain lets
 * nobody in here: it never sees the gRPC port, so "protected by Spring Security" would mean open.
 */
public class GrpcWorkerAuthInterceptor implements ServerInterceptor {

    public static final Metadata.Key<String> API_KEY = Metadata.Key.of("x-api-key", Metadata.ASCII_STRING_MARSHALLER);

    /** The name of the credential the call was let in with (a worker key's name, {@code engine-api-key} or {@code anonymous}). */
    public static final Context.Key<String> CREDENTIAL = Context.key("eventconductor-worker-credential");

    static final String REFUSED = "Missing or invalid x-api-key: send one of workflow.workers.http.api-keys "
            + "(or the engine's workflow.message-api.api-key) as x-api-key metadata";

    private final HttpWorkersProperties workers;
    private final MessageApiProperties api;

    public GrpcWorkerAuthInterceptor(HttpWorkersProperties workers, MessageApiProperties api) {
        this.workers = workers;
        this.api = api;
    }

    @Override
    public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
                                                       ServerCallHandler<Q, R> next) {
        var credential = credential(headers.get(API_KEY));
        if (credential == null) {
            call.close(Status.UNAUTHENTICATED.withDescription(REFUSED), new Metadata());
            return new ServerCall.Listener<>() {
            };
        }
        return Contexts.interceptCall(Context.current().withValue(CREDENTIAL, credential), call, headers, next);
    }

    /** The credential {@code key} opens, or null. */
    String credential(String key) {
        var worker = workers.workerCredential(key);
        if (worker != null) {
            return worker;
        }
        var engineKey = api.getApiKey();
        if (engineKey != null && !engineKey.isBlank()) {
            return key != null && MessageDigest.isEqual(engineKey.getBytes(StandardCharsets.UTF_8),
                    key.getBytes(StandardCharsets.UTF_8)) ? "engine-api-key" : null;
        }
        return api.isAllowAnonymous() ? "anonymous" : null;
    }
}
