package io.mateu.workflow.infra.in.ui.adapters;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.NamespaceAccess;
import io.mateu.workflow.application.services.ProcessAccess;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.security.AuthorizationContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The Steps page shows a step only to who may read its process, as the process page does. */
class StepExecutionsCrudAdapterTest {

    static final AuthorizationContext EVE = new AuthorizationContext("eve", List.of(), List.of("namespace:sales"));
    static final AuthorizationContext BOB = new AuthorizationContext("bob", List.of(), List.of("namespace:billing"));

    final ProcessRepository processes = mock(ProcessRepository.class);
    final WorkflowDefinitionRepository definitions = mock(WorkflowDefinitionRepository.class);

    StepExecutionsCrudAdapter adapter(boolean isolation) {
        when(definitions.findById("billing-run")).thenReturn(Optional.of(
                new WorkflowDefinition("billing-run", "Billing", 1, null, false, 0, false, null, 0, List.of())
                        .withNamespace("billing")));
        when(processes.findById("p-1")).thenReturn(Optional.of(
                Process.builder().id("p-1").workflowDefinitionId("billing-run").build()));
        when(processes.findById("gone")).thenReturn(Optional.empty());
        var beans = new StaticListableBeanFactory();
        beans.addBean("definitions", definitions);
        beans.addBean("processes", processes);
        beans.addBean("access", ProcessAccess.of(new NamespaceAccess(isolation,
                beans.getBeanProvider(WorkflowDefinitionRepository.class)), definitions, false));
        var adapter = new StepExecutionsCrudAdapter(mock(StepExecutionRepository.class));
        adapter.processAccess = beans.getBeanProvider(ProcessAccess.class);
        adapter.processes = beans.getBeanProvider(ProcessRepository.class);
        return adapter;
    }

    @Test
    void aStepOfAProcessInAHiddenNamespaceIsNotShown() {
        var adapter = adapter(true);
        assertThat(adapter.readable("p-1", EVE)).isFalse();
        assertThat(adapter.readable("p-1", null)).isFalse();
        assertThat(adapter.readable("p-1", BOB)).isTrue();
        assertThat(adapter.readable("gone", EVE)).isTrue();
    }

    @Test
    void withNoRuleOnNothingIsLookedUp() {
        var adapter = adapter(false);
        org.mockito.Mockito.clearInvocations(processes);
        assertThat(adapter.readable("p-1", EVE)).isTrue();
        verifyNoInteractions(processes);
        assertThat(new StepExecutionsCrudAdapter(mock(StepExecutionRepository.class)).readable("p-1", EVE)).isTrue();
    }
}
