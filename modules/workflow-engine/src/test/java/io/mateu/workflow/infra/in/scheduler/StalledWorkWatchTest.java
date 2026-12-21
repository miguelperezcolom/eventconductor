package io.mateu.workflow.infra.in.scheduler;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The two reports of what nothing will ever pick up. */
class StalledWorkWatchTest {

    private final StepExecutionRepository steps = mock(StepExecutionRepository.class);
    private final ProcessRepository processes = mock(ProcessRepository.class);
    private final WorkflowMetrics metrics = mock(WorkflowMetrics.class);
    private final StalledWorkWatch watch = new StalledWorkWatch(steps, processes, metrics);

    @BeforeEach
    void setUp() {
        // Slow by default; a test speeds up the one it looks at.
        watch.stalledScanIntervalMs = 60_000;
        watch.stalledProcessScanIntervalMs = 60_000;
        watch.stalledAfterMs = 900_000;
        watch.stalledProcessAfterMs = 1_800_000;
    }

    @AfterEach
    void tearDown() {
        watch.stop();
    }

    @Test
    void theStalledStepWatchReportsTheCount() {
        when(steps.countStalled(any())).thenReturn(4L);
        watch.stalledScanIntervalMs = 20;
        watch.stalledAfterMs = 60_000;
        var before = LocalDateTime.now();

        watch.start();
        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> verify(metrics, atLeastOnce()).stalledStepsObserved(4L));

        // The threshold is "older than stalledAfterMs".
        var captor = org.mockito.ArgumentCaptor.forClass(LocalDateTime.class);
        verify(steps, atLeastOnce()).countStalled(captor.capture());
        assertThat(captor.getValue()).isBefore(before.minusSeconds(59)).isAfter(before.minusSeconds(120));
    }

    @Test
    void theStalledProcessWatchReportsHowManyItFound() {
        when(processes.findStalled(any(), anyInt())).thenReturn(List.of("p-1", "p-2"));
        watch.stalledProcessScanIntervalMs = 20;

        watch.start();

        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> verify(metrics, atLeastOnce()).stalledProcessesObserved(2L));
        verify(processes, atLeastOnce()).findStalled(any(), org.mockito.ArgumentMatchers.eq(20));
    }

    @Test
    void aFailingWatchKeepsWatching() {
        when(steps.countStalled(any())).thenThrow(new IllegalStateException("blip")).thenReturn(0L);
        when(processes.findStalled(any(), anyInt())).thenThrow(new IllegalStateException("blip")).thenReturn(List.of());
        watch.stalledScanIntervalMs = 20;
        watch.stalledProcessScanIntervalMs = 20;

        watch.start();

        await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
            verify(metrics, atLeastOnce()).stalledStepsObserved(0L);
            verify(metrics, atLeastOnce()).stalledProcessesObserved(0L);
        });
    }
}
