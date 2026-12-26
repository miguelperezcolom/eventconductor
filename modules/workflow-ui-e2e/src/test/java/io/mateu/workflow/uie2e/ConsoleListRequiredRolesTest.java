package io.mateu.workflow.uie2e;

import io.mateu.workflow.application.deployment.DefinitionDeploymentService;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import io.mateu.workflow.uie2e.support.UiE2eApplication;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Flow authorization: a workflow's requiredRoles, and the Processes page's bulk "Cancel" by somebody without them. */
@SpringBootTest(classes = UiE2eApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "workflow.security.flow-authorization.enabled=true",
                "workflow.security.trust-forwarded-token=true",
                "workflow.message-api.allow-anonymous=true",
        })
class ConsoleListRequiredRolesTest {

    static final AuthorizationContext BOSS = new AuthorizationContext("boss", List.of(), List.of("payroll-admin"));
    static final AuthorizationContext EVE = new AuthorizationContext("eve", List.of(), List.of("intern"));

    @LocalServerPort int port;
    @Autowired DefinitionDeploymentService deployments;
    @Autowired ProcessOperationsService operations;
    @Autowired ProcessRepository processes;
    String id;

    @BeforeEach
    void aPayrollRun() throws Exception {
        deployments.deploy("roles-payroll", """
                id: roles-payroll
                name: Payroll
                requiredRoles: [payroll-admin]
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: wait, type: WAIT_FOR_MESSAGE, name: Wait, messageName: roles-pay, correlationExpression: businessKey, preconditionStepId: start }
                  - { id: end, type: END, name: End, preconditionStepId: wait }
                """, "test");
        id = operations.start("roles-payroll", "roles-" + UUID.randomUUID(), List.of(), BOSS, null).process().getId();
        var until = System.nanoTime() + 30_000_000_000L;
        while (status() != ProcessStatus.RUNNING && System.nanoTime() < until) Thread.sleep(50);
        assertThat(status()).isEqualTo(ProcessStatus.RUNNING);
    }

    @Test
    void controlTheServiceBehindRestAndMcpRefuses() {
        assertThatThrownBy(() -> operations.cancel(id, EVE)).isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThat(status()).isEqualTo(ProcessStatus.RUNNING);
    }

    @Test
    void theListsCancelNeedsTheRolesTheWorkflowRequires() throws Exception {
        var route = "/workflow/processes";
        var body = """
                {"serverSideType":"io.mateu.workflow.infra.in.ui.pages.process.Processes","appState":{},
                 "componentState":{"crud_selected_items":[{"id":"%s"}]},"parameters":{},
                 "initiatorComponentId":"x","consumedRoute":"","route":"%s","actionId":"action-on-row-cancel"}
                """.formatted(id, route);
        HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/_workflow/mateu/v3/sync" + route))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + ConsoleActionsNamespaceGrantsTest.token("eve", "intern"))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        var until = System.nanoTime() + 8_000_000_000L;
        while (System.nanoTime() < until && status() == ProcessStatus.RUNNING) Thread.sleep(100);
        assertThat(status()).isEqualTo(ProcessStatus.RUNNING);
    }

    private ProcessStatus status() {
        return processes.findById(id).orElseThrow().getStatus();
    }
}
