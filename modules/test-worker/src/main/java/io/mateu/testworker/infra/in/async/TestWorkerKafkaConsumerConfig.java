package io.mateu.testworker.infra.in.async;

import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.events.integration.TaskCancellationRequested;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.testworker.application.SimulatedTaskHandler;
import io.mateu.workflow.worker.CancelledTasks;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.cloud.stream.function.StreamOperations;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.util.function.Function;

/**
 * The binding: tasks and cancellations in on {@code downstream}, replies out on {@code upstream}.
 *
 * <p><b>Switchable off with {@code worker.kafka.enabled=false}</b>, for an application that wants
 * the test worker's pages and stores without a broker — browsing what was recorded from inside an
 * embedded app, which is a real thing to want and is what the browser tests do. It has to be a
 * property rather than {@code @ConditionalOnBean(StreamOperations.class)}: this class is found by
 * component scan, and a scanned class is evaluated before the auto-configuration that would supply
 * that bean, so the condition would read false even where Cloud Stream is present.
 *
 * <p>Opt-out, not opt-in, because the failure it guards against is silence: a worker that starts,
 * looks healthy and consumes nothing. The default wires the binding, and
 * {@code AppApplicationTests} in the standalone app asserts the bean is really there — if this ever
 * stops wiring in the application that ships it, that test fails rather than a queue quietly
 * filling up.
 *
 * <p>Deliberately thin. It is the same routing the sample worker does — cancellations are
 * remembered, tasks are executed, everything else is ignored — and everything that makes this
 * worker a test instrument lives behind {@link SimulatedTaskHandler}, where it can be tested
 * without a broker.
 *
 * <p>{@link StreamOperations} rather than {@code StreamBridge} for the reason the sample worker
 * gives: the bridge is final, and behaviour that cannot be tested is not behaviour anyone should
 * trust.
 */
@Configuration
@ConditionalOnProperty(name = "worker.kafka.enabled", havingValue = "true", matchIfMissing = true)
@Slf4j
@RequiredArgsConstructor
public class TestWorkerKafkaConsumerConfig {

    private static final int RETRIES = 9;
    private static final Duration FIRST_RETRY = Duration.ofMillis(200);

    private final SimulatedTaskHandler handler;

    @Bean
    public CancelledTasks cancelledTasks() {
        return new CancelledTasks();
    }

    @Bean
    public Function<Flux<DomainEvent>, Mono<Void>> consumeWorkerEvent(CancelledTasks cancelledTasks,
                                                                      StreamOperations streamBridge) {
        return events -> events
                .flatMap(event -> guarded(streamBridge, event, cancelledTasks))
                .then();
    }

    /**
     * One event, whose failure stays its own. The binding subscribes to this flux once: an error that
     * reached it would end the subscription for good, and the worker would go on running, holding its
     * partitions and consuming nothing. So a failure (the database away, or the same task delivered twice
     * at once and both writing its row) is tried again here, and given up on after about a minute.
     */
    private Mono<Void> guarded(StreamOperations bridge, DomainEvent event, CancelledTasks cancelled) {
        return Mono.defer(() -> route(bridge, event, cancelled))
                .retryWhen(Retry.backoff(RETRIES, FIRST_RETRY).maxBackoff(Duration.ofSeconds(10))
                        .doBeforeRetry(retry -> log.warn("{} failed and is tried again", describe(event), retry.failure())))
                .onErrorResume(e -> {
                    log.error("Giving up on {}: the engine's step timeout decides what happens next", describe(event), e);
                    return Mono.empty();
                });
    }

    /** Which event, without its variables: they can hold what a log should not. */
    private static String describe(DomainEvent event) {
        return event instanceof TaskExecutionRequested task
                ? "Task " + task.taskExecutionId() : event.getClass().getSimpleName();
    }

    private Mono<Void> route(StreamOperations bridge, DomainEvent event, CancelledTasks cancelled) {
        if (event instanceof TaskCancellationRequested cancellation) {
            cancelled.accept(cancellation);
            return Mono.empty();
        }
        if (event instanceof TaskExecutionRequested task) {
            // Done again if it fails halfway: a reply the broker refused is worse than a task done
            // twice, and every scenario this worker plays is idempotent by construction.
            return handler.handle(bridge, task, cancelled);
        }
        return Mono.empty();
    }
}
