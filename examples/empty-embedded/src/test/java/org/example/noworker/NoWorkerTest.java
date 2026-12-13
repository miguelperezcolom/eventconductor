package org.example.noworker;

import io.mateu.workflow.application.out.EmbeddedTaskExecutor;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.autoconfigure.WorkflowEmbeddedApplication;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventUseCase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * An application that declares no worker at all — outside {@code com.example}, so the Quick Start's
 * {@code WorkerConfig} is not scanned, and with worker-embedded's auto-configuration left out, so the
 * engine alone is what an application with only {@code workflow-engine} gets. It starts, its workflows
 * without tasks run, and an ACTION step waits with a message that names it and says how to serve it.
 */
@ExtendWith(OutputCaptureExtension.class)
class NoWorkerTest {

    @WorkflowEmbeddedApplication
    static class NoWorkerApplication {
    }

    @Test
    void startsWithoutAWorkerAndAnActionStepWaitsSayingHowToServeIt(CapturedOutput output) {
        try (var context = new SpringApplicationBuilder(NoWorkerApplication.class)
                .web(WebApplicationType.NONE)
                .properties("workflow.mode=embedded", "workflow.persistence=memory",
                        // This project has worker-embedded for the Quick Start; an engine-only one does not.
                        "spring.autoconfigure.exclude=io.mateu.workflow.worker.embedded.WorkerEmbeddedAutoConfiguration")
                .run()) {
            // The engine's own stand-in, which serves nothing.
            assertThat(context.getBeansOfType(EmbeddedTaskExecutor.class)).containsOnlyKeys(
                    "eventconductorUnservedTaskExecutor");

            var upstream = context.getBean(ProcessUpstreamEventUseCase.class);
            var processes = context.getBean(ProcessRepository.class);
            var steps = context.getBean(StepExecutionRepository.class);

            upstream.handle(new ProcessUpstreamEventCommand(new ProcessCreationRequested("hello-transform",
                    "no-worker-transform", List.of(new Variable("name", "Ana")))));
            await().atMost(Duration.ofSeconds(10)).until(() -> processes.findByBusinessKey("no-worker-transform")
                    .map(Process::getStatus).orElse(null) == ProcessStatus.COMPLETED);

            upstream.handle(new ProcessUpstreamEventCommand(new ProcessCreationRequested("hello-world",
                    "no-worker-action", List.of(new Variable("name", "Ana")))));
            await().atMost(Duration.ofSeconds(10)).until(() -> output.getOut().contains("No worker serves step 'greet'"));

            assertThat(output.getOut())
                    .contains("of workflow 'hello-world'")
                    .contains("the step stays PENDING")
                    .contains("io.mateu.workflow.application.out.EmbeddedTaskExecutor")
                    .contains("worker-embedded")
                    .contains("workflow.workers.http.enabled=true");
            var process = processes.findByBusinessKey("no-worker-action").orElseThrow();
            assertThat(process.getStatus()).isEqualTo(ProcessStatus.RUNNING);
            assertThat(steps.findByProcessId(process.getId()).stream()
                    .filter(step -> "greet".equals(step.getStepId()))
                    .map(StepExecution::getStatus))
                    .containsExactly(StepExecutionStatus.PENDING);
        }
    }
}
