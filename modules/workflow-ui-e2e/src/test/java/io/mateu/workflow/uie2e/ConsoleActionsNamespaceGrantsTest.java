package io.mateu.workflow.uie2e;

import io.mateu.workflow.application.deployment.DefinitionDeploymentService;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.infra.in.ui.pages.process.operate.CompleteStepForm;
import io.mateu.workflow.infra.in.ui.pages.process.operate.MigrateForm;
import io.mateu.workflow.infra.in.ui.pages.process.operate.MigrateInstancesForm;
import io.mateu.workflow.infra.in.ui.pages.process.operate.RetryFromStepForm;
import io.mateu.workflow.security.AuthorizationContext;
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
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * docs/guides/namespaces.md: "The rule is one, and every way in asks it — REST, the MCP tools and the admin console
 * alike". The console's process actions, called over the real HTTP endpoint the browser uses, by eve (namespace:sales)
 * on a process of namespace billing.
 */
@SpringBootTest(classes = UiE2eApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "workflow.security.namespaces.enabled=true",
                "workflow.security.trust-forwarded-token=true",
                "workflow.message-api.allow-anonymous=true",
        })
class ConsoleActionsNamespaceGrantsTest {

    static final String LIST = "io.mateu.workflow.infra.in.ui.pages.process.Processes";
    static final AuthorizationContext BOB = new AuthorizationContext("bob", List.of(), List.of("namespace:billing"));

    @LocalServerPort int port;
    @Autowired DefinitionDeploymentService deployments;
    @Autowired ProcessOperationsService operations;
    @Autowired ProcessRepository processes;

    final HttpClient http = HttpClient.newHttpClient();
    String id;

    @BeforeEach
    void bobRunsABillingProcess() {
        deployments.deploy("grants-billing", """
                id: grants-billing
                name: Billing run
                namespace: billing
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: wait, type: WAIT_FOR_MESSAGE, name: Wait, messageName: grants-go, correlationExpression: businessKey, preconditionStepId: start }
                  - { id: end, type: END, name: End, preconditionStepId: wait }
                """, "test");
        id = operations.start("grants-billing", "grants-" + UUID.randomUUID(),
                List.of(new Variable("iban", "ES-SECRET-9121")), BOB, null).process().getId();
        await(() -> status() == ProcessStatus.RUNNING);
    }

    @Test
    void controlTheViewIsRefusedAndTheRestDoorToo() throws Exception {
        var shown = post("/workflow/processes", "", LIST, "{\"id\":\"" + id + "\"}", "action-on-view-refresh", "namespace:sales");
        assertThat(shown.body()).doesNotContain("ES-SECRET-9121").contains("namespace:billing");
        var rest = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/workflow/api/processes/" + id))
                .header("Authorization", "Bearer " + token("eve", "namespace:sales")).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(rest.statusCode()).as(rest.body()).isEqualTo(403);
        // and the same request by somebody with the grant works, so the request is well formed
        var bobs = post("/workflow/processes", "", LIST, "{\"id\":\"" + id + "\"}" , "action-on-view-copyState", "namespace:billing");
        assertThat(bobs.body()).contains("ES-SECRET-9121");
    }

    /** Control: what Mateu reloads through the view first is refused (the page's own Cancel). */
    @Test
    void controlTheViewsCancelIsRefused() throws Exception {
        var answer = post("/workflow/processes", "", LIST, "{\"id\":\"" + id + "\"}", "action-on-view-cancelProcess",
                "namespace:sales");
        assertThat(answer.body()).contains("namespace:billing");
        assertStaysRunning();
    }

    /** The page is a process eve may read and the state names another one: the one named is the one judged. */
    @Test
    void copyStateDoesNotHandOverAnotherNamespacesProcess() throws Exception {
        var mine = operations.start("ui-long-running", "grants-mine-" + UUID.randomUUID(), List.of(), null, null)
                .process().getId();
        var answer = post("/workflow/processes", "", LIST, "{\"id\":\"" + id + "\"}",
                "{\"initiatorState\":{\"id\":\"" + mine + "\"}}", "action-on-view-copyState", "namespace:sales");
        assertThat(answer.body()).doesNotContain("ES-SECRET-9121");
    }

    @Test
    void theListsCancelIsRefusedOutsideTheCallersNamespaces() throws Exception {
        post("/workflow/processes", "", LIST, selected(), "action-on-row-cancel", "namespace:sales");
        assertStaysRunning();
    }

    @Test
    void theListsRestartIsRefusedOutsideTheCallersNamespaces() throws Exception {
        operations.cancel(id, BOB);
        await(() -> status() == ProcessStatus.CANCELLED);
        post("/workflow/processes", "", LIST, selected(), "action-on-row-restart", "namespace:sales");
        assertStays(ProcessStatus.CANCELLED);
    }

    @Test
    void theListsRetryIsRefusedOutsideTheCallersNamespaces() throws Exception {
        operations.cancel(id, BOB);
        await(() -> status() == ProcessStatus.CANCELLED);
        var answer = post("/workflow/processes", "", LIST, selected(), "action-on-row-retry", "namespace:sales");
        assertThat(answer.body()).contains("Not allowed to retry 1 of 1");
        assertStays(ProcessStatus.CANCELLED);
    }

    /** A refused row does not hold the allowed ones back, and the operator is told it was refused. */
    @Test
    void aRefusedRowDoesNotStopTheAllowedOnes() throws Exception {
        var mine = operations.start("ui-long-running", "grants-bulk-" + UUID.randomUUID(), List.of(), null, null)
                .process().getId();
        await(() -> processes.findById(mine).orElseThrow().getStatus() == ProcessStatus.RUNNING);
        var answer = post("/workflow/processes", "", LIST,
                "{\"crud_selected_items\":[{\"id\":\"" + id + "\"},{\"id\":\"" + mine + "\"}]}",
                "action-on-row-cancel", "namespace:sales");
        assertThat(answer.body()).contains("Not allowed to cancel 1 of 2", "namespace:billing");
        await(() -> processes.findById(mine).orElseThrow().getStatus() == ProcessStatus.CANCELLED);
        assertStaysRunning();
    }

    /** The dialogs of the manual operations list nothing of a process the caller may not read. */
    @Test
    void theOperationDialogsListNothingOfAnotherNamespacesProcess() {
        var mine = operations.start("ui-long-running", "grants-dialog-" + UUID.randomUUID(), List.of(), null, null)
                .process().getId();
        await(() -> processes.findById(mine).orElseThrow().getStatus() == ProcessStatus.RUNNING);
        await(() -> !new RetryFromStepForm().forProcess(mine).options("stepId", null).isEmpty());
        assertThat(new RetryFromStepForm().forProcess(id).options("stepId", null)).isEmpty();
        assertThat(new CompleteStepForm().forProcess(id).options("stepExecutionId", null)).isEmpty();
        assertThat(new MigrateForm().forProcess(id).options("targetVersion", null)).isEmpty();
        assertThat(new MigrateInstancesForm().forDefinition("grants-billing").options("targetVersion", null)).isEmpty();
    }

    private String selected() {
        return "{\"crud_selected_items\":[{\"id\":\"" + id + "\"}]}";
    }

    private void assertStaysRunning() throws Exception {
        assertStays(ProcessStatus.RUNNING);
    }

    private void assertStays(ProcessStatus expected) throws Exception {
        var until = System.nanoTime() + 8_000_000_000L;
        while (System.nanoTime() < until && status() == expected) Thread.sleep(100);
        assertThat(status()).isEqualTo(expected);
    }

    private ProcessStatus status() {
        return processes.findById(id).orElseThrow().getStatus();
    }

    private static void await(java.util.function.BooleanSupplier condition) {
        var until = System.nanoTime() + 30_000_000_000L;
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > until) throw new AssertionError("not reached");
            try { Thread.sleep(50); } catch (InterruptedException e) { throw new IllegalStateException(e); }
        }
    }

    private HttpResponse<String> post(String route, String consumed, String type, String state, String action,
                                      String role) throws Exception {
        return post(route, consumed, type, state, "{}", action, role);
    }

    private HttpResponse<String> post(String route, String consumed, String type, String state, String parameters,
                                      String action, String role) throws Exception {
        var body = """
                {"serverSideType":"%s","appState":{},"componentState":%s,"parameters":%s,
                 "initiatorComponentId":"x","consumedRoute":"%s","route":"%s","actionId":"%s"}
                """.formatted(type, state, parameters, consumed, route, action);
        return http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/_workflow/mateu/v3/sync" + route))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token("eve", role))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
    }

    static String token(String user, String... roles) {
        var encoder = Base64.getUrlEncoder().withoutPadding();
        var list = String.join(",", java.util.Arrays.stream(roles).map(r -> "\"" + r + "\"").toList());
        var claims = "{\"sub\":\"" + user + "\",\"preferred_username\":\"" + user + "\",\"realm_access\":{\"roles\":["
                + list + "]}}";
        return encoder.encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8)) + "."
                + encoder.encodeToString(claims.getBytes(StandardCharsets.UTF_8)) + ".";
    }
}
