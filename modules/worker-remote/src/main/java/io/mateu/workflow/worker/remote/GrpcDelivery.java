package io.mateu.workflow.worker.remote;

import org.springframework.util.ClassUtils;

/**
 * {@code eventconductor.worker.remote.delivery=grpc}: builds the gRPC stream transport. Kept apart, with no
 * gRPC type in its signatures, so a polling worker never loads a gRPC class — worker-grpc-api is an optional
 * dependency of this module.
 */
final class GrpcDelivery {

    static final String STUBS = "io.mateu.workflow.worker.grpc.WorkerStreamGrpc";

    private GrpcDelivery() {
    }

    static RemoteTaskTransport transport(RemoteWorkerProperties properties, String workerId) {
        if (!ClassUtils.isPresent(STUBS, GrpcDelivery.class.getClassLoader())
                || !ClassUtils.isPresent("io.grpc.ManagedChannel", GrpcDelivery.class.getClassLoader())) {
            throw new IllegalStateException("eventconductor.worker.remote.delivery=grpc needs the gRPC worker stubs on "
                    + "the classpath: add the io.mateu.workflow:worker-grpc-api dependency");
        }
        return Factory.create(properties, workerId);
    }

    /** Isolated so the gRPC classes only load when the delivery is chosen and present. */
    private static final class Factory {
        static RemoteTaskTransport create(RemoteWorkerProperties properties, String workerId) {
            var grpc = properties.getGrpc();
            return new io.mateu.workflow.worker.remote.grpc.GrpcStreamTransport(
                    new io.mateu.workflow.worker.remote.grpc.GrpcStreamTransport.Config(grpc.getTarget(), grpc.isTls(),
                            properties.getApiKey(), properties.getHeaders(), workerId, properties.getConcurrency(),
                            properties.getConnectTimeout(), properties.getRequestTimeout()));
        }
    }
}
