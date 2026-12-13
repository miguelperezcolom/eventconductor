package io.mateu.workflow.infra.in.mcp;

import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.services.SensitiveFixtures;
import io.mateu.workflow.application.services.SensitiveVariableRevealService;
import io.mateu.workflow.application.usecases.export.ExportProcessScenario;
import io.mateu.workflow.application.usecases.process.operate.OperatorAudit;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.CallerResolver;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.time.LocalDateTime;
import java.util.List;

import static io.mateu.workflow.application.services.SensitiveFixtures.CARD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProcessScenarioMcpToolsTest {

    static final AuthorizationContext AUDITOR = new AuthorizationContext("alice", List.of(), List.of("pci-auditor"));

    final ProcessOperationsService processes = mock(ProcessOperationsService.class);
    final OperatorAudit audit = mock(OperatorAudit.class);
    final ExportProcessScenario export = new ExportProcessScenario(processes,
            new SensitiveVariableRevealService(processes, audit, List.of("pci-auditor")), audit);

    ProcessScenarioMcpToolsTest() {
        var process = SensitiveFixtures.process("p1").withStarted(LocalDateTime.of(2026, 12, 1, 9, 0));
        var start = StepExecution.create(SensitiveFixtures.definition().steps().getFirst(), "p1", 1).toBuilder()
                .status(StepExecutionStatus.COMPLETED).startedAt(process.getStarted()).finishedAt(process.getStarted())
                .variables(process.getVariables()).build();
        when(processes.get(eq("p1"), any())).thenReturn(process);
        when(processes.steps(eq("p1"), any())).thenReturn(List.of(start));
        when(processes.logs(eq("p1"), any())).thenReturn(List.of());
    }

    @Test
    void theMcpToolExportsTheSameWayAndSaysWhyWhenItDoesNot() {
        var tools = new ProcessScenarioMcpTools(export);
        assertThat(tools.getSystemContext()).contains("exportProcessScenario");

        assertThat(tools.exportProcessScenario("p1", null, null, null, null, null, null, null))
                .startsWith("# Exported by EventConductor").doesNotContain(CARD);
        assertThat(tools.exportProcessScenario("p1", "json", "amount", "all", null, false, false, null))
                .startsWith("{").contains("\"workflow\" : \"payment\"");
        assertThat(tools.exportProcessScenario("p1", null, null, null, null, null, true, "audit"))
                .startsWith("Refused:");

        var beans = new StaticListableBeanFactory();
        beans.addBean("caller", (CallerResolver) () -> AUDITOR);
        tools.callerResolver = beans.getBeanProvider(CallerResolver.class);
        assertThat(tools.exportProcessScenario("p1", "yaml", null, null, "cardNumber", null, true, "audit")).contains(CARD);
        verify(audit).performed(any(io.mateu.workflow.domain.aggregates.Process.class), isNull(), anyString(), eq("alice"),
                eq("audit"), anyString());
    }
}
