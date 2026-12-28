package io.mateu.workflow.e2e.generated;

import io.mateu.workflow.application.out.EmbeddedTaskExecutor;
import io.mateu.workflow.autoconfigure.WorkflowClockAutoConfiguration;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** A worker that hands every task to the case at work, and a clock that only it moves: it outlives a node. */
@TestConfiguration(proxyBeanMethods = false)
public class WorkerAndClock {

    static final AtomicReference<Consumer<TaskExecutionRequested>> WORKER = new AtomicReference<>(task -> { });

    static final class TestTime extends Clock {
        private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-07-01T10:00:00Z"));

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return Clock.fixed(instant(), zone);
        }

        @Override
        public Instant instant() {
            return now.get();
        }

        void to(Instant moment) {
            now.updateAndGet(current -> moment.isAfter(current) ? moment : current);
        }
    }

    static final TestTime TIME = new TestTime();

    @Bean(name = WorkflowClockAutoConfiguration.CLOCK_BEAN, defaultCandidate = false)
    public Clock eventconductorClock() {
        return TIME;
    }

    @Bean
    public EmbeddedTaskExecutor generatedCasesWorker() {
        return task -> WORKER.get().accept(task);
    }

    @Bean
    public io.micrometer.core.instrument.MeterRegistry meterRegistry() {
        return new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
    }

    @Bean
    public io.mateu.workflow.application.out.WorkflowAgentCatalogue workflowAgentCatalogue() {
        var agents = java.util.List.of(new io.mateu.workflow.application.out.WorkflowAgentCatalogue.Agent(
                "claims-assessor", "Claims assessor", "Assesses an insurance claim", java.util.List.of("crm"),
                java.util.List.of(), java.util.List.of(), java.util.Map.of("type", "object"), "rev-1"));
        return () -> agents;
    }
}
