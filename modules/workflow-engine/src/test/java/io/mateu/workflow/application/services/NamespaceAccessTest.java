package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class NamespaceAccessTest {

    static WorkflowDefinition definition(String id, String namespace) {
        return new WorkflowDefinition(id, "The " + id, 1, null, false, 0, false, null, 0, List.of())
                .withNamespace(namespace);
    }

    static final List<WorkflowDefinition> DEFINITIONS = List.of(
            definition("billing-run", "billing"), definition("hr-onboard", "hr"), definition("shared", null));

    static NamespaceAccess access(boolean enabled) {
        var repository = mock(WorkflowDefinitionRepository.class);
        when(repository.findAll()).thenReturn(DEFINITIONS);
        when(repository.findById(anyString())).thenAnswer(call -> DEFINITIONS.stream()
                .filter(d -> d.id().equals(call.getArgument(0))).findFirst());
        var beans = new StaticListableBeanFactory();
        beans.addBean("definitions", repository);
        return new NamespaceAccess(enabled, beans.getBeanProvider(WorkflowDefinitionRepository.class));
    }

    static AuthorizationContext granted(String... roles) {
        return new AuthorizationContext("ana", List.of(), List.of(roles));
    }

    @Test
    void withIsolationOffEveryoneSeesEverythingAndTheFilterStillNarrows() {
        var access = access(false);
        assertThat(access.mayAccess("hr-onboard", granted())).isTrue();
        assertThat(access.narrow(null, granted(), null)).isNull();
        assertThat(access.narrow(null, granted(), "billing")).containsExactly("billing-run");
        assertThat(access.narrow(null, granted(), "-")).containsExactly("shared");
        assertThat(access.narrow(Set.of("hr-onboard"), granted(), "billing"))
                .containsExactly(ProcessListingService.NO_DEFINITION);
    }

    @Test
    void withIsolationOnACallerSeesItsNamespacesAndTheGlobalOnes() {
        var access = access(true);
        var billing = granted("namespace:billing");
        assertThat(access.narrow(null, billing, null)).containsExactlyInAnyOrder("billing-run", "shared");
        assertThat(access.narrow(null, billing, "hr")).containsExactly(ProcessListingService.NO_DEFINITION);
        assertThat(access.namespaces(billing)).containsExactly("billing");
        assertThat(access.lists(definition("x", "hr"), billing, null)).isFalse();
        assertThat(access.lists(definition("x", null), billing, null)).isTrue();

        assertThatCode(() -> access.refuseIfHidden("billing-run", billing, "read")).doesNotThrowAnyException();
        assertThatCode(() -> access.refuseIfHidden("shared", billing, "read")).doesNotThrowAnyException();
        assertThatThrownBy(() -> access.refuseIfHidden("hr-onboard", billing, "read"))
                .isInstanceOf(FlowAuthorizationDeniedException.class);
    }

    @Test
    void theWildcardAScopeAndTheSystemCallerSeeEverything() {
        var access = access(true);
        assertThat(access.narrow(null, granted("namespace:*"), null)).isNull();
        assertThat(access.narrow(null, AuthorizationContext.SYSTEM, null)).isNull();
        var byScope = new AuthorizationContext("bot", List.of("namespace:hr"), List.of());
        assertThat(access.mayAccess("hr-onboard", byScope)).isTrue();
        assertThat(access.mayAccess("billing-run", byScope)).isFalse();
    }

    @Test
    void anInlineChildDefinitionTakesItsOwnersNamespace() {
        var access = access(true);
        var child = "hr-onboard" + io.mateu.workflow.domain.services.EmbeddedProcessDefinitions.SEPARATOR + "collect-documents";
        assertThat(access.namespaceOf(child)).isEqualTo("hr");
        assertThat(access.namespaceOf("unknown")).isNull();
    }
}
