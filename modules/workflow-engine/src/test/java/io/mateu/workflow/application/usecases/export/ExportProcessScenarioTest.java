package io.mateu.workflow.application.usecases.export;

import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.services.SensitiveFixtures;
import io.mateu.workflow.application.services.SensitiveVariableRevealService;
import io.mateu.workflow.application.usecases.process.operate.OperatorAudit;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.infra.in.rest.ProcessScenarioRestController;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.CallerResolver;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static io.mateu.workflow.application.services.SensitiveFixtures.CARD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Who may export a process as a scenario, with what in it — the use case, its REST door and its MCP tool. */
class ExportProcessScenarioTest {

    static final AuthorizationContext AUDITOR = new AuthorizationContext("alice", List.of(), List.of("pci-auditor"));
    static final AuthorizationContext CLERK = new AuthorizationContext("bob", List.of(), List.of("clerk"));

    final ProcessOperationsService processes = mock(ProcessOperationsService.class);
    final OperatorAudit audit = mock(OperatorAudit.class);
    final SensitiveVariableRevealService reveal = new SensitiveVariableRevealService(processes, audit, List.of("pci-auditor"));
    final ExportProcessScenario export = new ExportProcessScenario(processes, reveal, audit);
    final AtomicReference<AuthorizationContext> caller = new AtomicReference<>();
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        var process = SensitiveFixtures.process("p1").withStarted(LocalDateTime.of(2026, 12, 1, 9, 0));
        var start = StepExecution.create(SensitiveFixtures.definition().steps().getFirst(), "p1", 1).toBuilder()
                .status(StepExecutionStatus.COMPLETED).startedAt(process.getStarted()).finishedAt(process.getStarted())
                .variables(process.getVariables()).build();
        when(processes.get(eq("p1"), any())).thenReturn(process);
        when(processes.get(eq("nope"), any())).thenThrow(new ProcessOperationsService.ProcessNotFoundException("No process with id 'nope'."));
        when(processes.steps(eq("p1"), any())).thenReturn(List.of(start));
        when(processes.logs(eq("p1"), any())).thenReturn(List.of());
        var apiProperties = new MessageApiProperties();
        apiProperties.setAllowAnonymous(true);
        var beans = new StaticListableBeanFactory();
        beans.addBean("caller", (CallerResolver) caller::get);
        mvc = MockMvcBuilders.standaloneSetup(new ProcessScenarioRestController(export, apiProperties,
                beans.getBeanProvider(CallerResolver.class))).build();
    }

    @Test
    void anyoneWhoMayReadTheProcessGetsItWithPlaceholdersAndNoAuditLine() {
        var scenario = export.export("p1", null, CLERK);

        assertThat(scenario.toYaml()).doesNotContain(CARD).doesNotContain("123-45-6789").contains("cardNumber: 0").contains("ssn: \"••••\"");
        assertThat(scenario.maskedVariables()).contains("cardNumber", "patient");
        verify(audit, never()).performed(any(io.mateu.workflow.domain.aggregates.Process.class), any(), any(), any(), any(), any());
    }

    @Test
    void sensitiveValuesInClearNeedAReasonAndARevealRoleAndAreAudited() {
        var clear = new ProcessScenarioOptions(true, "chargeback CB-1", List.of(), null, List.of(), false);

        assertThatThrownBy(() -> export.export("p1", new ProcessScenarioOptions(true, " ", List.of(), null, List.of(), false), AUDITOR))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("reason");
        assertThatThrownBy(() -> export.export("p1", clear, CLERK))
                .isInstanceOf(FlowAuthorizationDeniedException.class).hasMessageContaining("pci-auditor");
        verify(audit).refused(eq("p1"), isNull(), eq(ExportProcessScenario.EXPORT_SCENARIO), eq("bob"), eq("chargeback CB-1"),
                contains("reveal roles"));
        assertThatThrownBy(() -> export.export("p1", clear, null)).isInstanceOf(FlowAuthorizationDeniedException.class);

        var scenario = export.export("p1", clear, AUDITOR);

        assertThat(scenario.toYaml()).contains(CARD);
        assertThat(scenario.sensitiveIncluded()).isTrue();
        verify(audit).performed(any(io.mateu.workflow.domain.aggregates.Process.class), isNull(),
                eq(ExportProcessScenario.EXPORT_SCENARIO), eq("alice"), eq("chargeback CB-1"), contains("in clear"));
    }

    @Test
    void aMalformedMaskPatternIsRefused() {
        assertThatThrownBy(() -> export.export("p1", new ProcessScenarioOptions(false, null, List.of("a b"), null,
                List.of(), false), CLERK)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("mask");
    }

    @Test
    void restAnswersYamlByDefaultAndJsonWhenAsked() throws Exception {
        mvc.perform(get("/workflow/api/processes/p1/scenario"))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", org.hamcrest.Matchers.startsWith("application/yaml")))
                .andExpect(header().string("Content-Disposition", org.hamcrest.Matchers.containsString("payment-bk-p1.yaml")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("workflow: \"payment\"")));
        mvc.perform(get("/workflow/api/processes/p1/scenario").accept(MediaType.APPLICATION_JSON)
                        .param("mask", "amount").param("expectVariables", "none"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.workflow").value("payment"))
                .andExpect(jsonPath("$.variables.amount").value(0))
                .andExpect(jsonPath("$.variables.cardNumber").value(0));
    }

    @Test
    void restRefusesWhatTheUseCaseRefuses() throws Exception {
        caller.set(CLERK);
        mvc.perform(get("/workflow/api/processes/p1/scenario").param("includeSensitive", "true").param("reason", "x"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("pci-auditor")));
        mvc.perform(get("/workflow/api/processes/p1/scenario").param("includeSensitive", "true"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/workflow/api/processes/p1/scenario").param("expectVariables", "some"))
                .andExpect(status().isBadRequest());
        mvc.perform(get("/workflow/api/processes/nope/scenario"))
                .andExpect(status().isNotFound());
        caller.set(AUDITOR);
        mvc.perform(get("/workflow/api/processes/p1/scenario").param("includeSensitive", "true").param("reason", "audit")
                        .param("variables", "amount,cardNumber"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString(CARD)));
    }
}
