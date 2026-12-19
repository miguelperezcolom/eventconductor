package io.mateu.workflow.test;

import io.mateu.workflow.application.usecases.process.pause.PauseProcessCommand;
import io.mateu.workflow.application.usecases.process.pause.PauseProcessUseCase;
import io.mateu.workflow.application.usecases.process.resume.ResumeProcessCommand;
import io.mateu.workflow.application.usecases.process.resume.ResumeProcessUseCase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;

import java.time.Duration;
import java.util.Map;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

/** A paused process's clocks are frozen: the time spent paused counts against none of them. */
@EventConductorTest
class PausedClocksTest {

    @Autowired ApplicationContext context;

    private void pauseFor(WorkflowTestRuntime runtime, TestProcess process, Duration pause) {
        context.getBean(PauseProcessUseCase.class).handle(new PauseProcessCommand(process.id()));
        runtime.advanceTime(pause);
        context.getBean(ResumeProcessUseCase.class).handle(new ResumeProcessCommand(process.id()));
        runtime.runUntilIdle();
    }

    @Test
    void aGroupTimeoutDoesNotCountTheTimePaused(WorkflowTestRuntime runtime) {
        runtime.whenStep("pick").thenComplete();
        runtime.whenStep("late").thenComplete();
        var order = runtime.start("group-deadline", "paused-group-1", Map.of());
        runtime.advanceTime(Duration.ofMinutes(2));

        pauseFor(runtime, order, Duration.ofHours(1));

        // two of the group's ten minutes are used
        runtime.advanceTime(Duration.ofMinutes(7));
        assertThat(order).isRunning().isWaitingAt("pack");
        assertThat(runtime.invocationsOf("late")).isEmpty();

        runtime.advanceTime(Duration.ofMinutes(2));
        assertThat(order).isCompleted().hasPassedSteps("late");
    }

    @Test
    void aGroupTimeoutStillStandsForAStepThatStartsAfterTheResume(WorkflowTestRuntime runtime) {
        runtime.whenStep("late").thenComplete();
        var order = runtime.start("group-deadline", "paused-group-2", Map.of());
        runtime.advanceTime(Duration.ofMinutes(2));

        pauseFor(runtime, order, Duration.ofHours(1));
        runtime.completeTask(order, "pick");

        // pack started after the pause; the group's clock is the one that was shifted
        runtime.advanceTime(Duration.ofMinutes(7));
        assertThat(order).isRunning().isWaitingAt("pack");
        runtime.advanceTime(Duration.ofMinutes(2));
        assertThat(order).isCompleted().hasPassedSteps("late");
    }

    @Test
    void aLoopDelayDoesNotCountTheTimePaused(WorkflowTestRuntime runtime) {
        runtime.whenTask("stock-check").thenComplete(Map.of("inStock", "no")).thenComplete(Map.of("inStock", "yes"));
        var poll = runtime.start("stock-poll", "paused-loop-1", Map.of());
        runtime.advanceTime(Duration.ofMinutes(10));

        pauseFor(runtime, poll, Duration.ofHours(3));

        // ten minutes of the hour's delay had passed
        assertThat(runtime.invocationsOf("poll")).hasSize(1);
        runtime.advanceTime(Duration.ofMinutes(49));
        assertThat(runtime.invocationsOf("poll")).hasSize(1);

        runtime.advanceTime(Duration.ofMinutes(2));
        assertThat(poll).isCompleted();
        assertThat(runtime.invocationsOf("poll")).hasSize(2);
    }
}
