package io.mateu.workflow.e2e;

import io.mateu.workflow.application.services.IncidentService;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.services.ScheduleService;
import io.mateu.workflow.application.sync.SyncInvocationService;
import io.mateu.workflow.application.updates.ProcessUpdateService;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.application.services.CommandDispatcher;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * {@link NamespaceIsolationE2eTest} on JPA, where the definition's namespace and requirements are read from the
 * stored row and commands travel the outbox: the doors beside the process API (synchronous invocations, updates,
 * schedules, incidents, messages) refuse a caller outside the namespace there too.
 */
@TestPropertySource(properties = {
        "workflow.security.namespaces.enabled=true", "workflow.test-runs.enabled=true",
        "workflow.test-runs.required-roles=billing-admins",
        "workflow.security.flow-authorization.enabled=true",
})
@org.springframework.context.annotation.Import(NamespaceIsolationJpaE2eTest.Callers.class)
class NamespaceIsolationJpaE2eTest extends AbstractJpaE2eTest {

    static final java.util.concurrent.atomic.AtomicReference<AuthorizationContext> CURRENT =
            new java.util.concurrent.atomic.AtomicReference<>();

    @org.springframework.boot.test.context.TestConfiguration
    static class Callers {
        @org.springframework.context.annotation.Bean
        io.mateu.workflow.security.CallerResolver testCallerResolver() {
            return CURRENT::get;
        }
    }

    static final AuthorizationContext EVE = new AuthorizationContext("eve", List.of(), List.of("namespace:sales"));
    static final AuthorizationContext BOB =
            new AuthorizationContext("bob", List.of(), List.of("namespace:billing", "billing-admins"));

    @Autowired ProcessOperationsService operations;
    @Autowired SyncInvocationService sync;
    @Autowired ProcessUpdateService updates;
    @Autowired ScheduleService schedules;
    @Autowired IncidentService incidents;
    @Autowired CommandDispatcher commands;

    @Test
    void synchronousInvocationsUpdatesAndSchedulesRefuseACallerOutsideTheNamespace() {
        worker.on("ns-work", TestWorker.succeed(TestWorker.var("invoiceTotal", "9999")));
        assertThatThrownBy(() -> sync.start(new SyncInvocationService.StartRequest("ns-billing", "idem-eve",
                "jns-eve", Map.of(), Duration.ofSeconds(5), EVE)))
                .isInstanceOf(FlowAuthorizationDeniedException.class).hasMessageContaining("namespace:billing");
        assertThat(processOpt("jns-eve")).isEmpty();

        var bobs = sync.start(new SyncInvocationService.StartRequest("ns-billing-restricted", "idem-bob", "jns-bob",
                Map.of(), Duration.ofSeconds(10), BOB));
        assertThatThrownBy(() -> sync.find(bobs.invocation().id(), EVE))
                .isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThatThrownBy(() -> sync.findByKey("ns-billing-restricted", "idem-bob", null))
                .isInstanceOf(FlowAuthorizationDeniedException.class);
        assertThat(sync.find(bobs.invocation().id(), BOB)).isPresent();

        var id = process("jns-bob").getId();
        assertThatThrownBy(() -> updates.submitInline(new ProcessUpdateService.UpdateRequest(id, null, "addNote",
                "{\"note\":\"eve was here\"}", null, Duration.ofSeconds(5), EVE)))
                .isInstanceOf(FlowAuthorizationDeniedException.class);

        var draft = new ScheduleService.ScheduleDraft("jns-nightly", "ns-billing", "0 0 3 * * *", null, Map.of());
        assertThatThrownBy(() -> schedules.create(draft, EVE)).isInstanceOf(FlowAuthorizationDeniedException.class);
        schedules.create(draft, BOB);
        assertThat(schedules.list(null, null, EVE)).noneMatch(s -> "jns-nightly".equals(s.id()));
        assertThat(schedules.list(null, null, BOB)).anyMatch(s -> "jns-nightly".equals(s.id()));
    }

    @Test
    void incidentsHideTheFailuresOfANamespaceTheCallerIsNotGranted() {
        worker.on("ns-work", TestWorker.failWith("card 4111-1111 of customer ACME declined"));
        operations.start("ns-billing-restricted", "jns-inc", List.of(), BOB, null);
        awaitStatus("jns-inc", ProcessStatus.ERROR);

        assertThat(incidents.incidents(null, BOB).groups())
                .anyMatch(g -> "ns-billing-restricted".equals(g.workflowDefinitionId()));
        assertThat(incidents.incidents(null, EVE).groups())
                .noneMatch(g -> "ns-billing-restricted".equals(g.workflowDefinitionId()));
        assertThat(incidents.incidents(null).groups())
                .noneMatch(g -> "ns-billing-restricted".equals(g.workflowDefinitionId()));
    }

    /** The sender a door stamps on a message survives the outbox, and decides which waits it may complete. */
    @Test
    void aMessageCompletesAWaitOnlyInANamespaceItsSenderIsGranted() throws Exception {
        worker.on("ns-work", TestWorker.succeed(TestWorker.var("invoiceTotal", "9999")));
        operations.start("ns-billing", "jns-msg", List.of(), BOB, null);
        await().atMost(TIMEOUT).until(() -> stepExecutionRepository.findByProcess(process("jns-msg")).stream()
                .anyMatch(step -> "ns-wait".equals(step.getStepId())));

        commands.dispatch(new MessageReceived("ns-pay", "jns-msg", List.of(new io.mateu.workflow.dtos.Variable("paid", "by-eve"))).withSender(EVE));
        Thread.sleep(1500);
        assertThat(process("jns-msg").getStatus()).isEqualTo(ProcessStatus.RUNNING);

        commands.dispatch(new MessageReceived("ns-pay", "jns-msg", List.of(new io.mateu.workflow.dtos.Variable("paid", "by-bob"))).withSender(BOB));
        awaitStatus("jns-msg", ProcessStatus.COMPLETED);
    }

    @org.springframework.beans.factory.annotation.Autowired io.mateu.workflow.application.services.WorkflowTestRunService testRuns;
    @org.springframework.beans.factory.annotation.Autowired io.mateu.workflow.application.out.WorkflowDefinitionRepository definitionRepository;

    /** The stores find the test runs' processes with a query of their own; the default reads them all. */
    @Test
    void aTestRunIsListedInTheNamespaceItsDocumentDeclaresAndNowhereElse() {
        worker.on("ns-work", TestWorker.failWith("card 4111-1111 of customer ACME declined"));
        var runId = java.util.UUID.randomUUID().toString();
        testRuns.start(runId, definitionRepository.findById("ns-billing").orElseThrow(), List.of(), "d-" + runId, BOB);
        await().atMost(TIMEOUT).until(() -> operations.get(runId, BOB).getStatus() == ProcessStatus.ERROR);
        var definitionId = operations.get(runId, BOB).getWorkflowDefinitionId();
        var all = io.mateu.workflow.application.out.ProcessListingFilter.of(null, false);

        assertThat(operations.list(all, 0, 500, EVE, null).content()).noneMatch(p -> p.id().equals(runId));
        assertThat(operations.list(all, 0, 500, BOB, null).content()).anyMatch(p -> p.id().equals(runId));
        assertThat(incidents.incidents(null, EVE).groups()).noneMatch(g -> definitionId.equals(g.workflowDefinitionId()));
        assertThat(incidents.incidents(null, BOB).groups()).anyMatch(g -> definitionId.equals(g.workflowDefinitionId()));
    }

    @Autowired org.springframework.context.ApplicationContext beans;

    /** In the query on JPA: the total and the search count only the steps of processes the caller may read. */
    @Test
    void theStepsPageCountsAndSearchesOnlyTheStepsTheCallerMayRead() {
        var bobs = operations.start("ns-billing-restricted", "jns-steps", List.of(), BOB, null).process().getId();
        var page = beans.getAutowireCapableBeanFactory()
                .createBean(io.mateu.workflow.infra.in.ui.adapters.StepExecutionsCrudAdapter.class);
        var all = new io.mateu.uidl.data.Pageable(0, 50, List.of());
        var noFilter = new io.mateu.workflow.infra.in.ui.pages.steps.StepExecutionFilters(false);
        // In the namespace, without the role the workflow requires.
        var sam = new AuthorizationContext("sam", List.of(), List.of("namespace:billing"));
        try {
            CURRENT.set(BOB);
            await().untilAsserted(() -> {
                CURRENT.set(BOB);
                var his = page.search(bobs, noFilter, all, null).page();
                assertThat(his.content()).isNotEmpty();
                assertThat(his.totalElements()).isEqualTo(his.content().size());
            });
            for (var other : List.of(EVE, sam)) {
                CURRENT.set(other);
                var theirs = page.search(bobs, noFilter, all, null).page();
                assertThat(theirs.content()).as(other.subject()).isEmpty();
                assertThat(theirs.totalElements()).as(other.subject()).isZero();
            }
        } finally {
            CURRENT.set(null);
        }
    }
}
