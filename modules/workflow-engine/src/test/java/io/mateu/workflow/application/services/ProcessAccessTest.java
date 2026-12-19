package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.domain.aggregates.WorkflowStatus;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The one rule every door asks: may this caller touch processes of this definition — its namespace
 * (workflow.security.namespaces.enabled) and what it requires (workflow.security.flow-authorization.enabled).
 */
class ProcessAccessTest {

    static WorkflowDefinition definition(String id, String namespace, List<String> roles) {
        return new WorkflowDefinition(id, "The " + id, 1, "", false, 0, false, null, 0, List.of(), false,
                WorkflowStatus.ACTIVE, WorkflowStatus.ACTIVE, List.of(), roles, 0, null).withNamespace(namespace);
    }

    static final List<WorkflowDefinition> DEFINITIONS = List.of(
            definition("billing-run", "billing", List.of()),
            definition("billing-close", "billing", List.of("billing-admins")),
            definition("shared", null, List.of()));

    static final AuthorizationContext EVE = new AuthorizationContext("eve", List.of(), List.of("namespace:sales"));
    static final AuthorizationContext SAM = new AuthorizationContext("sam", List.of(), List.of("namespace:billing"));
    static final AuthorizationContext BOB =
            new AuthorizationContext("bob", List.of(), List.of("namespace:billing", "billing-admins"));

    static ProcessAccess access(boolean namespaces, boolean flowAuthorization) {
        var repository = mock(WorkflowDefinitionRepository.class);
        when(repository.findAll()).thenReturn(DEFINITIONS);
        when(repository.findById(anyString())).thenAnswer(call -> DEFINITIONS.stream()
                .filter(d -> d.id().equals(call.getArgument(0))).findFirst());
        var beans = new StaticListableBeanFactory();
        beans.addBean("definitions", repository);
        var provider = beans.getBeanProvider(WorkflowDefinitionRepository.class);
        return new ProcessAccess(new NamespaceAccess(namespaces, provider), provider, flowAuthorization);
    }

    @Test
    void withNeitherRuleOnEverybodyPasses() {
        var access = access(false, false);
        assertThat(access.enforcing()).isFalse();
        assertThatCode(() -> access.authorize("billing-close", null, "read")).doesNotThrowAnyException();
        assertThat(access.permits("billing-close", EVE)).isTrue();
        assertThat(ProcessAccess.open().permits("anything", null)).isTrue();
    }

    @Test
    void aNamespaceTheCallerIsNotGrantedIsRefusedNamingTheGrant() {
        var access = access(true, false);
        assertThatThrownBy(() -> access.authorize("billing-run", EVE, "read process 'p'"))
                .isInstanceOf(FlowAuthorizationDeniedException.class)
                .hasMessageContaining("read process 'p'").hasMessageContaining("namespace:billing");
        assertThat(access.permits("billing-run", SAM)).isTrue();
        assertThat(access.permits("billing-close", SAM)).as("roles are not asked while flow authorization is off").isTrue();
        assertThat(access.permits("shared", EVE)).as("a definition with no namespace is everybody's").isTrue();
    }

    @Test
    void whatTheDefinitionRequiresIsAskedOnTopOfItsNamespace() {
        var access = access(true, true);
        assertThatThrownBy(() -> access.authorize("billing-close", SAM, "retry"))
                .isInstanceOf(FlowAuthorizationDeniedException.class).hasMessageContaining("billing-admins");
        assertThatCode(() -> access.authorize("billing-close", BOB, "retry")).doesNotThrowAnyException();
        assertThatThrownBy(() -> access.authorizeStart(DEFINITIONS.get(1), EVE, "a schedule"))
                .isInstanceOf(FlowAuthorizationDeniedException.class).hasMessageContaining("namespace:billing");
    }

    /** No caller is nobody, not the engine: a door that cannot say who asks gets what an anonymous caller gets. */
    @Test
    void anUnidentifiedCallerHoldsNothingAndOnlyTheEngineItselfIsExempt() {
        var access = access(true, true);
        assertThat(access.permits("billing-run", null)).isFalse();
        assertThat(access.permits("shared", null)).isTrue();
        assertThat(access.permits("billing-close", AuthorizationContext.SYSTEM)).isTrue();
        assertThat(access.permits("billing-close", new AuthorizationContext("system", List.of(), List.of())))
                .as("a caller who is merely named system").isFalse();
    }

    /** A child written in line runs as {@code <workflow>.<step>}, which nothing stores: its workflow's rules apply. */
    @Test
    void anInlineChildIsJudgedAsTheWorkflowItIsWrittenIn() {
        var access = access(true, true);
        assertThat(access.permits("billing-close.settle", SAM)).isFalse();
        assertThat(access.permits("billing-close.settle", BOB)).isTrue();
        assertThat(access.permits("billing-run.settle", EVE)).isFalse();
    }

    @Test
    void aListingKeepsOnlyTheRowsTheCallerMayRead() {
        var access = access(true, true);
        var rows = List.of("billing-run", "billing-close", "shared");
        assertThat(access.visible(rows, row -> row, EVE)).containsExactly("shared");
        assertThat(access.visible(rows, row -> row, SAM)).containsExactly("billing-run", "shared");
        assertThat(access.visible(rows, row -> row, BOB)).containsExactlyElementsOf(rows);
        assertThat(access.visible(rows, row -> row, AuthorizationContext.SYSTEM)).containsExactlyElementsOf(rows);
    }
}
