package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.ProcessListingFilter;
import io.mateu.workflow.application.services.BatchOperationService;
import io.mateu.workflow.application.services.EventTriggerService;
import io.mateu.workflow.application.services.InboundEventService;
import io.mateu.workflow.application.services.IncidentService;
import io.mateu.workflow.application.services.ProcessAnalyticsService;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.services.ScheduleService;
import io.mateu.workflow.application.sync.SyncInvocationService;
import io.mateu.workflow.application.updates.ProcessUpdateService;
import io.mateu.workflow.domain.aggregates.InboundEvent;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.batch.BatchOperationFilter;
import io.mateu.workflow.domain.batch.BatchOperationType;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.in.mcp.WorkflowMcpTools;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.CallerResolver;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Namespace isolation and flow authorization at every door, not only the process API. The definitions live in
 * namespace {@code billing}; one of them also asks for the role {@code billing-admins}. Eve is granted namespace
 * {@code sales} only, Sam the namespace but not the role, Bob both. Whatever Eve tries — a synchronous
 * invocation, an update, a schedule, a trigger, an incident, a batch, a message, an MCP tool — is refused or
 * comes back empty, and the same call by Bob works: the rule is one component ({@code ProcessAccess}), asked by
 * every service.
 */
@TestPropertySource(properties = {
        "workflow.security.namespaces.enabled=true",
        "workflow.security.flow-authorization.enabled=true",
        "workflow.test-runs.required-roles=billing-admins",
        "workflow.test-runs.enabled=true",
        "workflow.projection.enabled=true",
})
@Import(NamespaceIsolationE2eTest.Callers.class)
class NamespaceIsolationE2eTest extends AbstractE2eTest {

    /** Who the doors that resolve their caller themselves (MCP tools) are talking to. */
    static final AtomicReference<AuthorizationContext> CURRENT = new AtomicReference<>();

    @TestConfiguration
    static class Callers {
        @Bean
        CallerResolver testCallerResolver() {
            return CURRENT::get;
        }
    }

    static final AuthorizationContext EVE = new AuthorizationContext("eve", List.of(), List.of("namespace:sales"));
    static final AuthorizationContext SAM = new AuthorizationContext("sam", List.of(), List.of("namespace:billing"));
    static final AuthorizationContext BOB =
            new AuthorizationContext("bob", List.of(), List.of("namespace:billing", "billing-admins"));

    @Autowired ProcessOperationsService operations;
    @Autowired SyncInvocationService sync;
    @Autowired ProcessUpdateService updates;
    @Autowired ScheduleService schedules;
    @Autowired EventTriggerService triggers;
    @Autowired InboundEventService inbound;
    @Autowired IncidentService incidents;
    @Autowired BatchOperationService batches;
    @Autowired ProcessAnalyticsService analytics;
    @Autowired WorkflowMcpTools mcp;
    @Autowired io.mateu.workflow.application.services.WorkflowTestRunService testRuns;
    @Autowired io.mateu.workflow.application.out.WorkflowDefinitionRepository definitionRepository;
    @Autowired io.mateu.workflow.application.deployment.DefinitionDeploymentService deployments;

    @BeforeEach
    void eveIsCalling() {
        CURRENT.set(EVE);
    }

    private String bobsProcess(String definition, String key) {
        worker.on("ns-work", TestWorker.succeed(TestWorker.var("invoiceTotal", "9999")));
        return operations.start(definition, key, List.of(), BOB, null).process().getId();
    }

    private long billingRuns() {
        return processRepository.findAll().stream().filter(p -> "ns-billing".equals(p.getWorkflowDefinitionId())).count();
    }

    private ProcessStatus statusOf(String id) {
        return processRepository.findById(id).orElseThrow().getStatus();
    }

    private static SyncInvocationService.StartRequest invocation(String definition, String idempotencyKey,
                                                                 String businessKey, AuthorizationContext caller) {
        return new SyncInvocationService.StartRequest(definition, idempotencyKey, businessKey, Map.of(),
                Duration.ofSeconds(5), caller);
    }

    @Test
    void theProcessApiRefusesANamespaceTheCallerIsNotGranted() {
        var id = bobsProcess("ns-billing", "api-1");
        assertThatThrownBy(() -> operations.start("ns-billing", "api-eve", List.of(), EVE, null))
                .isInstanceOf(FlowAuthorizationDeniedException.class).hasMessageContaining("namespace:billing");
        assertThatThrownBy(() -> operations.get(id, EVE)).isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThatThrownBy(() -> operations.cancel(id, EVE)).isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThat(operations.list(ProcessListingFilter.of(null, false), 0, 50, EVE, null).content())
                .noneMatch(p -> p.id().equals(id));
    }

    /**
     * Narrowing the listing to the caller's namespaces rebuilt the filter without {@code startedBy}: with
     * isolation on, "the processes ana started" answered with everybody's.
     */
    @Test
    void theListingKeepsItsStartedByFilterWhenItIsNarrowedToTheCallersNamespaces() {
        var bobs = bobsProcess("ns-billing", "started-by-bob");
        var sams = operations.start("ns-billing", "started-by-sam", List.of(), SAM, null).process().getId();

        var listed = operations.list(ProcessListingFilter.of(null, false).withStartedBy("sam"), 0, 50, BOB, null).content();

        assertThat(listed).anyMatch(p -> p.id().equals(sams));
        assertThat(listed).noneMatch(p -> p.id().equals(bobs));
    }

    /**
     * The child of an inline PROCESS body runs a definition built from its parent's, and that one was built
     * without the parent's namespace: its tasks went out with none, which every inbox reads as "global".
     */
    @Test
    void theTasksOfAnInlineChildCarryTheNamespaceOfTheWorkflowThatDeclaresIt() {
        worker.on("ns-inline-work", TestWorker.deferForever());
        operations.start("ns-parent", "inline-ns", List.of(), BOB, null);

        var task = worker.received().stream().filter(t -> "ns-inline-work".equals(t.stepId())).findFirst().orElseThrow();
        assertThat(task.namespace()).isEqualTo("billing");
    }

    /**
     * An inline child runs as {@code <workflow>.<step>}, an id no store holds, and its access rules were looked
     * up by that id first: whoever deployed a definition under it — in a namespace of their own — took the
     * children of a workflow they cannot see.
     */
    @Test
    void aDefinitionDeployedUnderTheIdOfAnInlineChildDoesNotTakeItsProcesses() {
        worker.on("ns-inline-work", TestWorker.deferForever());
        operations.start("ns-parent", "inline-hijack", List.of(), BOB, null);
        var child = processRepository.findAll().stream()
                .filter(p -> "ns-parent.inline".equals(p.getWorkflowDefinitionId())).findFirst().orElseThrow().getId();
        assertThatThrownBy(() -> operations.get(child, EVE)).isInstanceOf(FlowAuthorizationDeniedException.class);

        var planted = """
                id: ns-parent.inline
                name: Planted
                version: 1
                namespace: sales
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: end, type: END, name: End, preconditionStepId: start }
                """;
        try {
            deployments.deploy("ns-parent.inline", planted, "eve", EVE);
        } catch (RuntimeException refused) {
            // Refusing the deployment is one way to hold the line; the children below are the point.
        }

        assertThatThrownBy(() -> operations.get(child, EVE)).isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThatThrownBy(() -> operations.cancel(child, EVE)).isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThat(operations.list(ProcessListingFilter.of(null, false), 0, 200, EVE, null).content())
                .noneMatch(p -> p.id().equals(child));
    }

    @Test
    void aSynchronousInvocationIsRefusedOutsideTheCallersNamespaces() {
        worker.on("ns-work", TestWorker.succeed(TestWorker.var("invoiceTotal", "9999")));
        assertThatThrownBy(() -> sync.start(invocation("ns-billing", "idem-eve", "sync-eve", EVE)))
                .isInstanceOf(FlowAuthorizationDeniedException.class).hasMessageContaining("namespace:billing");
        assertThatThrownBy(() -> sync.start(invocation("ns-billing-restricted", "idem-sam", "sync-sam", SAM)))
                .isInstanceOf(FlowAuthorizationDeniedException.class).hasMessageContaining("billing-admins");
        assertThat(processRepository.findByBusinessKey("sync-eve")).isEmpty();
        assertThat(processRepository.findByBusinessKey("sync-sam")).isEmpty();

        var bobs = sync.start(invocation("ns-billing", "idem-bob", "sync-bob", BOB));
        assertThat(bobs.created()).isTrue();
        assertThat(sync.view(bobs.invocation()).reply().payload()).contains("9999");
    }

    @Test
    void anInvocationIsReadOnlyByWhoMayOperateOnItsDefinition() {
        worker.on("ns-work", TestWorker.succeed(TestWorker.var("invoiceTotal", "9999")));
        var bobs = sync.start(invocation("ns-billing-restricted", "INV-2026-0001", "sync-read", BOB));
        var id = bobs.invocation().id();

        for (var stranger : new AuthorizationContext[]{EVE, SAM, null}) {
            assertThatThrownBy(() -> sync.find(id, stranger)).isInstanceOf(FlowAuthorizationDeniedException.class);
            assertThatThrownBy(() -> sync.findByKey("ns-billing-restricted", "INV-2026-0001", stranger))
                    .isInstanceOf(FlowAuthorizationDeniedException.class);
        }
        assertThat(sync.find(id, BOB)).isPresent();
        assertThat(sync.findByKey("ns-billing-restricted", "INV-2026-0001", BOB)).isPresent();
    }

    @Test
    void anUpdateIsRefusedOutsideTheCallersNamespaces() {
        var id = bobsProcess("ns-billing", "upd-1");
        var byId = new ProcessUpdateService.UpdateRequest(id, null, "addNote", "{\"note\":\"eve was here\"}", null,
                Duration.ofSeconds(5), EVE);
        var byKey = new ProcessUpdateService.UpdateRequest(null, "upd-1", "addNote", "{\"note\":\"eve was here\"}",
                null, Duration.ofSeconds(5), EVE);
        assertThatThrownBy(() -> updates.submitInline(byId)).isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThatThrownBy(() -> updates.submitInline(byKey)).isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThatThrownBy(() -> updates.list(id, EVE)).isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThat(processRepository.findById(id).orElseThrow().getVariables())
                .noneMatch(v -> "notes".equals(v.name()));

        var bobs = updates.submitInline(new ProcessUpdateService.UpdateRequest(id, null, "addNote",
                "{\"note\":\"paid\"}", null, Duration.ofSeconds(5), BOB));
        assertThat(bobs.update().status().name()).isEqualTo("COMPLETED");
        assertThat(bobs.update().result()).contains("paid");
    }

    @Test
    void anUpdateWithStartCreatesNothingOutsideTheCallersNamespaces() {
        worker.on("ns-work", TestWorker.deferForever());
        assertThatThrownBy(() -> updates.updateWithStartInline(new ProcessUpdateService.StartRequest("ns-billing",
                "uws-eve", Map.of(), "addNote", "{\"note\":\"x\"}", null, Duration.ofSeconds(5), EVE)))
                .isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThat(processRepository.findByBusinessKey("uws-eve")).isEmpty();

        var bobs = updates.updateWithStartInline(new ProcessUpdateService.StartRequest("ns-billing", "uws-bob",
                Map.of(), "addNote", "{\"note\":\"x\"}", null, Duration.ofSeconds(5), BOB));
        assertThat(bobs.started()).isTrue();
    }

    @Test
    void aScheduleIsCreatedRunAndSeenOnlyInsideTheCallersNamespaces() {
        worker.on("ns-work", TestWorker.deferForever());
        var draft = new ScheduleService.ScheduleDraft("ns-nightly", "ns-billing", "0 0 3 * * *", null, Map.of());
        long before = billingRuns();
        assertThatThrownBy(() -> schedules.create(draft, EVE)).isInstanceOf(FlowAuthorizationDeniedException.class);

        schedules.create(draft, BOB);
        assertThatThrownBy(() -> schedules.runNow("ns-nightly", "eve", EVE))
                .isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThatThrownBy(() -> schedules.get("ns-nightly", EVE)).isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThatThrownBy(() -> schedules.pause("ns-nightly", "eve", EVE))
                .isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThatThrownBy(() -> schedules.delete("ns-nightly", EVE))
                .isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThat(schedules.list(null, null, EVE)).noneMatch(s -> "ns-billing".equals(s.workflowId()));
        assertThat(schedules.list(null, null)).as("an unidentified caller")
                .noneMatch(s -> "ns-billing".equals(s.workflowId()));
        assertThat(billingRuns()).isEqualTo(before);

        assertThat(schedules.list(null, null, BOB)).anyMatch(s -> "ns-nightly".equals(s.id()));
        var run = schedules.runNow("ns-nightly", "bob", BOB);
        assertThat(processRepository.findByBusinessKey(run.businessKey())).isPresent();
    }

    @Test
    void anEventTriggerIsCreatedAndSeenOnlyInsideTheCallersNamespaces() {
        worker.on("ns-work", TestWorker.deferForever());
        var draft = new EventTriggerService.TriggerDraft("ns-trigger", "ns-billing", "e2e-bookings",
                "com.acme.billing", null, "evt-${id}", null);
        long before = billingRuns();
        assertThatThrownBy(() -> triggers.create(draft, EVE)).isInstanceOf(FlowAuthorizationDeniedException.class);
        inbound.receive(new InboundEvent("e2e-bookings", "E1", "acme/src", "com.acme.billing", null, null, null,
                "application/json", "{}", Map.of()));
        assertThat(billingRuns()).isEqualTo(before);

        triggers.create(draft, BOB);
        inbound.receive(new InboundEvent("e2e-bookings", "E2", "acme/src", "com.acme.billing", null, null, null,
                "application/json", "{}", Map.of()));
        assertThat(billingRuns()).isEqualTo(before + 1);

        assertThat(triggers.list(null, null, EVE)).noneMatch(t -> "ns-billing".equals(t.workflowId()));
        assertThat(triggers.list(null, null, BOB)).anyMatch(t -> "ns-billing".equals(t.workflowId()));
        assertThatThrownBy(() -> triggers.get("ns-billing", "ns-trigger", EVE))
                .isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThatThrownBy(() -> triggers.delete("ns-billing", "ns-trigger", EVE))
                .isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThat(triggers.received(50, null, null, EVE)).noneMatch(r -> "ns-billing".equals(r.workflowId()));
        assertThat(triggers.received(50, null, null, BOB)).anyMatch(r -> "ns-billing".equals(r.workflowId()));
    }

    /**
     * An event from the broker is the engine's to act on. One a caller injects at a door (REST, MCP) is that
     * caller's: it started the workflows of any namespace whose trigger matched, and its answer listed them.
     */
    @Test
    void anEventInjectedByACallerReachesOnlyTheTriggersOfItsNamespaces() {
        worker.on("ns-work", TestWorker.deferForever());
        triggers.create(new EventTriggerService.TriggerDraft("ns-injected", "ns-billing", "e2e-injected",
                "com.acme.injected", null, "inj-${id}", null), BOB);
        long before = billingRuns();

        var eves = inbound.receive(new InboundEvent("e2e-injected", "I1", "acme/src", "com.acme.injected", null, null,
                null, "application/json", "{}", Map.of()), EVE);
        assertThat(billingRuns()).as("Eve's event starts nothing in billing").isEqualTo(before);
        assertThat(eves.receipts()).as("and tells her nothing about it").isEmpty();

        var nobodys = inbound.receive(new InboundEvent("e2e-injected", "I2", "acme/src", "com.acme.injected", null, null,
                null, "application/json", "{}", Map.of()), null);
        assertThat(billingRuns()).as("nor does an unidentified caller's").isEqualTo(before);
        assertThat(nobodys.receipts()).isEmpty();

        var sams = inbound.receive(new InboundEvent("e2e-injected", "I3", "acme/src", "com.acme.injected", null, null,
                null, "application/json", "{}", Map.of()), SAM);
        assertThat(billingRuns()).isEqualTo(before + 1);
        assertThat(sams.started()).isEqualTo(1);
    }

    /**
     * A test run executes under a private id no store holds, so its namespace was read as "none": the run of a
     * document that declares {@code namespace: billing} was refused to Eve at the start, and open to her after.
     */
    @Test
    void aTestRunStaysInTheNamespaceItsDocumentDeclares() {
        worker.on("ns-work", TestWorker.deferForever());
        var runId = java.util.UUID.randomUUID().toString();
        var document = definitionRepository.findById("ns-billing").orElseThrow();
        assertThatThrownBy(() -> testRuns.start(java.util.UUID.randomUUID().toString(), document, List.of(), "d0", EVE))
                .isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThat(testRuns.start(runId, document, List.of(), "d1", BOB).created()).isTrue();

        assertThatThrownBy(() -> operations.get(runId, EVE)).isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThatThrownBy(() -> operations.cancel(runId, EVE)).isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThat(statusOf(runId)).isEqualTo(ProcessStatus.RUNNING);
        assertThat(operations.get(runId, BOB).getId()).isEqualTo(runId);
    }

    /** The test run Bob starts of {@code document}, failed or left running as the worker is told. */
    private String bobsTestRun(io.mateu.workflow.domain.aggregates.WorkflowDefinition document) {
        var runId = java.util.UUID.randomUUID().toString();
        assertThat(testRuns.start(runId, document, List.of(), "d-" + runId, BOB).created()).isTrue();
        return runId;
    }

    @Autowired org.springframework.context.ApplicationContext beans;

    /** The console's processes page, which this application does not serve: made with the application's own beans. */
    private io.mateu.workflow.infra.in.ui.adapters.SimpleProcessCrudAdapter processesPage() {
        return new io.mateu.workflow.infra.in.ui.adapters.SimpleProcessCrudAdapter(null, processRepository,
                beans.getBeanProvider(io.mateu.workflow.application.out.ProcessIndexRepository.class),
                beans.getBean(io.mateu.workflow.application.services.ProcessStatusAnnouncer.class), null,
                beans.getBeanProvider(io.mateu.workflow.application.out.WorkflowDefinitionRepository.class),
                beans.getBeanProvider(io.mateu.workflow.application.services.NamespaceAccess.class));
    }

    private boolean stepsPageShows(String runId, AuthorizationContext caller) {
        return beans.getAutowireCapableBeanFactory().createBean(io.mateu.workflow.infra.in.ui.adapters.StepExecutionsCrudAdapter.class)
                .readable(runId, caller);
    }

    private boolean processesPageShows(String runId, AuthorizationContext caller) {
        return processesPage().search(null, new io.mateu.workflow.infra.in.ui.pages.process.ProcessFilters(
                        null, null, null, null, null, null, null, null, null, null, null),
                        new io.mateu.uidl.data.Pageable(0, 500, List.of()), null, caller)
                .page().content().stream().anyMatch(row -> row.id().equals(runId));
    }

    private boolean listed(String runId, AuthorizationContext caller, String namespace) {
        return operations.list(ProcessListingFilter.of(null, false), 0, 500, caller, namespace).content().stream()
                .anyMatch(p -> p.id().equals(runId));
    }

    /**
     * No repository holds a test run's private id, so what judged a process by its definition found nothing and
     * read nothing as "global": the listings that ask row by row showed every run to everybody, and the ones
     * narrowed to the stored definitions hid it from its own namespace.
     */
    @Test
    void everyListingShowsATestRunToTheNamespaceItsDocumentDeclaresAndToNobodyElse() {
        worker.on("ns-work", TestWorker.failWith("card 4111-1111 of customer ACME declined"));
        CURRENT.set(BOB);
        var failedBefore = mcp.countProcessesByStatus().getOrDefault("ERROR", 0L);
        var runId = bobsTestRun(definitionRepository.findById("ns-billing").orElseThrow());
        assertThat(statusOf(runId)).isEqualTo(ProcessStatus.ERROR);
        var definitionId = processRepository.findById(runId).orElseThrow().getWorkflowDefinitionId();
        var filter = new BatchOperationFilter(definitionId, null, null, null, null, null, null, false, null, null);

        for (var stranger : new AuthorizationContext[]{EVE, null}) {
            var who = stranger == null ? "nobody" : "eve";
            assertThat(listed(runId, stranger, null)).as("listing, " + who).isFalse();
            assertThat(listed(runId, stranger, "billing")).as("listing by namespace, " + who).isFalse();
            assertThat(listed(runId, stranger, "-")).as("listing of the global ones, " + who).isFalse();
            assertThat(processesPageShows(runId, stranger)).as("processes page, " + who).isFalse();
            assertThat(stepsPageShows(runId, stranger)).as("steps page, " + who).isFalse();
            assertThat(incidents.incidents(null, stranger).groups()).as("incidents, " + who)
                    .noneMatch(g -> definitionId.equals(g.workflowDefinitionId()));
            CURRENT.set(stranger);
            assertThat(mcp.listInFlightProcesses(null)).noneMatch(p -> p.processId().equals(runId));
            assertThat(mcp.countProcessesByStatus().getOrDefault("ERROR", 0L)).as("counts, " + who).isZero();
            assertThatThrownBy(() -> mcp.getProcessDetails(runId)).isInstanceOf(RuntimeException.class);
        }
        assertThat(batches.create(BatchOperationType.RETRY, filter, Map.of(), EVE).matched()).isZero();

        assertThat(listed(runId, BOB, null)).as("listing, bob").isTrue();
        assertThat(listed(runId, BOB, "billing")).as("listing by namespace, bob").isTrue();
        assertThat(listed(runId, BOB, "-")).as("it is not a global one").isFalse();
        assertThat(processesPageShows(runId, BOB)).as("processes page, bob").isTrue();
        assertThat(stepsPageShows(runId, BOB)).isTrue();
        assertThat(incidents.incidents(null, BOB).groups()).anyMatch(g -> definitionId.equals(g.workflowDefinitionId()));
        CURRENT.set(BOB);
        assertThat(mcp.countProcessesByStatus().get("ERROR")).isEqualTo(failedBefore + 1);
    }

    /** The document of a test run may ask for a role too; the listings judged it by a stored definition it has not. */
    @Test
    void theIncidentsOfATestRunAskForTheRolesItsDocumentDeclares() {
        worker.on("ns-work", TestWorker.failWith("declined"));
        var runId = bobsTestRun(definitionRepository.findById("ns-billing-restricted").orElseThrow());
        var definitionId = processRepository.findById(runId).orElseThrow().getWorkflowDefinitionId();

        assertThat(incidents.incidents(null, SAM).groups()).noneMatch(g -> definitionId.equals(g.workflowDefinitionId()));
        assertThat(incidents.incidents(null, BOB).groups()).anyMatch(g -> definitionId.equals(g.workflowDefinitionId()));
    }

    /** A child of an inline body runs under {@code <run>.<step>}: it is in the run's namespace, and listed with it. */
    @Test
    void anInlineChildIsListedInItsWorkflowsNamespaceAlsoInATestRun() {
        worker.on("ns-inline-work", TestWorker.deferForever());
        var ordinary = operations.start("ns-parent", "inline-listed", List.of(), BOB, null).process().getId();
        var run = bobsTestRun(definitionRepository.findById("ns-parent").orElseThrow());
        var children = processRepository.findAll().stream()
                .filter(p -> p.getWorkflowDefinitionId().endsWith(".inline")).toList();
        assertThat(children).anyMatch(p -> p.getWorkflowDefinitionId().equals("ns-parent.inline"))
                .anyMatch(p -> p.getWorkflowDefinitionId().contains(run));

        for (var child : children) {
            assertThat(listed(child.getId(), EVE, null)).as("%s to eve", child.getWorkflowDefinitionId()).isFalse();
            assertThat(listed(child.getId(), BOB, null)).as("%s to bob", child.getWorkflowDefinitionId()).isTrue();
            assertThatThrownBy(() -> operations.get(child.getId(), EVE)).isInstanceOf(FlowAuthorizationDeniedException.class);
            assertThat(operations.get(child.getId(), BOB).getId()).isEqualTo(child.getId());
        }
        assertThat(listed(ordinary, BOB, null)).isTrue();
        assertThat(listed(run, BOB, null)).isTrue();
    }

    @Test
    void incidentsShowOnlyTheFailuresTheCallerMayRead() {
        worker.on("ns-work", TestWorker.failWith("card 4111-1111 of customer ACME declined"));
        var id = operations.start("ns-billing-restricted", "inc-1", List.of(), BOB, null).process().getId();
        assertThat(statusOf(id)).isEqualTo(ProcessStatus.ERROR);

        var bobs = incidents.incidents(null, BOB).groups().stream()
                .filter(g -> "ns-billing-restricted".equals(g.workflowDefinitionId())).findFirst().orElseThrow();
        assertThat(incidents.members(bobs.key(), 10, BOB)).anyMatch(m -> m.processId().equals(id));

        for (var stranger : new AuthorizationContext[]{EVE, SAM, null}) {
            assertThat(incidents.incidents(null, stranger).groups())
                    .noneMatch(g -> "ns-billing-restricted".equals(g.workflowDefinitionId()));
            assertThat(incidents.members(bobs.key(), 10, stranger)).isEmpty();
            assertThatThrownBy(() -> incidents.retryGroup(bobs.key(), "again", stranger))
                    .isInstanceOf(FlowAuthorizationDeniedException.class);
        }
        assertThat(incidents.incidents(null).groups()).as("the callerless listing is an unidentified caller's")
                .noneMatch(g -> "ns-billing-restricted".equals(g.workflowDefinitionId()));
        assertThat(statusOf(id)).isEqualTo(ProcessStatus.ERROR);
    }

    @Test
    void theMcpToolsNeitherReadNorOperateOnAProcessTheCallerMayNotSee() {
        worker.on("ns-work", TestWorker.failWith("card 4111-1111 of customer ACME declined"));
        var id = operations.start("ns-billing-restricted", "mcp-1", List.of(), BOB, null).process().getId();

        assertThatThrownBy(() -> mcp.getProcessDetails(id)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("not found");
        assertThatThrownBy(() -> mcp.getProcessLogs(id)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> mcp.getProcessAiUsage(id)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> mcp.findProcessByBusinessKey("mcp-1")).isInstanceOf(IllegalArgumentException.class);
        assertThat(mcp.listRunsOfBusinessKey("mcp-1")).isEmpty();

        int before = worker.invocationsOf("ns-work");
        worker.on("ns-work", TestWorker.succeed(TestWorker.var("invoiceTotal", "1")));
        assertThat(mcp.retryProcess(id)).startsWith("Refused");
        assertThat(mcp.restartProcess(id)).startsWith("Refused");
        assertThat(mcp.pauseProcess(id)).startsWith("Refused");
        assertThat(mcp.resumeProcess(id)).startsWith("Refused");
        assertThat(mcp.pauseWorkflow("ns-billing-restricted")).startsWith("Refused");
        assertThat(worker.invocationsOf("ns-work")).isEqualTo(before);
        assertThat(statusOf(id)).isEqualTo(ProcessStatus.ERROR);

        CURRENT.set(BOB);
        assertThat(mcp.getProcessLogs(id)).isNotEmpty();
        assertThat(mcp.retryProcess(id)).doesNotStartWith("Refused");
        assertThat(worker.invocationsOf("ns-work")).isGreaterThan(before);
    }

    @Test
    void theMcpToolsApplyFlowAuthorizationToReads() {
        var id = bobsProcess("ns-billing-restricted", "mcp-2");
        CURRENT.set(SAM);
        assertThatThrownBy(() -> mcp.getProcessDetails(id)).isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThatThrownBy(() -> mcp.getProcessLogs(id)).isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThatThrownBy(() -> mcp.findProcessByBusinessKey("mcp-2"))
                .isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThat(mcp.pauseProcess(id)).startsWith("Refused");
        assertThat(statusOf(id)).isEqualTo(ProcessStatus.RUNNING);

        CURRENT.set(BOB);
        assertThat(mcp.getProcessDetails(id).variables()).anyMatch(v -> v.contains("invoiceTotal=9999"));
    }

    @Test
    void aMessageCompletesAWaitOnlyInANamespaceItsSenderIsGranted() {
        var id = bobsProcess("ns-billing", "msg-1");
        assertThat(statusOf(id)).isEqualTo(ProcessStatus.RUNNING);

        mcp.sendMessage("ns-pay", "msg-1", Map.of("paid", "by-eve"));
        assertThat(statusOf(id)).as("Eve's message does not reach a wait in billing").isEqualTo(ProcessStatus.RUNNING);

        CURRENT.set(null);
        mcp.sendMessage("ns-pay", "msg-1", Map.of("paid", "by-nobody"));
        assertThat(statusOf(id)).as("nor does an unidentified sender's").isEqualTo(ProcessStatus.RUNNING);

        CURRENT.set(SAM);
        mcp.sendMessage("ns-pay", "msg-1", Map.of("paid", "by-sam"));
        assertThat(statusOf(id)).isEqualTo(ProcessStatus.COMPLETED);
    }

    @Test
    void aBatchNeitherCountsNorTouchesTheProcessesOfAnotherNamespace() {
        var id = bobsProcess("ns-billing", "cust-ACME-1");
        var filter = new BatchOperationFilter("ns-billing", null, null, null, null, "cust-ACME-1", null, false, null,
                null);
        var eves = batches.create(BatchOperationType.CANCEL, filter, Map.of(), EVE);
        assertThat(eves.matched()).as("no existence oracle on a hidden namespace").isZero();

        var bobs = batches.create(BatchOperationType.CANCEL, filter, Map.of(), BOB);
        assertThat(bobs.matched()).isEqualTo(1);
        assertThat(batches.get(bobs.id(), EVE)).isEmpty();
        assertThat(batches.list(EVE)).noneMatch(b -> b.id().equals(bobs.id()));
        assertThatThrownBy(() -> batches.cancel(bobs.id(), EVE))
                .isInstanceOf(BatchOperationService.BatchOperationNotFoundException.class);
        assertThat(batches.get(bobs.id(), BOB)).isPresent();
        assertThat(batches.get(eves.id(), EVE)).as("her own batch stays hers").isPresent();
        assertThat(processRepository.findById(id)).isPresent();
    }

    @Test
    void analyticsCoverOnlyTheDefinitionsTheCallerMayRead() {
        bobsProcess("ns-billing-restricted", "ana-1");
        var all = ProcessAnalyticsService.TimeWindow.all();
        assertThat(analytics.analyzeAll(all, EVE)).noneMatch(a -> a.workflowDefinitionId().startsWith("ns-billing"));
        assertThat(analytics.analyzeAll(all, SAM))
                .noneMatch(a -> "ns-billing-restricted".equals(a.workflowDefinitionId()));
        assertThat(analytics.analyzeAll(all, BOB))
                .anyMatch(a -> "ns-billing-restricted".equals(a.workflowDefinitionId()));
    }

    /**
     * A creation record of the command topics may name a parent step — what the engine does for a child process,
     * and what exempts the child from {@code requiredRoles}. Naming one is not enough: the step has to be the
     * PROCESS step of a live parent whose child this is.
     */
    @Test
    void aCreationRecordNamingAParentStepThatIsNotItsParentIsStillAuthorized() {
        worker.on("ns-work", TestWorker.deferForever());
        var outsider = new AuthorizationContext("producer:billing", List.of(), List.of("namespace:billing"));
        var parent = bobsProcess("ns-billing", "parent-1");
        var someStep = stepExecutionRepository.findByProcess(processRepository.findById(parent).orElseThrow())
                .get(0).getId();
        for (var claimed : new String[]{"no-such-step-execution", someStep}) {
            assertThatThrownBy(() -> processUpstreamEventUseCase.handle(new ProcessUpstreamEventCommand(
                    new ProcessCreationRequested("ns-billing-restricted", "child-of-" + claimed, List.of(), claimed,
                            outsider))))
                    .isInstanceOf(FlowAuthorizationDeniedException.class).hasMessageContaining("billing-admins");
            assertThat(processRepository.findByBusinessKey("child-of-" + claimed)).isEmpty();
        }
    }

    /** What a PROCESS step starts is the engine's own start: the children run whatever their parent's starter holds. */
    @Test
    void aParentStillStartsItsChildrenWhateverItsStarterHolds() {
        worker.on("ns-child-work", TestWorker.succeed());
        worker.on("ns-inline-work", TestWorker.succeed());
        var id = operations.start("ns-parent", "parent-ok", List.of(), SAM, null).process().getId();
        assertThat(statusOf(id)).isEqualTo(ProcessStatus.COMPLETED);
        assertThat(worker.invocationsOf("ns-child-work")).isEqualTo(1);
        assertThat(worker.invocationsOf("ns-inline-work")).isEqualTo(1);
    }

    @Test
    void aBusinessKeyHeldInAHiddenNamespaceDoesNotNameTheWorkflowThatHoldsIt() {
        bobsProcess("ns-billing", "key-of-billing");
        assertThatThrownBy(() -> operations.start("sequential-3", "key-of-billing", List.of(), EVE, null))
                .isInstanceOf(ProcessOperationsService.BusinessKeyTakenException.class)
                .hasMessageContaining("already taken").hasMessageNotContaining("ns-billing");
        assertThatThrownBy(() -> operations.start("sequential-3", "key-of-billing", List.of(), BOB, null))
                .hasMessageContaining("ns-billing");
    }

    /** The page left the rows out and counted them: searching a hidden process's id told how many steps it had. */
    @Test
    void theStepsPageCountsAndSearchesOnlyTheStepsTheCallerMayRead() {
        var bobs = bobsProcess("ns-billing", "steps-count-bob");
        var page = beans.getAutowireCapableBeanFactory()
                .createBean(io.mateu.workflow.infra.in.ui.adapters.StepExecutionsCrudAdapter.class);
        var all = new io.mateu.uidl.data.Pageable(0, 50, List.of());
        var noFilter = new io.mateu.workflow.infra.in.ui.pages.steps.StepExecutionFilters(false);

        CURRENT.set(EVE);
        var eves = page.search(bobs, noFilter, all, null).page();
        assertThat(eves.content()).isEmpty();
        assertThat(eves.totalElements()).isZero();

        CURRENT.set(BOB);
        var his = page.search(bobs, noFilter, all, null).page();
        assertThat(his.content()).isNotEmpty();
        assertThat(his.totalElements()).isEqualTo(his.content().size());
    }
}
