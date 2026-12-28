package io.mateu.workflow.grpcworkers;

import io.mateu.workflow.application.httpworkers.HttpTaskService;
import io.mateu.workflow.application.httpworkers.HttpTaskWaiters;
import io.mateu.workflow.infra.config.HttpWorkersProperties;
import io.mateu.workflow.infra.config.MessageApiProperties;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

/**
 * Workers over gRPC ({@code workflow.workers.grpc.enabled=true}): the server, its {@code WorkerStream}
 * service and the api-key interceptor, over the HTTP worker queue's beans — so it needs
 * {@code workflow.workers.http.enabled=true}, and fails at startup with that said if it is missing.
 */
@AutoConfiguration(after = io.mateu.workflow.autoconfigure.WorkflowEngineAutoConfiguration.class)
@ConditionalOnClass(io.grpc.Server.class)
@ConditionalOnProperty(name = "workflow.workers.grpc.enabled", havingValue = "true")
@EnableConfigurationProperties(GrpcWorkersProperties.class)
public class GrpcWorkersAutoConfiguration {

    @Bean
    GrpcWorkerAuthInterceptor grpcWorkerAuthInterceptor(HttpWorkersProperties workers, MessageApiProperties api) {
        return new GrpcWorkerAuthInterceptor(workers, api);
    }

    @Bean
    WorkerStreamService grpcWorkerStreamService(Environment environment,
                                                org.springframework.beans.factory.ObjectProvider<HttpTaskService> service,
                                                org.springframework.beans.factory.ObjectProvider<HttpTaskWaiters> waiters,
                                                HttpWorkersProperties workers,
                                                GrpcWorkersProperties properties) {
        if (!environment.getProperty("workflow.workers.http.enabled", Boolean.class, false)
                || service.getIfAvailable() == null || waiters.getIfAvailable() == null) {
            throw new IllegalStateException("workflow.workers.grpc.enabled=true needs workflow.workers.http.enabled=true:"
                    + " gRPC workers are served from the HTTP worker queue (its topics, leases and api-keys)");
        }
        return new WorkerStreamService(service.getObject(), waiters.getObject(), workers,
                properties.getMaxStreams(), properties.noticedWithin());
    }

    @Bean
    GrpcWorkersServer grpcWorkersServer(GrpcWorkersProperties properties, WorkerStreamService service,
                                        GrpcWorkerAuthInterceptor auth) {
        return new GrpcWorkersServer(properties, service, auth);
    }
}
