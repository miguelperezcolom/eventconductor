package io.mateu.workflow.infra.in.ui.pages.process;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.services.CommandDispatcher;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.LogMessage;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.dtos.events.integration.RestartProcessRequested;
import io.mateu.workflow.dtos.events.integration.RetryProcessRequested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SimpleProcessViewModelTest {

    private final ObjectMapper mapper = new ObjectMapper();

    /** Only the workflow-definition repository is exercised by buildDiagram; the rest go unused. */
    private SimpleProcessViewModel view(WorkflowDefinitionRepository defs) {
        return new SimpleProcessViewModel(null, null, null, defs, null, null, null, null, null, null);
    }

    private StepExecution se(String stepId, StepExecutionStatus status) {
        var se = mock(StepExecution.class);
        when(se.getStepId()).thenReturn(stepId);
        when(se.getStatus()).thenReturn(status);
        return se;
    }

    private WorkflowDefinition emptyDefinition() {
        return new WorkflowDefinition("wd-1", "P", 1, null,  false, 0, false, null, 0, List.of());
    }

    @Test
    void buildsOverlayWithStatePerStepAndActiveOnRunning() throws Exception {
        var defs = mock(WorkflowDefinitionRepository.class);
        when(defs.findById("wd-1")).thenReturn(Optional.of(emptyDefinition()));
        var process = mock(Process.class);
        when(process.getWorkflowDefinitionId()).thenReturn("wd-1");

        var view = view(defs);
        var element = view.buildDiagram(process, List.of(
                se("start", StepExecutionStatus.COMPLETED),
                se("charge", StepExecutionStatus.RUNNING),
                se("ship", StepExecutionStatus.PENDING)), List.of());

        assertThat(element).isNotNull();
        assertThat(element.name()).isEqualTo("eventconductor-workflow-graph");
        assertThat(element.attributes().get("readonly")).isEqualTo("true");
        JsonNode overlay = mapper.readTree(view.processGraphOverlay);
        assertThat(overlay.get("start").get("state").asText()).isEqualTo("COMPLETED");
        assertThat(overlay.get("start").has("active")).isFalse();
        assertThat(overlay.get("charge").get("state").asText()).isEqualTo("RUNNING");
        assertThat(overlay.get("charge").get("active").asBoolean()).isTrue();
        assertThat(overlay.get("ship").get("state").asText()).isEqualTo("PENDING");
    }

    @Test
    void collapsesRetriesKeepingTheMostTellingStatus() throws Exception {
        var defs = mock(WorkflowDefinitionRepository.class);
        when(defs.findById("wd-1")).thenReturn(Optional.of(emptyDefinition()));
        var process = mock(Process.class);
        when(process.getWorkflowDefinitionId()).thenReturn("wd-1");

        var view = view(defs);
        var element = view.buildDiagram(process, List.of(
                se("charge", StepExecutionStatus.COMPLETED),
                se("charge", StepExecutionStatus.RUNNING)), List.of()); // a retry is still running

        JsonNode overlay = mapper.readTree(view.processGraphOverlay);
        assertThat(overlay.get("charge").get("state").asText()).isEqualTo("RUNNING");
    }

    /**
     * A definition can be edited after a process started, and that process keeps running the
     * version it started with — so the diagram must be drawn from the copy frozen into it, never
     * from whatever the engine holds under that id now.
     */
    @Test
    void drawsTheDefinitionFrozenIntoTheProcessAndNotTheEditedOne() throws Exception {
        var defs = mock(WorkflowDefinitionRepository.class);
        var process = mock(Process.class);
        when(process.getWorkflowDefinitionJson()).thenReturn(io.mateu.core.infra.JsonSerializer.toJson(
                new WorkflowDefinition("wd-1", "As it ran", 1, null, false, 0, false, null, 0, List.of())));

        var view = view(defs);
        var element = view.buildDiagram(process, List.of(se("charge", StepExecutionStatus.COMPLETED)), List.of());

        assertThat(element).isNotNull();
        JsonNode graph = mapper.readTree(view.processGraph);
        assertThat(graph.get("name").asText()).isEqualTo("As it ran");
        assertThat(graph.get("version").asInt()).isEqualTo(1);
        // The live definition is not even consulted: the snapshot is the process's own truth.
        verifyNoInteractions(defs);
    }

    /** And it survives the definition being deleted, which used to erase the diagram outright. */
    @Test
    void stillDrawsWhenTheDefinitionIsGoneFromTheEngine() {
        var defs = mock(WorkflowDefinitionRepository.class);
        var process = mock(Process.class);
        when(process.getWorkflowDefinitionJson()).thenReturn(
                io.mateu.core.infra.JsonSerializer.toJson(emptyDefinition()));

        assertThat(view(defs).buildDiagram(process, List.of(), List.of())).isNotNull();
    }

    /** Processes stored before the snapshot existed still have the stored definition to fall back on. */
    @Test
    void fallsBackToTheStoredDefinitionWhenTheProcessCarriesNoSnapshot() throws Exception {
        var defs = mock(WorkflowDefinitionRepository.class);
        when(defs.findById("wd-1")).thenReturn(Optional.of(emptyDefinition()));
        var process = mock(Process.class);
        when(process.getWorkflowDefinitionId()).thenReturn("wd-1");
        when(process.getWorkflowDefinitionJson()).thenReturn("   ");

        var view = view(defs);
        assertThat(view.buildDiagram(process, List.of(), List.of())).isNotNull();
        assertThat(mapper.readTree(view.processGraph).get("id").asText()).isEqualTo("wd-1");
    }

    @Test
    void returnsNullWhenTheDefinitionIsMissing() {
        var defs = mock(WorkflowDefinitionRepository.class);
        when(defs.findById("wd-1")).thenReturn(Optional.empty());
        var process = mock(Process.class);
        when(process.getWorkflowDefinitionId()).thenReturn("wd-1");

        assertThat(view(defs).buildDiagram(process, List.of(), List.of())).isNull();
    }

    @Test
    void mapsEveryExecutionStatusToAnOverlayToken() {
        assertThat(SimpleProcessViewModel.overlayState(StepExecutionStatus.RUNNING)).isEqualTo("RUNNING");
        assertThat(SimpleProcessViewModel.overlayState(StepExecutionStatus.COMPLETED)).isEqualTo("COMPLETED");
        assertThat(SimpleProcessViewModel.overlayState(StepExecutionStatus.ERROR)).isEqualTo("ERROR");
        assertThat(SimpleProcessViewModel.overlayState(StepExecutionStatus.TIMEOUT)).isEqualTo("TIMEOUT");
        assertThat(SimpleProcessViewModel.overlayState(StepExecutionStatus.CANCELLED)).isEqualTo("CANCELLED");
        assertThat(SimpleProcessViewModel.overlayState(StepExecutionStatus.CREATED)).isEqualTo("PENDING");
        assertThat(SimpleProcessViewModel.overlayState(StepExecutionStatus.PENDING)).isEqualTo("PENDING");
    }

    @Test
    void overlayEntryConsolidatesTheReasonForAMessageWait() {
        var se = mock(StepExecution.class);
        when(se.getStatus()).thenReturn(StepExecutionStatus.PENDING);
        when(se.getAwaitingMessageName()).thenReturn("PaymentConfirmed");
        when(se.getAwaitingCorrelationKey()).thenReturn("order-42");

        var entry = SimpleProcessViewModel.overlayEntry(se, null);

        assertThat(entry.get("state")).isEqualTo("PENDING");
        assertThat(entry.get("reason"))
                .isEqualTo("Waiting for message 'PaymentConfirmed' with key 'order-42'");
        assertThat(entry.get("awaitingMessage")).isEqualTo("PaymentConfirmed");
        assertThat(entry.get("correlationKey")).isEqualTo("order-42");
    }

    @Test
    void theDiagramShowsAStepsSensitiveVariablesMasked() {
        var se = mock(StepExecution.class);
        when(se.getStatus()).thenReturn(StepExecutionStatus.COMPLETED);
        when(se.getVariables()).thenReturn(java.util.List.of(
                new io.mateu.workflow.domain.aggregates.Variable("cardNumber", "4111111111111111"),
                new io.mateu.workflow.domain.aggregates.Variable("amount", "120")));

        var entry = SimpleProcessViewModel.overlayEntry(se, null,
                io.mateu.workflow.crypto.SensitiveNames.of(java.util.List.of("cardNumber")));

        assertThat(entry.get("variables").toString()).doesNotContain("4111111111111111").contains("••••").contains("120");
    }

    @Test
    void aListedStepNotYetDispatchedReadsAsNextOrPendingNeverCreated() {
        var view = view(null);
        var ahead = se("charge", StepExecutionStatus.CREATED);
        assertThat(view.stepRowStatus(new StepHistory.Entry(ahead, true)).message()).isEqualTo("Next");

        var queuedRetry = se("charge", StepExecutionStatus.CREATED);
        when(queuedRetry.getAttemptCount()).thenReturn(1);
        assertThat(view.stepRowStatus(new StepHistory.Entry(queuedRetry, false)).message()).isEqualTo("Pending");

        var done = se("charge", StepExecutionStatus.COMPLETED);
        assertThat(view.stepRowStatus(new StepHistory.Entry(done, false)).message()).isEqualTo("Completed");
    }

    @Test
    void aStepTheRunHasNotReachedHasNoStateOnTheGraph() {
        // CREATED and never attempted: not waiting on anything yet. With a state it was drawn with
        // the marching "pending" border, and every step after the current one looked in progress.
        var notReached = mock(StepExecution.class);
        when(notReached.getStatus()).thenReturn(StepExecutionStatus.CREATED);
        when(notReached.getAttemptCount()).thenReturn(0);
        assertThat(SimpleProcessViewModel.overlayEntry(notReached, null)).doesNotContainKey("state");

        // Queued for a retry is waiting work: it keeps its pending state.
        var queuedRetry = mock(StepExecution.class);
        when(queuedRetry.getStatus()).thenReturn(StepExecutionStatus.CREATED);
        when(queuedRetry.getAttemptCount()).thenReturn(1);
        assertThat(SimpleProcessViewModel.overlayEntry(queuedRetry, null).get("state")).isEqualTo("PENDING");
    }

    @Test
    void overlayEntrySurfacesTheStepErrorAndRetryCount() {
        var se = mock(StepExecution.class);
        when(se.getStatus()).thenReturn(StepExecutionStatus.ERROR);
        when(se.getAttemptCount()).thenReturn(2);

        var entry = SimpleProcessViewModel.overlayEntry(se, "payment declined");

        assertThat(entry.get("reason")).isEqualTo("Failed on attempt 3: payment declined");
        assertThat(entry.get("error")).isEqualTo("payment declined");
        assertThat(entry.get("attempt")).isEqualTo(2);
    }

    @Test
    void keepsTheNewestErrorPerStepExecutionAndIgnoresNonErrors() {
        var older = LogMessage.builder().stepExecutionId("x").messageType("error")
                .message("first").timestamp(LocalDateTime.parse("2026-08-02T10:00")).build();
        var newer = LogMessage.builder().stepExecutionId("x").messageType("error")
                .message("second").timestamp(LocalDateTime.parse("2026-08-02T11:00")).build();
        var noise = LogMessage.builder().stepExecutionId("x").messageType("info")
                .message("noise").timestamp(LocalDateTime.parse("2026-08-02T12:00")).build();

        var latest = SimpleProcessViewModel.latestErrorByStepExecution(List.of(older, newer, noise));

        assertThat(latest.get("x")).isEqualTo("second");
    }

    /**
     * Both ways of running a process again are offered for a process that stopped — failed or
     * cancelled — and for nothing else. A cancelled process is not finished, and picking it up is
     * a normal operator move; a running one is not the operator's to re-drive, and a completed one
     * is done.
     */
    @ParameterizedTest
    @EnumSource(value = ProcessStatus.class, names = {"ERROR", "CANCELLED"})
    void offersBothWaysToRunAStoppedProcessAgain(ProcessStatus stopped) {
        var view = view(null);
        view.processStatus = stopped;

        assertThat(view.isHidden("retryProcess", null)).isFalse();
        assertThat(view.isHidden("restartProcess", null)).isFalse();
    }

    @ParameterizedTest
    @EnumSource(value = ProcessStatus.class,
            names = {"PENDING", "RUNNING", "PAUSED", "COMPLETED", "COMPENSATED"})
    void offersNeitherWhileTheProcessIsLiveOrFinished(ProcessStatus notStopped) {
        var view = view(null);
        view.processStatus = notStopped;

        assertThat(view.isHidden("retryProcess", null)).isTrue();
        assertThat(view.isHidden("restartProcess", null)).isTrue();
    }

    @Test
    void retryPublishesARetryRequestForThisProcessOnTheOwningPod() {
        var publisher = mock(CommandDispatcher.class);
        var view = requesting(publisher);
        view.id = "p-1";

        view.retryProcess(null);

        verify(publisher).dispatch(new RetryProcessRequested("p-1"));
    }

    @Test
    void restartPublishesARestartRequestForThisProcessOnTheOwningPod() {
        var publisher = mock(CommandDispatcher.class);
        var view = requesting(publisher);
        view.id = "p-1";

        view.restartProcess(null);

        verify(publisher).dispatch(new RestartProcessRequested("p-1"));
    }

    /** What picking the process up does to its parent is judged by who is at the console: the request says who. */
    @Test
    void retryAndRestartSayWhoIsAtTheConsoleWhenTheEngineHasToKnow() {
        var publisher = mock(CommandDispatcher.class);
        var view = requesting(publisher);
        view.id = "p-1";
        var ana = new io.mateu.workflow.security.AuthorizationContext("ana", List.of("ops"), List.of("agent"));

        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
        beans.addBean("caller", (io.mateu.workflow.security.CallerResolver) () -> ana);
        view.callers = beans.getBeanProvider(io.mateu.workflow.security.CallerResolver.class);
        var gate = mock(io.mateu.workflow.application.services.ProcessOperationsService.class);
        beans.addBean("gate", gate);
        view.processOperations = beans.getBeanProvider(io.mateu.workflow.application.services.ProcessOperationsService.class);
        view.retryProcess(null);
        org.mockito.Mockito.when(gate.asking("p-1", ana)).thenReturn(ana);
        view.retryProcess(null);
        view.restartProcess(null);

        verify(publisher).dispatch(new RetryProcessRequested("p-1"));
        verify(publisher).dispatch(new RetryProcessRequested("p-1", ana));
        verify(publisher).dispatch(new RestartProcessRequested("p-1", ana));
    }

    /** A view whose toolbar requests go to {@code publisher}; reloading it answers itself (no repositories here). */
    private static SimpleProcessViewModel requesting(CommandDispatcher publisher) {
        return new SimpleProcessViewModel(publisher, null, null, null, null, null, null, null, null, null) {
            @Override
            public Object load(String id, io.mateu.uidl.interfaces.HttpRequest httpRequest) {
                return this;
            }
        };
    }

    @Test
    void aToolbarRequestAnswersTheProcessLoadedAgainSoTheDiagramIsDrawn() {
        var publisher = mock(CommandDispatcher.class);
        var reloaded = new Object();
        var view = new SimpleProcessViewModel(
                publisher, null, null, null, null, null, null, null, null, null) {
            @Override
            public Object load(String id, io.mateu.uidl.interfaces.HttpRequest httpRequest) {
                return "p-1".equals(id) ? reloaded : null;
            }
        };
        view.id = "p-1";

        assertThat(view.cancelProcess(null)).isSameAs(reloaded);
        assertThat(view.pauseProcess(null)).isSameAs(reloaded);
        assertThat(view.resumeProcess(null)).isSameAs(reloaded);
        assertThat(view.retryProcess(null)).isSameAs(reloaded);
        assertThat(view.restartProcess(null)).isSameAs(reloaded);
        verify(publisher).dispatch(new io.mateu.workflow.dtos.events.domain.ProcessCancellationRequested(null, "p-1"));
    }

    // --- runtime-injected steps in the diagram --------------------------------------------------

    private io.mateu.workflow.domain.aggregates.Step stepDef(String id, io.mateu.workflow.domain.aggregates.StepType type, String preconditionStepId) {
        return new io.mateu.workflow.domain.aggregates.Step(id, "wd-1", type, id, null, preconditionStepId,
                null, null, false, "topic", null, null, null, null, 0, null, null, null, null, 0, 0, false, null, 0, null);
    }

    /** A real (non-mock) execution carrying its own stepJson and, optionally, the injected marker. */
    private StepExecution exec(String stepId, StepExecutionStatus status, int order, String injectedBy) {
        return StepExecution.builder()
                .id("se-" + stepId).processId("p-1").workflowDefinitionId("wd-1")
                .stepId(stepId).stepJson(io.mateu.core.infra.JsonSerializer.toJson(stepDef(stepId,
                        io.mateu.workflow.domain.aggregates.StepType.ACTION, "plan")))
                .status(status).order(order).variables(List.of())
                .injectedByStepExecutionId(injectedBy).build();
    }

    @Test
    void graphValueIncludesRuntimeInjectedStepsNotInTheDefinition() throws Exception {
        // Definition declares only start -> plan(DYNAMIC); 'task-a' was injected at runtime.
        var def = new WorkflowDefinition("wd-1", "P", 1, null, false, 0, false, null, 0, List.of(
                stepDef("start", io.mateu.workflow.domain.aggregates.StepType.START, null),
                stepDef("plan", io.mateu.workflow.domain.aggregates.StepType.DYNAMIC, "start")));
        var defs = mock(WorkflowDefinitionRepository.class);
        when(defs.findById("wd-1")).thenReturn(Optional.of(def));
        var process = mock(Process.class);
        when(process.getWorkflowDefinitionId()).thenReturn("wd-1");

        var view = view(defs);
        var element = view.buildDiagram(process, List.of(
                exec("start", StepExecutionStatus.COMPLETED, 1, null),
                exec("plan", StepExecutionStatus.COMPLETED, 2, null),
                exec("task-a", StepExecutionStatus.RUNNING, 3, "se-plan")), List.of());

        // The graph value carries the injected step, with its real precondition — a value built from
        // the definition alone would omit it entirely.
        JsonNode value = mapper.readTree(view.processGraph);
        var stepIds = new java.util.ArrayList<String>();
        value.get("steps").forEach(s -> stepIds.add(s.get("id").asText()));
        assertThat(stepIds).containsExactly("start", "plan", "task-a");
        var injectedStep = java.util.stream.StreamSupport.stream(value.get("steps").spliterator(), false)
                .filter(s -> "task-a".equals(s.get("id").asText())).findFirst().orElseThrow();
        assertThat(injectedStep.get("preconditionStepId").asText()).isEqualTo("plan");

        // The overlay flags the injected step (frontend badge data), and not the declared ones.
        JsonNode overlay = mapper.readTree(view.processGraphOverlay);
        assertThat(overlay.get("task-a").get("injected").asBoolean()).isTrue();
        assertThat(overlay.get("task-a").get("injectedBy").asText()).isEqualTo("se-plan");
        assertThat(overlay.get("plan").has("injected")).isFalse();
    }

    @Test
    void graphValueIsTheDefinitionUntouchedWhenNothingWasInjected() throws Exception {
        var def = new WorkflowDefinition("wd-1", "P", 1, null, false, 0, false, null, 0, List.of(
                stepDef("start", io.mateu.workflow.domain.aggregates.StepType.START, null),
                stepDef("plan", io.mateu.workflow.domain.aggregates.StepType.DYNAMIC, "start")));
        var defs = mock(WorkflowDefinitionRepository.class);
        when(defs.findById("wd-1")).thenReturn(Optional.of(def));
        var process = mock(Process.class);
        when(process.getWorkflowDefinitionId()).thenReturn("wd-1");

        var view = view(defs);
        var element = view.buildDiagram(process, List.of(
                exec("start", StepExecutionStatus.COMPLETED, 1, null),
                exec("plan", StepExecutionStatus.RUNNING, 2, null)), List.of());

        JsonNode value = mapper.readTree(view.processGraph);
        var stepIds = new java.util.ArrayList<String>();
        value.get("steps").forEach(s -> stepIds.add(s.get("id").asText()));
        assertThat(stepIds).containsExactly("start", "plan");
    }

    @Test
    void ranksRunningAndErrorAboveCompleted() {
        assertThat(SimpleProcessViewModel.statusRank(StepExecutionStatus.ERROR))
                .isGreaterThan(SimpleProcessViewModel.statusRank(StepExecutionStatus.RUNNING));
        assertThat(SimpleProcessViewModel.statusRank(StepExecutionStatus.RUNNING))
                .isGreaterThan(SimpleProcessViewModel.statusRank(StepExecutionStatus.COMPLETED));
        assertThat(SimpleProcessViewModel.statusRank(StepExecutionStatus.COMPLETED))
                .isGreaterThan(SimpleProcessViewModel.statusRank(StepExecutionStatus.CANCELLED));
    }

    private StepExecution startedAt(String stepId, StepExecutionStatus status, String when) {
        var se = se(stepId, status);
        when(se.getStartedAt()).thenReturn(java.time.LocalDateTime.parse(when));
        return se;
    }

    @Test
    void numbersTheStepsInTheOrderTheyStarted() throws Exception {
        var defs = mock(WorkflowDefinitionRepository.class);
        when(defs.findById("wd-1")).thenReturn(Optional.of(emptyDefinition()));
        var process = mock(Process.class);
        when(process.getWorkflowDefinitionId()).thenReturn("wd-1");

        var view = view(defs);
        var element = view.buildDiagram(process, List.of(
                // Deliberately out of order, and the middle one finishes last: the number says when
                // a step took its turn, so it follows startedAt and not the order they arrive in.
                startedAt("ship", StepExecutionStatus.COMPLETED, "2026-08-19T10:00:30"),
                startedAt("start", StepExecutionStatus.COMPLETED, "2026-08-19T10:00:00"),
                startedAt("charge", StepExecutionStatus.RUNNING, "2026-08-19T10:00:10")), List.of());

        JsonNode overlay = mapper.readTree(view.processGraphOverlay);
        assertThat(overlay.get("start").get("order").asInt()).isEqualTo(1);
        assertThat(overlay.get("charge").get("order").asInt()).isEqualTo(2);
        assertThat(overlay.get("ship").get("order").asInt()).isEqualTo(3);
    }

    @Test
    void aStepThatNeverStartedGetsNoNumber() throws Exception {
        var defs = mock(WorkflowDefinitionRepository.class);
        when(defs.findById("wd-1")).thenReturn(Optional.of(emptyDefinition()));
        var process = mock(Process.class);
        when(process.getWorkflowDefinitionId()).thenReturn("wd-1");

        var view = view(defs);
        var element = view.buildDiagram(process, List.of(
                startedAt("start", StepExecutionStatus.COMPLETED, "2026-08-19T10:00:00"),
                se("ship", StepExecutionStatus.PENDING)), List.of());

        JsonNode overlay = mapper.readTree(view.processGraphOverlay);
        assertThat(overlay.get("start").get("order").asInt()).isEqualTo(1);
        // An unnumbered node is one that has not had its turn — as much part of the reading as the
        // numbers are. A 0 or a 2 here would both be lies.
        assertThat(overlay.get("ship").has("order")).isFalse();
    }

    @Test
    void stepsThatStartTogetherAreNumberedTheSameWayOnEveryPoll() {
        var together = List.of(
                startedAt("b-branch", StepExecutionStatus.COMPLETED, "2026-08-19T10:00:05"),
                startedAt("a-branch", StepExecutionStatus.COMPLETED, "2026-08-19T10:00:05"));

        // Parallel branches routinely start in the same instant. Any order will do; the same one
        // every two seconds will not do itself — a number that changes under the reader is worse
        // than an arbitrary one.
        assertThat(SimpleProcessViewModel.executionOrder(together))
                .containsEntry("a-branch", 1)
                .containsEntry("b-branch", 2);
        assertThat(SimpleProcessViewModel.executionOrder(together.reversed()))
                .containsEntry("a-branch", 1)
                .containsEntry("b-branch", 2);
    }

    /**
     * The attributes say where to read, and the fields hold what is read.
     *
     * <p>That split is the whole of why the diagram follows the process now, and it is worth a test
     * of its own because both halves fail silently: an attribute written as a literal renders
     * perfectly and then never changes, and a payload put somewhere that is not a data field never
     * arrives. Neither shows up as an error anywhere.
     */
    @Test
    void theGraphTravelsAsStateAndTheAttributesOnlyPointAtIt() throws Exception {
        var defs = mock(WorkflowDefinitionRepository.class);
        when(defs.findById("wd-1")).thenReturn(Optional.of(emptyDefinition()));
        var process = mock(Process.class);
        when(process.getWorkflowDefinitionId()).thenReturn("wd-1");

        var view = view(defs);
        var element = view.buildDiagram(process, List.of(
                se("start", StepExecutionStatus.COMPLETED)), List.of());

        assertThat(element.attributes().get("value")).isEqualTo("${state.processGraph}");
        assertThat(element.attributes().get("overlay")).isEqualTo("${state.processGraphOverlay}");
        // And what those point at is really there, as text a State update can carry.
        assertThat(view.processGraph).contains("\"id\"");
        assertThat(view.processGraphOverlay).contains("COMPLETED");
    }

    // --- synchronous invocation: badge and Reply tab ------------------------------------------

    @Test
    void aSynchronouslyInvokedProcessShowsItsBadgeAndReply() {
        var view = new SimpleProcessViewModel(null, null, null, null, null, null, null, null, null, null);
        var invocations = mock(io.mateu.workflow.application.out.InvocationRepository.class);
        org.mockito.Mockito.when(invocations.findByProcessId("p-1")).thenReturn(java.util.Optional.of(
                new io.mateu.workflow.application.sync.Invocation("i", "wd", "k", "h", "p-1", null, null, null, null)));
        view.invocationRepository = invocations;
        var process = io.mateu.workflow.domain.aggregates.Process.builder().id("p-1").variables(java.util.List.of()).build();

        view.loadReply(process);
        assertThat(view.invocation.message()).contains("waiting");
        assertThat(view.isHidden("replyPayload", null)).isTrue();

        process.recordReply(io.mateu.workflow.domain.aggregates.ProcessReply.replied("reply", "{\"ok\":true}"));
        view.loadReply(process);
        assertThat(view.invocation.message()).contains("Replied");
        assertThat(view.replyPayload).isEqualTo("{\"ok\":true}");
        assertThat(view.isHidden("replyPayload", null)).isFalse();
        assertThat(view.isHidden("invocation", null)).isFalse();
    }

    // --- updates: the Updates tab --------------------------------------------------------------

    @Test
    void theUpdatesTabListsTheProcessesUpdatesAndHidesWhenThereAreNone() {
        var updates = new io.mateu.workflow.infra.out.memory.InMemoryProcessUpdateRepository();
        var at = java.time.LocalDateTime.of(2026, 10, 19, 9, 0);
        updates.insert(new io.mateu.workflow.application.updates.ProcessUpdate("u-1", "p-1", "wd", "changeAddress", "u-1",
                null, "{\"card\":\"****\"}", io.mateu.workflow.application.updates.ProcessUpdate.Status.COMPLETED,
                "{\"ok\":true,\"pin\":\"1234\"}", null, "ana", true, at, at, null));
        updates.insert(new io.mateu.workflow.application.updates.ProcessUpdate("u-2", "p-1", "wd", "changeAddress", "u-2",
                null, null, io.mateu.workflow.application.updates.ProcessUpdate.Status.NOT_ACCEPTED, null, "finished",
                null, false, at.plusMinutes(1), at.plusMinutes(1), null));

        var entries = SimpleProcessViewModel.updateEntries("p-1", updates,
                io.mateu.workflow.crypto.SensitiveNames.of(List.of("pin")));

        assertThat(entries).hasSize(2);
        assertThat(entries.get(0).status()).isEqualTo("Completed (with start)");
        assertThat(entries.get(0).caller()).isEqualTo("ana");
        assertThat(entries.get(0).payload()).isEqualTo("{\"card\":\"****\"}");
        assertThat(entries.get(0).result()).isEqualTo("{\"ok\":true,\"pin\":\"••••\"}");
        assertThat(entries.get(1).status()).isEqualTo("Not accepted");
        assertThat(entries.get(1).caller()).isEqualTo("anonymous");
        assertThat(entries.get(1).result()).isEqualTo("finished");
        assertThat(SimpleProcessViewModel.updateEntries("p-1", null, io.mateu.workflow.crypto.SensitiveNames.NONE)).isEmpty();

        var view = new SimpleProcessViewModel(null, null, null, null, null, null, null, null, null, null);
        assertThat(view.isHidden("updates", null)).isTrue();
        view.updates = entries;
        assertThat(view.isHidden("updates", null)).isFalse();
    }

    @Test
    void theAiUsageTabListsTheTotalThenEachRecordAndHidesWithoutUsage() {
        var ledger = new io.mateu.workflow.infra.out.memory.InMemoryAiUsageRepository();
        var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory(java.util.Map.of("ledger", ledger));
        var service = new io.mateu.workflow.application.aiusage.AiUsageService(
                beans.getBeanProvider(io.mateu.workflow.application.out.AiUsageRepository.class),
                beans.getBeanProvider(io.mateu.workflow.application.out.WorkflowMetrics.class),
                beans.getBeanProvider(io.mateu.workflow.infra.config.AiPricingProperties.class));
        assertThat(SimpleProcessViewModel.aiUsageEntries("p-1", service)).isEmpty();
        assertThat(SimpleProcessViewModel.aiUsageEntries("p-1", null)).isEmpty();
        ledger.saveIfAbsent(new io.mateu.workflow.domain.aggregates.AiUsageRecord("se:0:0", "p-1", "d", "se", "triage",
                "LLM_CALL", 0, "COMPLETED", "anthropic", "claude", 10L, 5L, 15L, null,
                new java.math.BigDecimal("0.25"), "USD", "REPORTED", java.time.LocalDateTime.now()));

        var entries = SimpleProcessViewModel.aiUsageEntries("p-1", service);
        assertThat(entries).hasSize(2);
        assertThat(entries.get(0).step()).isEqualTo("Total");
        assertThat(entries.get(0).cost()).isEqualTo("0.25 USD");
        assertThat(entries.get(1).model()).isEqualTo("claude");

        var view = new SimpleProcessViewModel(null, null, null, null, null, null, null, null, null, null);
        assertThat(view.isHidden("aiUsage", null)).isTrue();
        view.aiUsage = entries;
        assertThat(view.isHidden("aiUsage", null)).isFalse();
    }

    @Test
    void aProcessNobodyInvokedSynchronouslyHasNoBadge() {
        var view = new SimpleProcessViewModel(null, null, null, null, null, null, null, null, null, null);
        view.loadReply(io.mateu.workflow.domain.aggregates.Process.builder().id("p-2").variables(java.util.List.of()).build());
        assertThat(view.isHidden("invocation", null)).isTrue();
        assertThat(view.isHidden("replyOutcome", null)).isTrue();
    }

    // --- opening a child run from the graph ------------------------------------------------------

    private static io.mateu.uidl.interfaces.HttpRequest graphEvent(Object detail) {
        var request = mock(io.mateu.uidl.interfaces.HttpRequest.class);
        var parameters = new java.util.HashMap<String, Object>();
        parameters.put("event", detail);
        when(request.runActionRq()).thenReturn(io.mateu.dtos.RunActionRqDto.builder().parameters(parameters).build());
        return request;
    }

    @Test
    void theGraphWiresItsOpenProcessEventToTheOpenProcessAction() {
        var defs = mock(WorkflowDefinitionRepository.class);
        when(defs.findById("wd-1")).thenReturn(Optional.of(emptyDefinition()));
        var process = mock(Process.class);
        when(process.getWorkflowDefinitionId()).thenReturn("wd-1");

        var element = view(defs).buildDiagram(process, List.of(se("start", StepExecutionStatus.COMPLETED)), List.of());

        assertThat(element.on()).containsEntry("ec-open-process", "openProcess");
    }

    @Test
    void openProcessNavigatesToTheChildTheGraphNamed() {
        var processes = new io.mateu.workflow.infra.out.memory.InMemoryProcessRepositoryForTests();
        processes.put(Process.builder().id("child 1").variables(new java.util.ArrayList<>()).build());
        var view = new SimpleProcessViewModel(null, processes, null, null, null, null, null, null, null, null);

        var result = view.openProcess(graphEvent(java.util.Map.of("processId", "child 1")));

        assertThat(result).isEqualTo(java.net.URI.create("../processes/child%201"));
    }

    @Test
    void openProcessStaysPutForAnUnknownOrMissingChild() {
        var processes = new io.mateu.workflow.infra.out.memory.InMemoryProcessRepositoryForTests();
        var view = new SimpleProcessViewModel(null, processes, null, null, null, null, null, null, null, null);

        assertThat(view.openProcess(graphEvent(java.util.Map.of("processId", "nope"))))
                .isInstanceOf(io.mateu.uidl.data.State.class);
        assertThat(view.openProcess(graphEvent("not an object"))).isInstanceOf(io.mateu.uidl.data.State.class);
        assertThat(SimpleProcessViewModel.openedProcessId(null)).isNull();
    }

    private static io.mateu.workflow.domain.aggregates.LogMessage error(String id, String stepExecutionId, String message,
                                                                        java.time.LocalDateTime at) {
        return io.mateu.workflow.domain.aggregates.LogMessage.builder().id(id).stepExecutionId(stepExecutionId)
                .messageType("Error").message(message).timestamp(at).build();
    }

    private StepExecution named(String id, String stepId, StepExecutionStatus status) {
        var se = se(stepId, status);
        when(se.id()).thenReturn(id);
        return se;
    }

    /** The reason a forEach iteration failed is in its child run's log: the parent's Errors tab lists it too. */
    @Test
    void theErrorsTabCarriesTheFailedChildRunsReason() {
        var processes = mock(io.mateu.workflow.application.out.ProcessRepository.class);
        var steps = mock(io.mateu.workflow.application.out.StepExecutionRepository.class);
        var logs = mock(io.mateu.workflow.application.out.LogMessageRepository.class);
        var view = new SimpleProcessViewModel(null, processes, steps, null, logs, null, null, null, null, null);
        var t0 = java.time.LocalDateTime.of(2026, 11, 14, 8, 0);

        var iteration = named("se-900", "rooms", StepExecutionStatus.ERROR);
        when(iteration.isIteration()).thenReturn(true);
        when(iteration.getItemLabel()).thenReturn("Room 900");
        var child = mock(Process.class);
        when(child.id()).thenReturn("child-1");
        when(processes.findChildIdsByParentStepExecutionIds(java.util.Set.of("se-900")))
                .thenReturn(java.util.Map.of("se-900", "child-1"));
        when(processes.findById("child-1")).thenReturn(Optional.of(child));
        var childStep = named("c-1", "create-room-booking", StepExecutionStatus.ERROR);
        when(steps.findByProcess(child)).thenReturn(List.of(childStep));
        when(logs.findByProcessId("child-1")).thenReturn(List.of(
                error("l-2", "c-1", "SOLD_OUT: Room 900 (penthouse) is sold out", t0)));

        var rows = view.errorRows("parent", List.of(
                error("l-1", "se-900", "1 of 2 iterations of step rooms failed", t0.plusSeconds(1))), List.of(iteration));

        assertThat(rows).extracting(io.mateu.workflow.infra.in.ui.pages.process.childcruds.Error::step)
                .containsExactly("rooms · Room 900", "rooms · Room 900 › create-room-booking");
        assertThat(rows.get(1).message()).contains("sold out");
        assertThat(rows).allSatisfy(row -> assertThat(row.processId()).isEqualTo("parent"));
    }

    /** The toolbar is part of the component: a refresh whose actions differ re-renders the view, not just its state. */
    @Test
    void aRefreshRedrawsTheViewWhenTheActionsOnOfferChange() {
        var view = view(null);
        view.status = new io.mateu.uidl.data.Status(io.mateu.uidl.data.StatusType.WARNING, "Running");
        view.processStatus = io.mateu.workflow.domain.aggregates.ProcessStatus.RUNNING;
        var running = view.toolbarSignature();
        assertThat(running).contains("cancelProcess", "completeStep").doesNotContain("resumeProcess");

        view.status = new io.mateu.uidl.data.Status(io.mateu.uidl.data.StatusType.SUCCESS, "Completed");
        view.processStatus = io.mateu.workflow.domain.aggregates.ProcessStatus.COMPLETED;
        view.toolbar = view.toolbarSignature();

        assertThat(view.toolbar).isEqualTo("|");
        assertThat(SimpleProcessViewModel.toolbarChanged(running, view)).isTrue();
        assertThat(SimpleProcessViewModel.toolbarChanged("|", view)).isFalse();
        assertThat(SimpleProcessViewModel.toolbarChanged(running, "not a view")).isFalse();
    }

    /**
     * The set of tabs is part of the component too: the first manual operation on a running process
     * brings in the Operations tab, and a State refresh would leave the tab bar without it.
     */
    @Test
    void aRefreshRedrawsTheViewWhenATabAppears() {
        var view = view(null);
        view.status = new io.mateu.uidl.data.Status(io.mateu.uidl.data.StatusType.WARNING, "Running");
        view.processStatus = io.mateu.workflow.domain.aggregates.ProcessStatus.RUNNING;
        view.operations = List.of();
        var before = view.toolbarSignature();
        assertThat(before).doesNotContain("operations");

        view.operations = List.of(io.mateu.workflow.infra.in.ui.pages.process.childcruds.OperationLine.of(
                "p-1", "l-1", java.time.LocalDateTime.now(), "Step approve completed by hand by ops: ok"));
        view.toolbar = view.toolbarSignature();

        assertThat(view.toolbar).endsWith("|operations");
        assertThat(SimpleProcessViewModel.toolbarChanged(before, view)).isTrue();
    }

    /**
     * Reflection keeps no declaration order, so without one the buttons came in a different order from one start
     * of the app to the next.
     */
    @org.junit.jupiter.api.Test
    void theToolbarHasAFixedOrderTheOneTheActionsAreListedIn() {
        var names = new java.util.ArrayList<>(SimpleProcessViewModel.TOOLBAR_ACTIONS);
        names.add("copyState");
        var orders = names.stream().map(name -> java.util.Arrays.stream(SimpleProcessViewModel.class.getDeclaredMethods())
                .filter(method -> method.getName().equals(name)).findFirst().orElseThrow()
                .getAnnotation(io.mateu.uidl.annotations.Toolbar.class).order()).toList();
        org.assertj.core.api.Assertions.assertThat(orders).isSorted().doesNotHaveDuplicates().doesNotContain(0);
    }
}
