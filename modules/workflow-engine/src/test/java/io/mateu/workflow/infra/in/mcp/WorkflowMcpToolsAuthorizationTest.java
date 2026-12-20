package io.mateu.workflow.infra.in.mcp;

import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.readmodel.ProcessIndexQueryService;
import io.mateu.workflow.application.services.CommandDispatcher;
import io.mateu.workflow.application.services.MessageDispatcher;
import io.mateu.workflow.application.services.NamespaceAccess;
import io.mateu.workflow.application.services.ProcessAccess;
import io.mateu.workflow.application.services.ProcessAnalyticsService;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.usecases.gitimport.ImportWorkflowDefinitionsFromGitUseCase;
import io.mateu.workflow.application.usecases.process.pause.PauseProcessUseCase;
import io.mateu.workflow.application.usecases.lifecycle.PauseWorkflowUseCase;
import io.mateu.workflow.application.usecases.process.retry.RetryProcessUseCase;
import io.mateu.workflow.application.usecases.process.resume.ResumeProcessUseCase;
import io.mateu.workflow.application.usecases.lifecycle.ResumeWorkflowUseCase;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.CallerResolver;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * An MCP tool is one more door to a process: it asks the operations the REST API asks, for the caller of the MCP
 * session, so a tool neither reads nor commands what that caller could not over REST. A process in a namespace
 * the caller is not granted does not exist for them; one whose definition requires what they lack is refused.
 */
class WorkflowMcpToolsAuthorizationTest {

    static final AuthorizationContext EVE = new AuthorizationContext("eve", List.of(), List.of("namespace:sales"));
    static final AuthorizationContext BOB = new AuthorizationContext("bob", List.of(), List.of("namespace:billing"));

    final ProcessRepository processes = mock(ProcessRepository.class);
    final LogMessageRepository logs = mock(LogMessageRepository.class);
    final PauseWorkflowUseCase pauseWorkflow = mock(PauseWorkflowUseCase.class);
    final ResumeWorkflowUseCase resumeWorkflow = mock(ResumeWorkflowUseCase.class);
    final ImportWorkflowDefinitionsFromGitUseCase gitImport = mock(ImportWorkflowDefinitionsFromGitUseCase.class);
    final MessageDispatcher messages = mock(MessageDispatcher.class);
    final ProcessAnalyticsService analytics = mock(ProcessAnalyticsService.class);
    final ProcessOperationsService operations = mock(ProcessOperationsService.class);
    final AtomicReference<AuthorizationContext> caller = new AtomicReference<>(EVE);
    WorkflowMcpTools tools;

    @BeforeEach
    void setUp() {
        var definitions = mock(WorkflowDefinitionRepository.class);
        var billing = new WorkflowDefinition("billing-run", "Billing", 1, null, false, 0, false, null, 0, List.of())
                .withNamespace("billing");
        when(definitions.findById(anyString())).thenAnswer(call ->
                "billing-run".equals(call.getArgument(0)) ? Optional.of(billing) : Optional.empty());
        when(definitions.findAll()).thenReturn(List.of(billing));
        var beans = new StaticListableBeanFactory();
        beans.addBean("definitions", definitions);
        var namespaces = new NamespaceAccess(true, beans.getBeanProvider(WorkflowDefinitionRepository.class));
        beans.addBean("namespaces", namespaces);
        beans.addBean("callers", (CallerResolver) caller::get);

        tools = new WorkflowMcpTools(processes, mock(StepExecutionRepository.class), logs,
                mock(RetryProcessUseCase.class), mock(PauseProcessUseCase.class), mock(ResumeProcessUseCase.class),
                pauseWorkflow, resumeWorkflow, gitImport, mock(CommandDispatcher.class), messages, analytics,
                mock(ProcessIndexQueryService.class));
        tools.namespaces = beans.getBeanProvider(NamespaceAccess.class);
        tools.callers = beans.getBeanProvider(CallerResolver.class);
        tools.operations = operations;
        when(operations.access()).thenReturn(ProcessAccess.of(namespaces, definitions, false));

        when(processes.findById("p-1")).thenReturn(Optional.of(Process.builder().id("p-1").name("Billing")
                .businessKey("bk-1").workflowDefinitionId("billing-run").status(ProcessStatus.ERROR)
                .variables(List.of()).build()));
    }

    @Test
    void aProcessOfAHiddenNamespaceDoesNotExistForTheReads() {
        for (Runnable read : List.<Runnable>of(() -> tools.getProcessDetails("p-1"), () -> tools.getProcessLogs("p-1"),
                () -> tools.getProcessAiUsage("p-1"))) {
            assertThatThrownBy(read::run).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("Process not found: p-1");
        }
        verifyNoInteractions(logs);
    }

    @Test
    void aReadTheDefinitionDoesNotAllowIsRefusedAsOverRest() {
        caller.set(BOB);
        doThrow(FlowAuthorizationDeniedException.of("read process 'p-1'", "bob", List.of(), List.of("billing-admins")))
                .when(operations).authorizeRead(any(Process.class), any());
        assertThatThrownBy(() -> tools.getProcessLogs("p-1")).isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThatThrownBy(() -> tools.getProcessDetails("p-1")).isInstanceOf(FlowAuthorizationDeniedException.class);
        verifyNoInteractions(logs);
    }

    @Test
    void aCommandIsAskedOfTheOperationsForTheCallerAndARefusalIsToldToTheAgent() {
        doThrow(FlowAuthorizationDeniedException.of("retry process 'p-1'", "eve", List.of(), List.of("namespace:billing")))
                .when(operations).retry("p-1", EVE);
        assertThat(tools.retryProcess("p-1")).startsWith("Refused: ").contains("namespace:billing");

        assertThat(tools.pauseProcess("p-1")).startsWith("Pause requested");
        verify(operations).pause("p-1", EVE);
        tools.restartProcess("p-1");
        verify(operations).restart("p-1", EVE);
        tools.resumeProcess("p-1");
        verify(operations).resume("p-1", EVE);
    }

    @Test
    void aDefinitionOfAHiddenNamespaceIsNeitherPausedNorResumed() {
        assertThat(tools.pauseWorkflow("billing-run")).startsWith("Refused: ").contains("namespace:billing");
        assertThat(tools.resumeWorkflow("billing-run")).startsWith("Refused: ");
        verifyNoInteractions(pauseWorkflow, resumeWorkflow);

        caller.set(BOB);
        assertThat(tools.pauseWorkflow("billing-run")).isEqualTo("Pause triggered for workflow definition billing-run");
        verify(pauseWorkflow).handle("billing-run");
    }

    @Test
    void aMessageTravelsAsItsSender() {
        tools.sendMessage("paid", "bk-1", Map.of());
        var sent = ArgumentCaptor.forClass(MessageReceived.class);
        verify(messages).dispatch(sent.capture());
        assertThat(sent.getValue().sender()).isEqualTo(EVE);
    }

    @Test
    void analyticsAreAskedForTheCaller() {
        when(analytics.analyzeAll(any(), any())).thenReturn(List.of());
        tools.getWorkflowAnalytics(null, 30);
        verify(analytics).analyzeAll(any(), org.mockito.ArgumentMatchers.eq(EVE));
        when(analytics.analyze(anyString(), any(), any())).thenReturn(Optional.empty());
        assertThatThrownBy(() -> tools.findBottleneck("billing-run", 30)).isInstanceOf(IllegalArgumentException.class);
        verify(analytics).analyze(org.mockito.ArgumentMatchers.eq("billing-run"), any(), org.mockito.ArgumentMatchers.eq(EVE));
    }

    @Test
    void aGitImportNeedsEveryNamespace() {
        assertThat(tools.importWorkflowDefinitionsFromGit()).startsWith("Refused: ");
        verify(gitImport, never()).handle();
    }
}
