package io.mateu.workflow.infra.config;

import io.mateu.workflow.application.httpworkers.HttpTaskQueue;
import io.mateu.workflow.application.httpworkers.HttpTaskService;
import io.mateu.workflow.application.httpworkers.HttpTaskSignal;
import io.mateu.workflow.application.httpworkers.HttpTaskStreams;
import io.mateu.workflow.application.httpworkers.HttpTaskWaiters;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Task streams over SSE (2.50), on top of the HTTP worker API ({@link HttpWorkersConfiguration}): on when
 * {@code workflow.workers.http.enabled=true}, unless {@code workflow.workers.http.sse.enabled=false}. The
 * REST surface is {@code WorkerStreamController}.
 */
@Configuration
@ConditionalOnProperty(name = "workflow.workers.http.enabled", havingValue = "true")
@ConditionalOnProperty(name = "workflow.workers.http.sse.enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(HttpWorkersSseProperties.class)
public class HttpWorkerStreamsConfiguration {

    /** Stopped before the long-poll dispatcher it activates through (it depends on it). */
    @Bean(destroyMethod = "stop")
    HttpTaskStreams httpTaskStreams(HttpTaskService service, HttpTaskWaiters waiters, HttpTaskQueue queue,
                                    HttpTaskSignal signal, HttpWorkersProperties properties,
                                    HttpWorkersSseProperties sse) {
        return new HttpTaskStreams(service, waiters, queue, signal, new HttpTaskStreams.Settings(sse.getKeepalive(),
                sse.getMaxStreams(), properties.getMaxWait(), sse.getVerifyInterval(), properties.getPollInterval()));
    }
}
