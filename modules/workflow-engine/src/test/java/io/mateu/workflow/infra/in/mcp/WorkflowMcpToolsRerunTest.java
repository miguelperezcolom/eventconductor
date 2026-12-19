package io.mateu.workflow.infra.in.mcp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;

/**
 * The two ways an agent can run a stopped process again. Both publish rather than act, for the
 * same reason the UI does: the call lands on whichever node took it, and the process belongs to
 * the one holding its partition.
 *
 * <p>Which of the two an agent picks is decided entirely by the tool descriptions, so those carry
 * the difference — where it stopped versus from the beginning — and the statuses each accepts.
 */
@ExtendWith(MockitoExtension.class)
class WorkflowMcpToolsRerunTest {

    @Mock io.mateu.workflow.application.out.ProcessRepository processRepository;
    @Mock io.mateu.workflow.application.out.StepExecutionRepository stepExecutionRepository;
    @Mock io.mateu.workflow.application.out.LogMessageRepository logMessageRepository;
    @Mock io.mateu.workflow.application.usecases.process.retry.RetryProcessUseCase retryProcessUseCase;
    @Mock io.mateu.workflow.application.usecases.gitimport.ImportWorkflowDefinitionsFromGitUseCase importWorkflowDefinitionsFromGitUseCase;
    @Mock io.mateu.workflow.application.services.CommandDispatcher commandDispatcher;

    @Mock io.mateu.workflow.application.services.ProcessOperationsService operations;

    @InjectMocks WorkflowMcpTools tools;

    @Test
    void retryPublishesARetryRequestKeyedByTheProcess() {
        tools.operations = operations;

        var result = tools.retryProcess("p-1");

        verify(operations).retry("p-1", null);
        assertThat(result).contains("p-1");
    }

    @Test
    void restartPublishesARestartRequestKeyedByTheProcess() {
        tools.operations = operations;

        var result = tools.restartProcess("p-1");

        verify(operations).restart("p-1", null);
        assertThat(result).contains("p-1");
    }
}
