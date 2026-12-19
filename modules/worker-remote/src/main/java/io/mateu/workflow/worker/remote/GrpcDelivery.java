package io.mateu.workflow.worker.remote;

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
        if (!present(STUBS) || !present("io.grpc.ManagedChannel")) {
            throw new IllegalStateException("eventconductor.worker.remote.delivery=grpc needs the gRPC worker stubs on "
                    + "the classpath: add the io.mateu.workflow:worker-grpc-api dependency");
        }
        return Factory.create(properties, workerId);
    }

    private static boolean present(String className) {
        try {
            Class.forName(className, false, GrpcDelivery.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    /** Isolated so the gRPC classes only load when the delivery is chosen and present. */
    private static final class Factory {
        static RemoteTaskTransport create(RemoteWorkerProperties properties, String workerId) {
            var grpc = properties.getGrpc();
            return new io.mateu.workflow.worker.remote.grpc.GrpcStreamTransport(
                    new io.mateu.workflow.worker.remote.grpc.GrpcStreamTransport.Config(grpc.getTarget(), grpc.isTls(),
                            properties.getApiKey(), properties.getHeaders(), workerId, properties.getConcurrency(),
                            properties.getConnectTimeout(), properties.getRequestTimeout(), grpc.maxMessageBytes()));
        }
    }
}
