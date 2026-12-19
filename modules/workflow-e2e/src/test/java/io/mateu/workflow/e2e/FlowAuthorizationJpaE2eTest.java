package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Flow authorization on JPA, with a definition imported from the classpath — the configuration in which a
 * definition's {@code requiredScopes}/{@code requiredRoles} used to be dropped on save, so anyone could start it
 * (fixed in V67). Each door that starts a process reads the definition through the repository, so the stored
 * row is what decides: the API/console/MCP door ({@link ProcessOperationsService#start}) and the creation event
 * (the Kafka/in-process upstream path, also the one synchronous invocations and triggers end in).
 */
@TestPropertySource(properties = "workflow.security.flow-authorization.enabled=true")
class FlowAuthorizationJpaE2eTest extends AbstractJpaE2eTest {

    static final AuthorizationContext OUTSIDER = new AuthorizationContext("eve", List.of("payroll:start"), List.of("staff"));
    static final AuthorizationContext ADMIN =
            new AuthorizationContext("ada", List.of("payroll:start"), List.of("payroll-admins"));

    @Autowired ProcessOperationsService operations;
    @Autowired WorkflowDefinitionRepository definitions;
    @Autowired JdbcTemplate jdbc;

    @Test
    void theStoredDefinitionKeepsItsRequirements() {
        assertThat(definitions.findById("payroll-restricted")).hasValueSatisfying(definition -> {
            assertThat(definition.requiredScopes()).containsExactly("payroll:start");
            assertThat(definition.requiredRoles()).containsExactly("payroll-admins");
        });
        assertThat(jdbc.queryForObject("select required_roles_json from workflow_definition_entity"
                + " where id = 'payroll-restricted'", String.class)).contains("payroll-admins");
    }

    @Test
    void theApiDoorRefusesACallerWithoutTheRoleAndLetsTheAdminIn() {
        assertThatThrownBy(() -> operations.start("payroll-restricted", "pay-eve", List.of(), OUTSIDER, null))
                .isInstanceOf(FlowAuthorizationDeniedException.class)
                .hasMessageContaining("payroll-admins");
        assertThat(processOpt("pay-eve")).isEmpty();

        operations.start("payroll-restricted", "pay-ada", List.of(), ADMIN, null);
        assertThat(processOpt("pay-ada")).isPresent();
    }

    @Test
    void theCreationEventRefusesACallerWithoutTheRole() {
        assertThatThrownBy(() -> processUpstreamEventUseCase.handle(
                new io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand(
                        new ProcessCreationRequested("payroll-restricted", "pay-evt", List.of(), null, OUTSIDER))))
                .isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThat(processOpt("pay-evt")).isEmpty();
    }

    /**
     * {@code businessKeyPolicy: terminateRunning} cancels the run holding the key for the one that replaces it —
     * so a start that is refused must not: a caller who may not start the workflow could otherwise cancel anyone's
     * run of it by naming its key.
     */
    @Test
    void aRefusedStartLeavesTheRunningHolderOfTheKeyAlone() throws Exception {
        worker.on("pay-work", io.mateu.workflow.e2e.support.TestWorker.deferForever());
        var id = operations.start("payroll-replaceable", "pay-held", List.of(), ADMIN, null).process().getId();
        awaitStatus("pay-held", io.mateu.workflow.domain.aggregates.ProcessStatus.RUNNING);

        var nobody = new AuthorizationContext("mallory", List.of(), List.of());
        assertThatThrownBy(() -> operations.start("payroll-replaceable", "pay-held", List.of(), nobody, null))
                .isInstanceOf(FlowAuthorizationDeniedException.class);

        Thread.sleep(1000);   // a cancellation would travel the outbox
        var runs = processRepository.findAllByBusinessKey("pay-held");
        assertThat(runs).hasSize(1);
        assertThat(runs.get(0).getId()).isEqualTo(id);
        assertThat(runs.get(0).getStatus()).isEqualTo(io.mateu.workflow.domain.aggregates.ProcessStatus.RUNNING);
    }
}
