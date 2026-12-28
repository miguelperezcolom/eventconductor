package io.mateu.workflow.infra.in.ui.pages.process;

import io.mateu.uidl.UserFacingException;
import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.services.CommandDispatcher;
import io.mateu.workflow.application.services.ProcessAccess;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.domain.aggregates.LogMessage;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Every action of a process's page asks the gate REST and the MCP tools ask, itself: that the page was loaded first
 * is not what authorizes what it does.
 */
class ProcessConsoleActionsAuthorizationTest {

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> providing(T value) {
        var provider = (ObjectProvider<T>) mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    @Test
    void aRefusedActionOfTheProcessPageRequestsNothing() {
        var dispatcher = mock(CommandDispatcher.class);
        var gate = mock(ProcessOperationsService.class);
        doThrow(FlowAuthorizationDeniedException.of("operate on process 'p-1'", "eve", List.of(), List.of("payroll-admin")))
                .when(gate).authorizeCommand(any(), any(), any());
        var view = new SimpleProcessViewModel(dispatcher, null, null, null, null, null, null, null, null, null);
        view.processOperations = providing(gate);
        view.id = "p-1";

        List<Consumer<SimpleProcessViewModel>> actions = List.of(v -> v.cancelProcess(null), v -> v.pauseProcess(null),
                v -> v.resumeProcess(null), v -> v.retryProcess(null), v -> v.restartProcess(null));
        for (var action : actions) {
            assertThatThrownBy(() -> action.accept(view))
                    .isInstanceOf(UserFacingException.class).hasMessageContaining("payroll-admin");
        }
        verifyNoInteractions(dispatcher);
    }

    private static ProcessOperationsService refusingToPickUp(String processId) {
        var gate = mock(ProcessOperationsService.class);
        doThrow(new ProcessOperationsService.ProcessStateConflictException(processId, "retry",
                io.mateu.workflow.domain.aggregates.ProcessStatus.ERROR, "its parent gave up its lock: retry the parent"))
                .when(gate).refusePickUpNotApplied(org.mockito.ArgumentMatchers.eq(processId), any(), any(), any());
        return gate;
    }

    /** The engine would leave the child as it is, and only its server's log would say so: the page says it. */
    @Test
    void theProcessPageSaysWhyAChildIsNotPickedUp() {
        var dispatcher = mock(CommandDispatcher.class);
        var view = new SimpleProcessViewModel(dispatcher, null, null, null, null, null, null, null, null, null);
        view.processOperations = providing(refusingToPickUp("p-1"));
        view.id = "p-1";

        List<Consumer<SimpleProcessViewModel>> actions = List.of(v -> v.retryProcess(null), v -> v.restartProcess(null));
        for (var action : actions) {
            assertThatThrownBy(() -> action.accept(view))
                    .isInstanceOf(UserFacingException.class).hasMessageContaining("retry the parent");
        }
        verifyNoInteractions(dispatcher);
    }

    /** A child run may be of a workflow the reader of the parent may not read: its log is not listed. */
    @Test
    void theErrorsTabLeavesOutAChildRunTheCallerMayNotRead() {
        var processes = mock(ProcessRepository.class);
        var steps = mock(StepExecutionRepository.class);
        var logs = mock(LogMessageRepository.class);
        var access = mock(ProcessAccess.class);
        when(access.enforcing()).thenReturn(true);
        var view = new SimpleProcessViewModel(null, processes, steps, null, logs, null, null, null, null, null);
        view.processAccess = providing(access);
        var failed = mock(StepExecution.class);
        when(failed.id()).thenReturn("se-1");
        when(failed.getStatus()).thenReturn(StepExecutionStatus.ERROR);
        when(failed.getStepId()).thenReturn("call");
        var child = mock(Process.class);
        when(child.getWorkflowDefinitionId()).thenReturn("other-team");
        when(processes.findChildIdsByParentStepExecutionIds(Set.of("se-1"))).thenReturn(Map.of("se-1", "child-1"));
        when(processes.findById("child-1")).thenReturn(Optional.of(child));
        when(logs.findByProcessId("child-1")).thenReturn(List.<LogMessage>of());

        assertThat(view.errorRows("parent", List.of(), List.of(failed))).isEmpty();
        verifyNoInteractions(logs);
    }

    /** A test run is of no stored definition: its page asks for what its own document requires. */
    @Test
    void aTestRunsPageAsksForWhatItsDocumentRequires() {
        var processes = mock(ProcessRepository.class);
        var gate = mock(ProcessOperationsService.class);
        var run = mock(Process.class);
        when(run.isTestRun()).thenReturn(true);
        when(processes.findById("t-1")).thenReturn(Optional.of(run));
        doThrow(FlowAuthorizationDeniedException.of("read test run", "eve", List.of(), List.of("payroll-admin")))
                .when(gate).authorizeRead(any(), any());
        var view = new SimpleProcessViewModel(null, processes, null, null, null, null, null, null, null, null);
        view.namespaces = providing(mock(io.mateu.workflow.application.services.NamespaceAccess.class));
        view.processOperations = providing(gate);

        assertThatThrownBy(() -> view.load("t-1", null))
                .isInstanceOf(UserFacingException.class).hasMessageContaining("payroll-admin");
    }
}
