package io.mateu.workflow.infra.in.ui.pages.steps;

import io.mateu.uidl.UserFacingException;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.UpstreamEventPublisher;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.dtos.events.integration.RetryStepExecutionRequested;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** Retry on the Steps page is judged by the process the step belongs to, as stored — not by the one the row names. */
class StepExecutionsRetryAuthorizationTest {

    final UpstreamEventPublisher upstream = mock(UpstreamEventPublisher.class);
    final ProcessOperationsService gate = mock(ProcessOperationsService.class);
    final StepExecutionRepository steps = mock(StepExecutionRepository.class);
    final StepExecutions page = new StepExecutions(upstream, null, null);

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> providing(T value) {
        var provider = (ObjectProvider<T>) mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    @BeforeEach
    void setUp() {
        page.operations = providing(gate);
        page.steps = providing(steps);
        stored("step-mine", "mine");
        stored("step-theirs", "theirs");
        doThrow(FlowAuthorizationDeniedException.of("retry", "ana", List.of(), List.of("payroll-admin")))
                .when(gate).authorizeCommand(eq("theirs"), any(), any());
    }

    private void stored(String id, String processId) {
        var step = mock(StepExecution.class);
        when(step.getProcessId()).thenReturn(processId);
        when(steps.findById(id)).thenReturn(Optional.of(step));
    }

    private static StepExecutionRow row(String id, String processId) {
        return new StepExecutionRow(id, processId, "pay", null, null, 1);
    }

    @Test
    void aStepIsRetriedInItsOwnProcess() {
        page.retry(List.of(row("step-mine", "mine")));

        verify(upstream).publish(new RetryStepExecutionRequested("step-mine", "mine"));
    }

    @Test
    void aRowNamingAnotherProcessIsJudgedByTheStepsOwn() {
        assertThatThrownBy(() -> page.retry(List.of(row("step-theirs", "mine"))))
                .isInstanceOf(UserFacingException.class).hasMessageContaining("payroll-admin");
        verifyNoInteractions(upstream);
    }

    @Test
    void aStepNobodyKnowsRequestsNothing() {
        page.retry(List.of(row("step-gone", "mine")));

        verifyNoInteractions(upstream);
    }
}
