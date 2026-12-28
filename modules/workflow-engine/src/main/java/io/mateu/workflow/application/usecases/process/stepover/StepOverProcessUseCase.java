package io.mateu.workflow.application.usecases.process.stepover;

import io.mateu.workflow.application.out.LockService;
import io.mateu.workflow.application.out.ProcessLockService;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.application.usecases.process.childcancel.CancelChildProcessService;
import io.mateu.workflow.application.out.DownstreamEventPublisher;
import io.mateu.workflow.application.usecases.process.parentnotify.NotifyParentStepService;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.domain.services.LockKeyResolver;
import io.mateu.workflow.domain.services.LockSections;
import io.mateu.workflow.domain.services.WorkflowOrchestrationService;
import io.mateu.workflow.dtos.events.integration.TaskCancellationRequested;
import io.mateu.workflow.domain.services.CompensationService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

import static io.mateu.core.infra.JsonSerializer.pojoFromJson;

@Service
@RequiredArgsConstructor
@Slf4j
public class StepOverProcessUseCase {

    final ProcessRepository processRepository;
    final StepExecutionRepository stepExecutionRepository;
    final ProcessLockService processLockService;
    final WorkflowMetrics workflowMetrics;
    final WorkflowOrchestrationService workflowOrchestrationService;
    final NotifyParentStepService notifyParentStepService;
    final io.mateu.workflow.application.services.RecordProcessTraceService recordProcessTraceService;
    final CancelChildProcessService cancelChildProcessService;
    final DownstreamEventPublisher downstreamEventPublisher;
    final io.mateu.workflow.application.out.WorkflowTracing workflowTracing;
    final io.mateu.workflow.application.services.ProcessTrace processTrace;
    final LockService lockService;
    final CompensationService compensationService;
    // ObjectProvider (not direct injection): waking a granted waiter runs UpdateStepExecutionUseCase,
    // which sits on the same step-update pipeline that leads back here, so a direct dependency could
    // close an injection cycle — the same reason NotifyParentStepService uses one.
    final ObjectProvider<UpdateStepExecutionUseCase> updateStepExecutionUseCase;
    // Self, via a provider: waking a process-level waiter steps IT over, and a bean cannot inject
    // itself directly.
    final ObjectProvider<StepOverProcessUseCase> self;
    // A provider: only needed to link a REPLY's span back to its synchronous caller's trace.
    final ObjectProvider<io.mateu.workflow.application.out.InvocationRepository> invocationRepository;
    // A provider: creating a process reaches the step pipeline that leads back here (CONTINUE_AS_NEW).
    final ObjectProvider<io.mateu.workflow.application.usecases.process.create.CreateProcessUseCase> createProcessUseCase;

    /** Where PUBLISH_EVENT steps may publish; optional so hand-built instances (tests) still work. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.infra.config.EventDestinationsProperties eventDestinations;

    /** Re-keys message waits after a TRANSFORM writes variables; optional so hand-built instances (tests) still work. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.services.MessageSubscriptionService messageSubscriptionService;

    /** Where a guard that could not be evaluated is told; optional so hand-built instances (tests) still work. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.out.LogMessageRepository logMessageRepository;

    @org.springframework.beans.factory.annotation.Value("${workflow.mode:embedded}")
    String mode = "embedded";

    /** The largest reply a REPLY step may record, in bytes of JSON; 0 or less means no limit. */
    @org.springframework.beans.factory.annotation.Value("${workflow.sync.max-reply-bytes:262144}")
    long maxReplyBytes;

    public void handle(StepOverProcessCommand command) {
        handle(command, java.util.Set.of());
    }

    /**
     * Steps the process over, first releasing these of its steps from their retry backoff. A step this pass
     * starts is written once, already started: its release is never stored on its own, where a fault before
     * the dispatch would leave a CREATED step nothing looks for. JPA has a transaction for that, MongoDB
     * does not. Until that write the step is stored AWAITING_RETRY and due, so the next deadline scan finds it.
     *
     * @param dueRetries ids of the step executions whose backoff has elapsed
     */
    public void handle(StepOverProcessCommand command, java.util.Set<String> dueRetries) {
        // Serialize per process: two concurrent step-overs (e.g. two parallel steps
        // completing at once, or two pods handling events for the same process) would
        // both see the next step as CREATED and dispatch it twice.
        // Named, because this is where a process actually moves and it is the span an operator
        // reading a trace is looking for — everything else in the picture is a database call.
        // Anchored to the process's own trace rather than started as a root of its own. Without
        // this, each step-over is the beginning of a fresh trace — a pile of two-millisecond spans
        // with nothing to say which process they belong to or what came before them — because the
        // context that produced the event does not survive the outbox row and the broker record in
        // between. The anchor is derived from the process id, so every pod computes the same one.
        //
        // Not skipped when the lock comes back unacquired (a timeout waiting for the row, a
        // deadlock, a lost optimistic write): that means this step-over did nothing, and whatever
        // asked for it — usually a status-change event the relay is delivering — would be
        // acknowledged and gone, leaving the process stuck until someone nudged it. Failing makes
        // the event come round again, exactly as UpdateStepExecutionUseCase does.
        var started = new ArrayList<String>();
        try {
            stepOverExclusively(command, dueRetries, started);
        } catch (RuntimeException e) {
            if (!io.mateu.workflow.application.services.DatabaseRefusals.statementTooLarge(e)) {
                throw e;
            }
            var refused = new io.mateu.workflow.application.out.StepOverTooLargeException(command.processId(), started, e);
            // Inside a caller's transaction, which is lost, it is the caller's to answer (OrchestratorKafkaConsumerConfig).
            if (stepTooLarge == null || org.springframework.transaction.support.TransactionSynchronizationManager
                    .isActualTransactionActive() || !stepTooLarge.failedAfter(refused)) {
                throw refused;
            }
        }
    }

    private void stepOverExclusively(StepOverProcessCommand command, java.util.Set<String> dueRetries, List<String> started) {
        ProcessLockService.runExclusivelyOrThrow(processLockService, command.processId(),
                () -> workflowTracing.continuing(
                        processTrace.contextFor(command.processId()),
                        "eventconductor.step-over",
                        java.util.Map.of("eventconductor.process.id", command.processId()),
                        () -> {
                            // A pass that materialised executions (forEach iterations, a loop's next
                            // pass) saved them CREATED; the next pass, now that they are stored, starts
                            // them. Bounded: each follow-up only starts what the one before created.
                            for (int passes = 0; passes < MAX_FOLLOW_UP_PASSES
                                    && doHandle(command, passes == 0 ? dueRetries : java.util.Set.of(), started); passes++) {
                                log.debug("Step-over of process {} runs a follow-up pass", command.processId());
                            }
                        }));
    }

    private static final int MAX_FOLLOW_UP_PASSES = 8;

    /** @return whether another pass should run right away (see {@code TransitionResult.followUp}) */
    private boolean doHandle(StepOverProcessCommand command, java.util.Set<String> dueRetries, List<String> started) {
        // Steps first, process second, and the order is load-bearing. This query auto-flushes
        // whatever writes are pending on JPA — including a version bump on this very process, left
        // by a caller that saved it just before (ResumeProcessUseCase does exactly that). Mapping
        // the process first would capture the version that flush is about to supersede, and the
        // save below would then fail optimistic locking and roll the whole handler back.
        var stepExecutions = stepExecutionRepository.findByProcessId(command.processId());
        try {
            var again = stepOver(command, dueRetries, stepExecutions);
            // The database may still refuse it when it is written, at the commit.
            stepExecutions.stream().filter(step -> step.getStartedAt() != null).map(StepExecution::getId).forEach(started::add);
            return again;
        } catch (RuntimeException e) {
            // This pass moves the steps in place: a store that hands out the same instance again must not
            // take a step it never wrote for one that was dispatched.
            var moved = stepExecutions.stream().filter(step -> step.getStartedAt() != null)
                    .map(StepExecution::getId).toList();
            started.addAll(moved);
            stepExecutionRepository.forget(stepExecutions.stream().map(StepExecution::getId).toList());
            if (e instanceof io.mateu.workflow.application.out.TooLargeToStoreException tooLarge
                    && failedForItsSize(tooLarge, command.processId(), moved)) {
                return false;
            }
            throw e;
        }
    }

    /** Absent in hand-built instances (tests). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.services.StepTooLargeService stepTooLarge;

    /**
     * Fails the step that did not fit in the store: the one refused or, when it was the process (a TRANSFORM wrote
     * its variables, a forEach its results), the steps this pass was about.
     */
    private boolean failedForItsSize(io.mateu.workflow.application.out.TooLargeToStoreException e, String processId,
                                     List<String> moved) {
        if (stepTooLarge == null) {
            return false;
        }
        var stored = stepExecutionRepository.findByProcessId(processId);
        if (stored.stream().anyMatch(step -> step.getId().equals(e.documentId()))) {
            return stepTooLarge.failed(e.documentId(), e);
        }
        return stepTooLarge.failedInAPass(processId, moved, e);
    }

    private boolean stepOver(StepOverProcessCommand command, java.util.Set<String> dueRetries,
                             List<StepExecution> stepExecutions) {
        var process = processRepository.findById(command.processId()).orElseThrow();
        var released = releaseRetries(process, stepExecutions, dueRetries);
        workflowTracing.tagCurrentSpan("eventconductor.workflow.id", process.getWorkflowDefinitionId());
        workflowTracing.tagCurrentSpan("eventconductor.process.businessKey", process.getBusinessKey());

        // Process-level lock: a definition can serialize its whole instances by a key. Gate the
        // process here — before any step is dispatched — so an instance that cannot take the lock
        // makes no progress at all until it is admitted. Reentrant, so once this instance holds the
        // lock every later step-over sails through; the terminal-state releaseAll below frees it.
        if (!holdsProcessLockOrParks(process)) {
            released.forEach(stepExecutionRepository::save);
            return false;
        }
        // Several steps of this process may wait for one lock (the branches of a FORK) and the queue holds the
        // process once: the grant wakes one of them, and the others go on here, the lock being theirs too.
        released.addAll(admitWaitingLockSteps(process, stepExecutions));

        // Taken before the transition: in memory mode start() moves the very instances read above.
        // A retry releaseRetries started itself is this pass's to resolve, not one dispatched before it.
        var pendingBefore = alreadyPending(stepExecutions);
        released.forEach(stepExecution -> pendingBefore.remove(stepExecution.getId()));
        // Status as it was before the transition decided anything — taken now, because the
        // orchestration service moves some executions in place (a step it starts, an iteration it
        // cancels); this is the only way to tell a step that was merely waiting its turn from one a
        // worker is running right now.
        var statusBefore = stepExecutions.stream()
                .collect(java.util.stream.Collectors.toMap(StepExecution::getId, StepExecution::getStatus));

        var result = workflowOrchestrationService.calculateNextTransitions(process, stepExecutions);
        recordUnreadableGuards(process, result.getUnreadableGuards());
        boolean awaitingAgentCancellation = false;
        for (var changed : result.getStepsToSave()) {
            var original = stepExecutions.stream().filter(step -> step.id().equals(changed.id())).findFirst().orElse(null);
            if (changed.getStatus() == StepExecutionStatus.CANCELLED && changed.getInvocationId() != null
                    && original != null && original.getStatus().isInFlightAtAWorker()) {
                changed.holdAgent("END");
                awaitingAgentCancellation = true;
            }
        }
        if (awaitingAgentCancellation) result = new io.mateu.workflow.domain.services.WorkflowOrchestrationService.TransitionResult(
                result.getUpdatedProcess().withStatus(ProcessStatus.PAUSED).withPausedAt(io.mateu.workflow.time.EngineClock.now()),
                result.getStepsToSave(), false, false);

        // Resolve any LOCK/UNLOCK step that just started this pass. It runs in this same transaction,
        // which already holds the process lock, so acquire/release is serialized per process here and
        // per key in the LockService. A LOCK either completes (acquired) or parks (WAITING_ON_LOCK);
        // an UNLOCK completes and may hand the lock to a waiter, whom we wake once it is persisted.
        // With the steps the transition started go the retries releaseRetries started (see startedByTheEngine).
        var started = new ArrayList<>(result.getStepsToSave());
        released.stream().filter(stepExecution -> started.stream().noneMatch(s -> s.getId().equals(stepExecution.getId())))
                .forEach(started::add);
        var grantsToWake = resolveLockSteps(process, started);

        // Resolve any REPLY step that just started: its payload is computed from the process as it
        // stands and recorded on it, in this same transaction, so the reply commits with the
        // transition that produced it.
        // Any TRANSFORM that just started: its variables are rendered and written to the process here,
        // in this same transaction, before anything that reads them.
        boolean transformed = resolveTransformSteps(result.getUpdatedProcess(), started);
        boolean replied = resolveReplySteps(result.getUpdatedProcess(), started);
        // And any PUBLISH_EVENT: its event is rendered here and its publish-event task rides this
        // transaction into the outbox — dispatched if and only if the step started.
        resolvePublishSteps(result.getUpdatedProcess(), started, pendingBefore);

        // A CONTINUE_AS_NEW that completed this pass ended the process (as an END does): the next run of
        // the chain is created below, after this one is saved, in this same transaction.
        var continuation = continuationOf(result.getUpdatedProcess(), result.getStepsToSave(), statusBefore);
        if (continuation != null) {
            result.getUpdatedProcess().continueAs(continuation.nextProcessId());
            // The next run takes the key: this one lets go of it in the same save.
            result.getUpdatedProcess().releaseBusinessKey();
        }

        // All of this pass's writes land before any of their consequences run (see DeferredEvents): in
        // memory mode a save acts on its events at once, and an embedded worker answering inline would
        // otherwise drive the process on between two of these saves and have the second overwrite it.
        final var outcome = result;
        final boolean repliedNow = replied || transformed;
        io.mateu.workflow.application.services.DeferredEvents.batch(() -> {
            if (outcome.getUpdatedProcess() != process || repliedNow || continuation != null) {
                processRepository.save(outcome.getUpdatedProcess());
            }
            if (continuation != null) {
                // Written before the next run's insert: business_key is UNIQUE, and a flush orders inserts first.
                processRepository.flush();
                startNextRun(outcome.getUpdatedProcess(), continuation);
            }
            tagOutcome(outcome.getUpdatedProcess(), outcome.getStepsToSave());

            outcome.getStepsToSave().forEach(stepExecution -> {
                stepExecutionRepository.save(stepExecution);
                // A branch still running at a worker when another branch reaches END is cancelled here
                // by a plain status flip, which reaches nobody: the worker finishes and reports on a
                // process that is already over. Same reasoning — and same event — as the saga rollback
                // path and CancelProcessUseCase.
                var before = statusBefore.get(stepExecution.getId());
                if (StepExecutionStatus.CANCELLED.equals(stepExecution.getStatus())
                        && before != null && before.isInFlightAtAWorker()) {
                    downstreamEventPublisher.publish(stepExecution.cancellation(),
                            stepExecution.topic());
                }
            });
            // A released retry the transition left alone: its flow is blocked, or releaseRetries started it.
            var savedIds = outcome.getStepsToSave().stream().map(StepExecution::getId)
                    .collect(java.util.stream.Collectors.toSet());
            released.stream().filter(stepExecution -> !savedIds.contains(stepExecution.getId()))
                    .forEach(stepExecutionRepository::save);
            // END-transition and implicit-completion cancellations (and start-time errors) flow
            // through here — a PROCESS step ending CANCELLED/ERROR must take its still-running child
            // down with it. Once every step of the pass is saved: whether the child is rolled back
            // or only cancelled is read off the parent's state (an END with compensateAbandoned that
            // completed in this very pass, a sibling iteration that failed), which must be complete.
            outcome.getStepsToSave().forEach(cancelChildProcessService::stepReachedTerminalStatus);
            // The variables a TRANSFORM just wrote may be the ones a waiting WAIT_FOR_MESSAGE correlates on.
            if (transformed && messageSubscriptionService != null) {
                messageSubscriptionService.rearm(outcome.getUpdatedProcess());
            }
        });

        // The UNLOCK steps above are persisted now; wake whoever they handed the lock to.
        grantsToWake.forEach(this::wakeWaiter);

        // A process that ends still holding locks (it errored inside a critical section, or simply
        // never reached its UNLOCK) must not wedge the key forever: release everything it holds and
        // wake the waiters. The lease reaper is the backstop for a pod that dies without getting here.
        // Keyed off the status the process is in, not off this pass's "just completed/errored"
        // flags: the status recompute usually gets there first (a step's final ERROR sets the
        // process ERROR before this step-over runs, all-steps-completed sets COMPLETED), leaving
        // both flags false — and COMPENSATED/COMPENSATION_FAILED/CANCELLED never raise them at all.
        // Idempotent: a process that already released holds nothing, and releaseAll is then a no-op.
        // Except while a failed saga is still rolling back: an ERROR process with a compensation to
        // run or in flight is still changing what its locks protect, so it keeps them until the
        // rollback ends (COMPENSATED or COMPENSATION_FAILED, which this same check then releases).
        // Work a worker still has in hand keeps none: done late, it is undone once the process has
        // taken them again (waitsForTheLocksToUndoUnder).
        if (endsHoldingNothing(result.getUpdatedProcess().getStatus())
                && !rollingBack(result.getUpdatedProcess(), stepExecutions)) {
            if (result.getUpdatedProcess().getStatus() == ProcessStatus.ERROR && holdsLocksOnError(process)) {
                // processLock.holdOnError: the failure waits for an operator with its locks held — the next
                // process for the key must not run on what this one left half done. Retried or completed by
                // hand it runs again under them; cancelled, it releases them (CancelProcessUseCase).
                lockService.leaveQueues(process.getId());
                lockService.pin(process.getId());
            } else {
                releaseLocksOf(process.getId());
            }
        }

        if (result.isProcessErrored()) {
            workflowMetrics.processErrored(
                    result.getUpdatedProcess().getWorkflowDefinitionId(),
                    WorkflowMetrics.durationOf(result.getUpdatedProcess())
            );
        } else if (result.isProcessCompleted()) {
            workflowMetrics.processCompleted(
                    result.getUpdatedProcess().getWorkflowDefinitionId(),
                    WorkflowMetrics.durationOf(result.getUpdatedProcess())
            );
        }

        // If this process is a child workflow and just reached a terminal status, complete
        // (or error) the PROCESS step of the parent that spawned it.
        if (result.isProcessErrored() || result.isProcessCompleted()) {
            notifyParentStepService.processReachedTerminalStatus(result.getUpdatedProcess());
            // The same moment, seen the other way: this is where the process's whole run is
            // finally known, so it is where it can be written out as a trace.
            recordProcessTraceService.processReachedTerminalStatus(result.getUpdatedProcess());
        }
        return result.isFollowUp();
    }

    /**
     * Tells, in the process's log, of each step whose guard could not be evaluated: the step does not run, and
     * nothing else would say why. Once per step execution — every pass evaluates the guard again — which the id of
     * the line, derived from the execution's, is what makes sure of.
     */
    private void recordUnreadableGuards(Process process, java.util.Map<String, String> guards) {
        if (logMessageRepository == null) {
            return;
        }
        guards.forEach((stepExecutionId, why) -> {
            var id = java.util.UUID.nameUUIDFromBytes(("unreadable-guard:" + stepExecutionId)
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
            if (logMessageRepository.findById(id).isEmpty()) {
                logMessageRepository.save(new io.mateu.workflow.domain.aggregates.LogMessage(id,
                        io.mateu.workflow.time.EngineClock.now(), process.getId(), stepExecutionId,
                        io.mateu.workflow.dtos.MessageType.Error.name(), why, "system"));
            }
        });
    }

    /** Releases, in memory, the steps whose backoff has elapsed; the caller saves them. */
    private static List<StepExecution> releaseRetries(Process process, List<StepExecution> stepExecutions,
                                                      java.util.Set<String> dueRetries) {
        var released = stepExecutions.stream()
                .filter(stepExecution -> dueRetries.contains(stepExecution.getId())
                        && StepExecutionStatus.AWAITING_RETRY.equals(stepExecution.getStatus()))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        released.forEach(stepExecution -> {
            stepExecution.releaseForRetry();
            if (startedByTheEngine(stepExecution)) {
                // A compensation or a group's fallback has no way in of its own: the rollback started
                // it, and while the process is failed the step-over starts nothing. Leaving it to the
                // step-over left it CREATED forever, its saga never finished. Start it again here, the
                // way the rollback started it the first time.
                stepExecution.start(process);
            }
        });
        return released;
    }

    /**
     * Whether only the engine starts this step: no link leads to it and it is not an entry point
     * (a compensation, a group's fallback). A forEach iteration is driven by its container, as ever.
     */
    private static boolean startedByTheEngine(StepExecution stepExecution) {
        if (stepExecution.isIteration()) {
            return false;
        }
        Step step;
        try {
            step = pojoFromJson(stepExecution.getStepJson(), Step.class);
        } catch (RuntimeException e) {
            return false;
        }
        return step != null && step.resolvedPreconditions().isEmpty()
                && !StepType.START.equals(step.type()) && !StepType.WAIT_FOR_MESSAGE.equals(step.type());
    }

    /** The next run a CONTINUE_AS_NEW asks for: its id, the variables it carries, the definition it starts from. */
    record Continuation(String stepId, String nextProcessId, List<io.mateu.workflow.domain.aggregates.Variable> variables,
                        WorkflowDefinition definition) {
    }

    /**
     * The continuation a CONTINUE_AS_NEW step that completed in this pass asks for; null when none did. Its
     * variables are computed from the process as it stands — every variable, the listed ones, or each
     * template of a map rendered over the process. A template that fails carries no value for its name
     * (logged): the next run still starts, as a continuation that must not be lost.
     */
    private Continuation continuationOf(Process process, List<StepExecution> stepsToSave,
                                        java.util.Map<String, StepExecutionStatus> statusBefore) {
        if (process.getStatus() != ProcessStatus.COMPLETED || process.getContinuedAsProcessId() != null
                // The next run is created after this one is stored: without a transaction, a pass cut short in
                // between and repeated finds it named and not there, and still has to start it.
                && processRepository.findById(process.getContinuedAsProcessId()).isPresent()) {
            return null;
        }
        for (var stepExecution : stepsToSave) {
            if (!StepExecutionStatus.COMPLETED.equals(stepExecution.getStatus())
                    || StepExecutionStatus.COMPLETED.equals(statusBefore.get(stepExecution.getId()))) {
                continue;
            }
            var step = pojoFromJson(stepExecution.getStepJson(), Step.class);
            if (!StepType.CONTINUE_AS_NEW.equals(step.type())) {
                continue;
            }
            var variables = io.mateu.workflow.domain.services.ContinueAsNewVariables.of(step, process,
                    problem -> stepExecution.logError(problem));
            WorkflowDefinition definition = null;
            if (step.continueAsNew() == null || !step.continueAsNew().latest()) {
                try {
                    definition = pojoFromJson(process.getWorkflowDefinitionJson(), WorkflowDefinition.class);
                } catch (RuntimeException e) {
                    definition = null; // no readable snapshot: the definition as it is now
                }
            }
            var next = java.util.UUID.randomUUID().toString();
            stepExecution.logInfo("Continued as new: process " + next + " carries on with "
                    + variables.size() + " variable(s)" + (definition == null ? " on the latest version." : "."));
            return new Continuation(step.id(), next, variables, definition);
        }
        return null;
    }

    /** Creates the next run of the chain: same definition (snapshot or latest), same business key, same parent. */
    private void startNextRun(Process ended, Continuation continuation) {
        log.info("Process {} continues as new: process {} (business key '{}')", ended.getId(),
                continuation.nextProcessId(), ended.getBusinessKey());
        createProcessUseCase.getObject().handle(new io.mateu.workflow.application.usecases.process.create.CreateProcessCommand(
                continuation.nextProcessId(), ended.getWorkflowDefinitionId(), ended.getBusinessKey(),
                continuation.variables(), ended.getParentStepExecutionId(),
                io.mateu.workflow.security.AuthorizationContext.SYSTEM, null, ended.getId(), continuation.definition()));
        workflowMetrics.processContinuedAsNew(ended.getWorkflowDefinitionId());
    }

    /**
     * What this step-over decided, on its span: the process's status after it, and each step it
     * moved as {@code stepId=STATUS}. Bounded, because a fan-out can move hundreds of steps and a
     * span attribute is not the place to list them all.
     */
    private void tagOutcome(Process updated, List<StepExecution> stepsToSave) {
        if (!workflowTracing.enabled()) {
            return;
        }
        workflowTracing.tagCurrentSpan("eventconductor.process.status", String.valueOf(updated.getStatus()));
        if (!stepsToSave.isEmpty()) {
            var moved = new StringBuilder();
            for (var stepExecution : stepsToSave) {
                if (moved.length() > 480) {
                    moved.append(",…");
                    break;
                }
                if (!moved.isEmpty()) {
                    moved.append(',');
                }
                moved.append(stepExecution.getStepId()).append('=').append(stepExecution.getStatus());
            }
            workflowTracing.tagCurrentSpan("eventconductor.steps.moved", moved.toString());
        }
    }

    /**
     * Starts a step only the engine starts — a compensation, a compensation's fallback — outside a step-over,
     * and saves it. The types a step-over resolves itself (LOCK, UNLOCK, TRANSFORM, REPLY, PUBLISH_EVENT) are
     * resolved here too: no pass would do it later, since a pass only resolves what it started. The caller holds
     * the process lock.
     */
    public void startOnItsOwn(Process process, StepExecution stepExecution) {
        stepExecution.start(process);
        var started = List.of(stepExecution);
        var grants = resolveLockSteps(process, started);
        boolean changed = resolveTransformSteps(process, started);
        changed |= resolveReplySteps(process, started);
        resolvePublishSteps(process, started, java.util.Set.of());
        if (changed) {
            processRepository.save(process);
        }
        stepExecutionRepository.save(stepExecution);
        grants.forEach(this::wakeWaiter);
    }

    /** Completes the LOCK steps of a running process that wait for a lock the process holds by now; returns them. */
    private List<StepExecution> admitWaitingLockSteps(Process process, List<StepExecution> stepExecutions) {
        var admitted = new ArrayList<StepExecution>();
        if (process.getStatus() != ProcessStatus.RUNNING) {
            return admitted;
        }
        var waiting = inTheOrderTheyTakeTheirLocks(process, stepExecutions);
        while (true) {
            // Those whose turn it is, at once; one that is admitted can make it the turn of others.
            var current = io.mateu.workflow.domain.services.StepExecutions.current(stepExecutions);
            var now = new java.util.LinkedHashMap<StepExecution, LockService.Request>();
            for (var stepExecution : waiting) {
                var step = pojoFromJson(stepExecution.getStepJson(), Step.class);
                var key = waitedKey(step, stepExecution, process);
                if (key != null && !LockSections.waitsItsTurn(stepExecution, process, current)) {
                    now.put(stepExecution, new LockService.Request(lockName(step, stepExecution), key, stepExecution.id()));
                }
            }
            if (now.isEmpty()) {
                return admitted;
            }
            waiting.removeAll(now.keySet());
            // Reentrant, and idempotent for a process already queued: still busy, nothing changes.
            var outcomes = acquireTogether(List.copyOf(now.values()), process.getId()).iterator();
            for (var stepExecution : now.keySet()) {
                if (outcomes.next() == LockService.Outcome.ACQUIRED) {
                    stepExecution.updateStatus(StepExecutionStatus.COMPLETED);
                    admitted.add(stepExecution);
                }
            }
        }
    }

    private List<LockService.Outcome> acquireTogether(List<LockService.Request> requests, String processId) {
        return requests.size() == 1
                ? List.of(lockService.acquire(requests.get(0).lockName(), requests.get(0).lockKey(), processId,
                        requests.get(0).stepExecutionId()))
                : lockService.acquireAll(requests, processId);
    }

    /** The parked LOCK steps; of those that take their lock again, the ones inside another's section go after it. */
    private static List<StepExecution> inTheOrderTheyTakeTheirLocks(Process process, List<StepExecution> stepExecutions) {
        var waiting = stepExecutions.stream()
                .filter(stepExecution -> StepExecutionStatus.WAITING_ON_LOCK.equals(stepExecution.getStatus()))
                .collect(java.util.stream.Collectors.toCollection(ArrayList::new));
        if (waiting.stream().filter(StepExecution::isRetakingItsLock).count() < 2) {
            return waiting;
        }
        var current = io.mateu.workflow.domain.services.StepExecutions.current(stepExecutions);
        waiting.sort(java.util.Comparator.comparingLong(stepExecution ->
                LockSections.waitsBehind(stepExecution, process, current)));
        return waiting;
    }

    /**
     * Before a process that failed or was cancelled runs again: it gave its locks up, so each LOCK whose section it
     * is still in goes back to wait for its lock, and the step-over takes it, or queues, before the section goes on.
     * To be called with the steps as they are to run again, and before they are stored; it stores the LOCK steps.
     * Never for a process that was only paused, which kept its locks.
     *
     * @param revived the steps this operation runs again, or completed: their log says what they wait for
     */
    public void retakeLocks(Process process, List<StepExecution> executions, List<StepExecution> revived) {
        var current = io.mateu.workflow.domain.services.StepExecutions.current(executions);
        retake(LockSections.open(process, current), process, current, revived);
    }

    /** {@link #retakeLocks}, for these LOCK steps. */
    public void retake(List<StepExecution> locks, Process process, List<StepExecution> current, List<StepExecution> revived) {
        for (var lock : locks) {
            var step = pojoFromJson(lock.getStepJson(), Step.class);
            var what = "'" + lockName(step, lock) + "' on '" + waitedKey(step, lock, process) + "'";
            lock.retakeLock("The process gave up lock " + what + " when it stopped inside its critical section. It takes"
                    + " it again before the section goes on, and waits here while another process has it.");
            stepExecutionRepository.save(lock);
            var held = LockSections.heldSteps(process, current);
            revived.stream().filter(stepExecution -> held.contains(stepExecution.getStepId())
                            && StepExecutionStatus.CREATED.equals(stepExecution.getStatus()))
                    .forEach(stepExecution -> stepExecution.logInfo("Step " + stepExecution.getStepId()
                            + " runs once the process has lock " + what + " again (step " + lock.getStepId() + ")."));
        }
    }

    /** Whether the process has its definition's lock, or needs none; it queues for one another process has. */
    public boolean hasItsProcessLock(Process process) {
        var lock = processLockOf(process);
        return lock == null || lock.key().length() > lockService.maxKeyLength() // the step-over fails it
                || lockService.acquire(lock.name(), lock.key(), process.getId(), null) == LockService.Outcome.ACQUIRED;
    }

    /** The key a parked LOCK step queued for: read from the variables it started with, which may have changed since. */
    private static String waitedKey(Step step, StepExecution stepExecution, Process process) {
        return LockSections.keyOf(step, stepExecution, process);
    }

    /**
     * A step whose work the engine does now. Never a container: its iterations do the work, each with what it
     * undoes, and it is saved here still PENDING when the runs an interrupted engine did not store are added.
     */
    private static boolean justStarted(StepExecution stepExecution) {
        return StepExecutionStatus.PENDING.equals(stepExecution.getStatus()) && !stepExecution.isContainer();
    }

    /** The process as this execution sees it: a compensation's run has what it undoes laid over the variables. */
    private static Process seenBy(StepExecution stepExecution, Process process) {
        return !stepExecution.isIteration() || stepExecution.scope().isEmpty() ? process
                : process.withVariables(io.mateu.workflow.domain.services.MultiInstance.overlay(
                        process.getVariables(), stepExecution.scope()));
    }

    /**
     * Acquire/release the lock for each LOCK/UNLOCK step that {@code start()} just moved to PENDING
     * this pass, mutating the step to its resolved status. A LOCK completes (acquired) or parks
     * (WAITING_ON_LOCK); an UNLOCK completes and returns the lock, so the grant it produces is
     * collected for waking. Only freshly-started lock steps are PENDING here — a parked waiter is
     * WAITING_ON_LOCK and a re-processed one is terminal, so neither re-acquires.
     */
    private List<LockService.Grant> resolveLockSteps(Process process, List<StepExecution> stepsToSave) {
        var grants = new ArrayList<LockService.Grant>();
        var together = new java.util.LinkedHashMap<StepExecution, LockService.Request>();
        for (var stepExecution : stepsToSave) {
            if (!justStarted(stepExecution)) {
                continue;
            }
            var step = pojoFromJson(stepExecution.getStepJson(), Step.class);
            boolean isLock = StepType.LOCK.equals(step.type());
            boolean isUnlock = StepType.UNLOCK.equals(step.type());
            if (!isLock && !isUnlock) {
                continue;
            }
            var name = lockName(step, stepExecution);
            var key = LockKeyResolver.resolve(step, seenBy(stepExecution, process));
            if (key == null) {
                // start() validates the key with the same resolver, so a PENDING lock step always
                // has one; guard anyway rather than silently leaving it PENDING forever.
                stepExecution.updateStatus(StepExecutionStatus.ERROR);
                continue;
            }
            if (key.length() > lockService.maxKeyLength()) {
                if (isLock) {
                    stepExecution.logError("Step " + step.name() + ": its lockKey is " + tooLong(key) + ".");
                    stepExecution.updateStatus(StepExecutionStatus.ERROR, true);
                } else {
                    stepExecution.updateStatus(StepExecutionStatus.COMPLETED); // nobody can hold it
                }
                continue;
            }
            if (isLock) {
                together.put(stepExecution, new LockService.Request(name, key, stepExecution.id()));
            } else {
                if (together.values().stream().anyMatch(r -> r.lockName().equals(name) && r.lockKey().equals(key))) {
                    takeAtOnce(process, together); // a LOCK of this same lock comes before its UNLOCK
                }
                lockService.release(name, key, process.getId()).ifPresent(grants::add);
                stepExecution.updateStatus(StepExecutionStatus.COMPLETED);
            }
        }
        takeAtOnce(process, together);
        return grants;
    }

    /** Takes the lock of each of these LOCK steps, or queues for it; and empties the map. */
    private void takeAtOnce(Process process, java.util.Map<StepExecution, LockService.Request> locks) {
        if (locks.isEmpty()) {
            return;
        }
        var outcomes = acquireTogether(List.copyOf(locks.values()), process.getId()).iterator();
        for (var stepExecution : locks.keySet()) {
            if (outcomes.next() == LockService.Outcome.ACQUIRED) {
                stepExecution.updateStatus(StepExecutionStatus.COMPLETED);
            } else {
                stepExecution.markWaitingOnLock();
            }
        }
        locks.clear();
    }

    /**
     * Completes each REPLY step that {@code start()} just moved to PENDING this pass: computes its
     * payload and records it on the process. A process replies once — a second REPLY (which
     * validation rules out, but a runtime-injected step or an operator retry could still reach)
     * completes without replacing the first answer. A payload that cannot be computed fails the
     * step, so the failure contract answers the caller instead.
     *
     * @return whether a reply was recorded on the process (which must then be saved)
     */
    private boolean resolveReplySteps(Process process, List<StepExecution> stepsToSave) {
        boolean recorded = false;
        for (var stepExecution : stepsToSave) {
            if (!justStarted(stepExecution)) {
                continue;
            }
            var step = pojoFromJson(stepExecution.getStepJson(), Step.class);
            if (!StepType.REPLY.equals(step.type())) {
                continue;
            }
            var payload = io.mateu.workflow.domain.services.ReplyPayloadResolver.resolve(step,
                    seenBy(stepExecution, process), maxReplyBytes);
            if (payload.error() != null) {
                log.warn("REPLY step {} of process {} failed: {}", step.id(), process.getId(), payload.error());
                stepExecution.logError(payload.error());
                stepExecution.updateStatus(StepExecutionStatus.ERROR);
                continue;
            }
            if (process.recordReply(io.mateu.workflow.domain.aggregates.ProcessReply.replied(step.id(), payload.json()))) {
                recorded = true;
                traceReply(process, step);
            } else {
                log.warn("Process {} already replied; REPLY step {} completes without replacing the first answer",
                        process.getId(), step.id());
            }
            stepExecution.updateStatus(StepExecutionStatus.COMPLETED);
        }
        return recorded;
    }

    /**
     * Completes each TRANSFORM step that {@code start()} just moved to PENDING this pass: renders its
     * {@code set}, writes the variables and removes the {@code unset} ones, all or nothing. A value that
     * cannot be rendered fails the step (retries, compensation and incidents apply as to any failure).
     *
     * @return whether the process's variables changed (it must then be saved)
     */
    private boolean resolveTransformSteps(Process process, List<StepExecution> stepsToSave) {
        boolean changed = false;
        var applied = new ArrayList<String>();
        for (var stepExecution : stepsToSave) {
            if (!justStarted(stepExecution)) {
                continue;
            }
            var step = pojoFromJson(stepExecution.getStepJson(), Step.class);
            if (!StepType.TRANSFORM.equals(step.type())) {
                continue;
            }
            var run = stepExecution.id() + "#" + stepExecution.getDispatchCount();
            if (process.hasTransformApplied(run)) {
                // Its variables were stored with the process and this step was not: computed again they would be
                // computed from their own result (a counter counting twice).
                applied.add(run);
                stepExecution.updateStatus(StepExecutionStatus.COMPLETED);
                continue;
            }
            var result = io.mateu.workflow.domain.services.TransformResolver.resolve(step,
                    seenBy(stepExecution, process), stepExecution.id());
            if (result.error() != null) {
                log.warn("TRANSFORM step {} of process {} failed: {}", step.id(), process.getId(), result.error());
                stepExecution.logError("TRANSFORM step " + step.name() + ": " + result.error());
                stepExecution.updateStatus(StepExecutionStatus.ERROR);
                continue;
            }
            process.updateVariables(result.written());
            process.removeVariables(result.removed());
            stepExecution.logInfo("TRANSFORM step " + step.name() + " wrote "
                    + (result.written().isEmpty() ? "no variables" : String.join(", ",
                    result.written().stream().map(io.mateu.workflow.domain.aggregates.Variable::name).toList()))
                    + (result.removed().isEmpty() ? "" : " and removed " + String.join(", ", result.removed())) + ".");
            stepExecution.updateStatus(StepExecutionStatus.COMPLETED);
            applied.add(run);
            changed = true;
        }
        if (changed) {
            process.transformsApplied(applied);
        }
        return changed;
    }

    /**
     * A span for the answer, in the process's trace (this step-over runs in it), linked to the trace
     * of the caller that is waiting for it — so the request can be followed to its reply even when
     * the reply is given on another pod.
     */
    private void traceReply(Process process, Step step) {
        var repository = invocationRepository.getIfAvailable();
        var caller = repository == null ? null : repository.findByProcessId(process.getId())
                .map(io.mateu.workflow.application.sync.Invocation::callerTraceParent).orElse(null);
        workflowTracing.spanLinkedTo("eventconductor.sync.reply", caller,
                java.util.Map.of("eventconductor.process.id", process.getId(),
                        "eventconductor.step.id", step.id()), () -> null);
    }

    /**
     * Renders each PUBLISH_EVENT step that {@code start()} just moved to PENDING and dispatches it to the
     * built-in publish-event task, which sends it and completes the step — or fails it here (so retries
     * and compensation engage) when the destination is unknown or the payload cannot be rendered.
     */
    private void resolvePublishSteps(Process process, List<StepExecution> stepsToSave, java.util.Set<String> alreadyPending) {
        for (var stepExecution : stepsToSave) {
            if (!justStarted(stepExecution)
                    // A PUBLISH_EVENT stays PENDING across step-overs until its worker (or its reply)
                    // completes it: it was dispatched when it started, and must not be again on every pass.
                    || alreadyPending.contains(stepExecution.getId())) {
                continue;
            }
            var step = pojoFromJson(stepExecution.getStepJson(), Step.class);
            if (!StepType.PUBLISH_EVENT.equals(step.type())) {
                continue;
            }
            try {
                var event = io.mateu.workflow.domain.services.ExternalEventRenderer.render(
                        step, seenBy(stepExecution, process), stepExecution.id(), eventDestinations, "kafka".equals(mode));
                if (step.awaitsReply() && stepExecution.getAttemptCount() > 0) {
                    // A retry of a request that got no reply asks again, so it is a new event: an id
                    // of its own per attempt, or a responder deduplicating on it would drop the re-ask.
                    event = withEventId(event, stepExecution.id() + "-" + stepExecution.getAttemptCount());
                }
                stepExecution.dispatchPublication(event);
                stepExecution.logInfo("Event '" + event.eventType() + "' for '" + event.destination()
                        + "' with key '" + event.key() + "' handed to the publish-event task.");
                if (step.awaitsReply()) {
                    // Armed in start(), in this same unit of work: the reply completes the step
                    // (CompleteMessageStepHandler), or its timeout routes or fails it; the worker's own
                    // report leaves it waiting (UpdateStepExecutionUseCase).
                    stepExecution.logInfo("Waiting for reply '" + step.awaitReply().messageName() + "'.");
                }
            } catch (IllegalArgumentException | io.mateu.workflow.template.Templates.TemplateException e) {
                log.warn("PUBLISH_EVENT step {} of process {} failed: {}", step.id(), process.getId(), e.getMessage());
                stepExecution.logError(e.getMessage());
                stepExecution.updateStatus(StepExecutionStatus.ERROR);
            }
        }
    }

    /** The ids of the steps that were already PENDING before this step-over decided anything. */
    private static java.util.Set<String> alreadyPending(List<StepExecution> stepExecutions) {
        return stepExecutions.stream()
                .filter(stepExecution -> StepExecutionStatus.PENDING.equals(stepExecution.getStatus()))
                .map(StepExecution::getId)
                .collect(java.util.stream.Collectors.toSet());
    }

    private static io.mateu.workflow.dtos.events.integration.ExternalEventRequested withEventId(
            io.mateu.workflow.dtos.events.integration.ExternalEventRequested e, String eventId) {
        return new io.mateu.workflow.dtos.events.integration.ExternalEventRequested(eventId, e.destination(),
                e.eventType(), e.key(), e.format(), e.data(), e.processId(), e.workflowDefinitionId(), e.stepId(),
                e.businessKey(), e.time());
    }

    /** A step-level lock defaults its domain to the definition id, so unrelated definitions do not
     *  collide; a shared lock across definitions is opted into by naming it explicitly. */
    private static String lockName(Step step, StepExecution stepExecution) {
        return LockSections.nameOf(step, stepExecution);
    }

    /** A failed process whose rollback has not ended: a compensation to run or in flight, or a child still undoing its work. */
    private boolean rollingBack(Process process, List<StepExecution> stepExecutions) {
        return process.getStatus() == ProcessStatus.ERROR
                && compensationService.decide(process, stepExecutions).outcome() != CompensationService.Outcome.NONE;
    }

    /** Whether the process has a processLock, or the step is in a section the process was in when it stopped. */
    private boolean ranUnderALock(String stepId, Process process, List<StepExecution> stepExecutions) {
        if (processLockOf(process) != null) {
            return true;
        }
        var current = io.mateu.workflow.domain.services.StepExecutions.current(stepExecutions);
        return LockSections.held(process, current).stream()
                .anyMatch(lock -> LockSections.workInside(lock, java.util.Set.of(stepId), process, current));
    }

    private void recordOnce(String what, Process process, String stepExecutionId, String text) {
        if (logMessageRepository == null) {
            return;
        }
        var id = java.util.UUID.nameUUIDFromBytes(what.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        if (logMessageRepository.findById(id).isEmpty()) {
            logMessageRepository.save(new io.mateu.workflow.domain.aggregates.LogMessage(id,
                    io.mateu.workflow.time.EngineClock.now(), process.getId(), stepExecutionId,
                    io.mateu.workflow.dtos.MessageType.Warning.name(), text, "system"));
        }
    }

    private static String labels(List<NamedLock> locks) {
        return locks.stream().map(lock -> "lock '" + lock.name() + "' on '" + lock.key() + "'")
                .collect(java.util.stream.Collectors.joining(", "));
    }

    /** The locks the process had when it stopped, in the order its flow takes them: its processLock, then each LOCK's. */
    private List<NamedLock> locksToUndoUnder(Process process, List<StepExecution> stepExecutions) {
        var locks = new java.util.LinkedHashSet<NamedLock>();
        var processLock = processLockOf(process);
        if (processLock != null) {
            locks.add(new NamedLock(processLock.name(), processLock.key(), false));
        }
        for (var execution : LockSections.held(process,
                io.mateu.workflow.domain.services.StepExecutions.current(stepExecutions))) {
            var step = pojoFromJson(execution.getStepJson(), Step.class);
            var key = LockSections.keyOf(step, execution, process);
            if (key != null) {
                locks.add(new NamedLock(lockName(step, execution), key, false));
            }
        }
        return locks.stream().filter(lock -> lock.key().length() <= lockService.maxKeyLength()).toList();
    }

    /**
     * Whether a failed process let go of locks what is left of it has to run under. It can only go on by being picked
     * up itself, which takes them again first.
     */
    public boolean gaveUpItsLocks(Process process, List<StepExecution> stepExecutions) {
        return process.getStatus() == ProcessStatus.ERROR && !holdsLocksOnError(process)
                && !locksToUndoUnder(process, stepExecutions).isEmpty();
    }

    /**
     * A process about to run from its start again gives back the locks of the sections it is in, and takes them when
     * its flow gets there: with one in hand while it queued for an earlier one, it could be what the holder of that
     * one waits for. Its processLock stays.
     *
     * @return who got one, to be woken once this process is stored
     */
    public List<LockService.Grant> giveBackItsSections(Process process, List<StepExecution> stepExecutions) {
        var processLock = processLockOf(process);
        return locksToUndoUnder(process, stepExecutions).stream()
                .filter(lock -> processLock == null || !lock.name().equals(processLock.name()) || !lock.key().equals(processLock.key()))
                .map(lock -> lockService.release(lock.name(), lock.key(), process.getId()))
                .flatMap(java.util.Optional::stream).toList();
    }

    /**
     * Before a compensation of a failed process starts: the process has the locks its work was done under. It keeps
     * them while it rolls back; but one that had ended, or had nothing to undo yet, let them go, and work that was
     * still at a worker, was cancelled or timed out can be reported done after that. It takes them again as its flow does:
     * one inside another's section after that one, those of parallel branches all at once, with a place in the queue
     * of each. In any other way it and a process of the same definition could wait for each other. While one is
     * another process's the rollback waits, and it goes on when it is granted ({@link #wake}). A rollback that had ended is under way again meanwhile: ERROR.
     *
     * <p>To be called holding the process's own lock.
     *
     * @return whether the compensation has to wait
     */
    public boolean waitsForTheLocksToUndoUnder(String processId, List<StepExecution> stepExecutions, StepExecution unit) {
        var process = processRepository.findById(processId).orElseThrow();
        var ended = process.getStatus() == ProcessStatus.COMPENSATED || process.getStatus() == ProcessStatus.COMPENSATION_FAILED;
        if (!ended && process.getStatus() != ProcessStatus.ERROR) {
            return false;
        }
        var locks = locksToUndoUnder(process, stepExecutions);
        if (locks.isEmpty() || unit != null && !ranUnderALock(unit.getStepId(), process, stepExecutions)) {
            return false;
        }
        if (ended) {
            // Before it queues: a step-over of a process that ended drops it from every queue.
            processRepository.save(process.withStatus(ProcessStatus.ERROR));
        }
        var has = new java.util.HashSet<NamedLock>();
        var queued = new java.util.HashSet<NamedLock>();
        while (true) {
            var ask = locksToTakeNow(process, stepExecutions, locks, has);
            ask.removeAll(queued);
            if (ask.isEmpty()) {
                return !queued.isEmpty();
            }
            var outcomes = acquireTogether(ask.stream()
                    .map(lock -> new LockService.Request(lock.name(), lock.key(), null)).toList(), processId).iterator();
            for (var lock : ask) {
                if (outcomes.next() == LockService.Outcome.ACQUIRED) {
                    has.add(lock);
                    continue;
                }
                queued.add(lock);
                recordOnce("undoes-under:" + lock.name() + ":" + lock.key() + ":" + (unit == null ? processId : unit.getId()),
                        process, unit == null ? null : unit.getId(), "The rollback waits for " + labels(List.of(lock))
                                + ", which another process has now, before it undoes what this process did under it.");
            }
        }
    }

    /**
     * Of the locks a rollback needs and does not have, the ones it asks for now: the processLock before any other,
     * and none that its flow takes later than another one still missing: inside its section, or on a parallel branch
     * after something else.
     */
    private List<NamedLock> locksToTakeNow(Process process, List<StepExecution> stepExecutions, List<NamedLock> locks,
                                           java.util.Set<NamedLock> has) {
        var missing = locks.stream().filter(lock -> !has.contains(lock)).toList();
        var processLock = processLockOf(process);
        if (missing.isEmpty() || processLock != null && missing.get(0).name().equals(processLock.name())
                && missing.get(0).key().equals(processLock.key())) {
            return new ArrayList<>(missing.stream().limit(1).toList());
        }
        var current = io.mateu.workflow.domain.services.StepExecutions.current(stepExecutions);
        var steps = new java.util.LinkedHashMap<StepExecution, NamedLock>();
        LockSections.held(process, current).forEach(execution -> {
                    var step = pojoFromJson(execution.getStepJson(), Step.class);
                    var key = LockSections.keyOf(step, execution, process);
                    if (key != null && missing.contains(new NamedLock(lockName(step, execution), key, false))) {
                        steps.put(execution, new NamedLock(lockName(step, execution), key, false));
                    }
                });
        var now = new java.util.LinkedHashSet<NamedLock>();
        steps.forEach((execution, lock) -> {
            if (steps.entrySet().stream().noneMatch(other -> !other.getValue().equals(lock)
                    && LockSections.isInside(execution, other.getKey(), process, current))) {
                now.add(lock);
            }
        });
        // Only those that start together with the first one taken: the others the flow asks for later.
        var first = steps.entrySet().stream().filter(e -> now.contains(e.getValue())).findFirst().orElse(null);
        if (first != null) {
            var starts = preconditionsOf(first.getKey());
            now.removeIf(lock -> steps.entrySet().stream().noneMatch(e -> e.getValue().equals(lock)
                    && preconditionsOf(e.getKey()).equals(starts)));
        }
        // Each inside the other's section, in a loop: one at a time, as they were taken.
        return new ArrayList<>(now.isEmpty() ? missing.subList(0, 1) : now);
    }

    /** The steps a step starts after: two with the same ones start together. */
    private static java.util.Set<String> preconditionsOf(StepExecution execution) {
        return new java.util.HashSet<>(pojoFromJson(execution.getStepJson(), Step.class).resolvedPreconditions().stream()
                .map(io.mateu.workflow.domain.aggregates.Precondition::stepId).toList());
    }

    /**
     * {@link #handle}, and the rollback of a failed process too, which a step-over does not move: it may be waiting
     * for the lock the process has just been given.
     */
    public void goOn(String processId) {
        self.getObject().handle(new StepOverProcessCommand(processId));
        ProcessLockService.runExclusivelyOrThrow(processLockService, processId, () -> {
            var stepExecutions = stepExecutionRepository.findByProcessId(processId);
            var decision = undoingToStart(processId, stepExecutions);
            if (decision == null) {
                return;
            }
            // The rollback moves on the status changes of the process's steps.
            var any = decision.units().isEmpty() ? decision.next() : decision.units().get(0);
            any.announceStatusAgain();
            stepExecutionRepository.save(any);
        });
    }

    /** The compensation a failed process has still to start; null when there is none, or one is in flight. */
    private CompensationService.Decision undoingToStart(String processId, List<StepExecution> stepExecutions) {
        var process = processRepository.findById(processId).orElse(null);
        if (process == null || process.getStatus() != ProcessStatus.ERROR) {
            return null;
        }
        var decision = compensationService.decide(process, stepExecutions);
        return decision.outcome() == CompensationService.Outcome.RUN
                || decision.outcome() == CompensationService.Outcome.RUN_AGAIN ? decision : null;
    }

    /** The statuses a process never leaves on its own: it holds no lock in any of them. */
    private static boolean endsHoldingNothing(ProcessStatus status) {
        return status == ProcessStatus.COMPLETED
                || status == ProcessStatus.ERROR
                || status == ProcessStatus.CANCELLED
                || status == ProcessStatus.COMPENSATED
                || status == ProcessStatus.COMPENSATION_FAILED;
    }

    /**
     * Whether the process may still be inside what its locks protect: it has not ended, is being rolled back, or
     * failed and keeps them for its operator ({@code processLock.holdOnError}). One that no longer exists does not.
     */
    public boolean stillNeedsItsLocks(String processId) {
        if (cannotBeOpened(processId)) {
            return true; // nobody knows what it is doing until its key is back
        }
        return processRepository.findById(processId)
                .map(process -> !endsHoldingNothing(process.getStatus())
                        || process.getStatus() == ProcessStatus.ERROR && (holdsLocksOnError(process)
                                || rollingBack(process, stepExecutionRepository.findByProcessId(processId))))
                .orElse(false);
    }

    /**
     * Releases every lock the process holds — step-level and process-level — drops it from every
     * queue it waits in, and wakes whoever each release admitted. For a process that has ended;
     * idempotent, so every seam that ends a process may call it.
     */
    public void releaseLocksOf(String processId) {
        lockService.releaseAll(processId).forEach(this::wakeWaiter);
    }

    /**
     * Wake whoever a release admitted. A step-level waiter is completed through the ordinary
     * step-update pipeline — which acquires that process's lock and drives its own step-over — so the
     * critical section runs next. (A process-level waiter carries no step; it is stepped over when
     * that gate lands.)
     */
    private void wakeWaiter(LockService.Grant grant) {
        wake(grant, "acquired");
    }

    /** {@link #wakeWaiter}, for the lease reaper too; {@code how} ends the line the LOCK step logs. */
    public void wake(LockService.Grant granted, String how) {
        if (cannotBeOpened(granted.processId())) {
            return; // the lock is its own already; it goes on when its key is back (see ExpireLockLeasesUseCase)
        }
        var grant = granted;
        if (grant.stepExecutionId() != null && rollbackWaitsFor(grant)) {
            // It queued with a LOCK step, and has begun to roll back since: the queue has a process once, so the
            // rollback, which waits for the same lock, is given it under the name of that step.
            goOn(grant.processId());
            lockService.woken(granted);
            return;
        }
        if (grant.stepExecutionId() != null && noLongerWaits(grant)) {
            // The step was cancelled while it queued (its group failed, another branch won): the lock goes to
            // another step of its process that waits for it, or on to the next waiter — never to nobody.
            var heir = anotherWaitingStep(grant);
            if (heir == null) {
                lockService.woken(grant);
                if (isInsideAlready(grant)) {
                    return; // told twice: another of its steps took the lock the first time
                }
                lockService.release(grant.lockName(), grant.lockKey(), grant.processId())
                        .ifPresent(next -> wake(next, how));
                return;
            }
            grant = new LockService.Grant(grant.lockName(), grant.lockKey(), grant.processId(), heir);
        }
        if (grant.stepExecutionId() != null) {
            // Step-level waiter: complete its parked LOCK step through the ordinary update pipeline,
            // which drives that process's own step-over into the critical section.
            updateStepExecutionUseCase.getObject().handle(new UpdateStepExecutionCommand(
                    grant.stepExecutionId(), List.of(),
                    "Lock '" + grant.lockName() + "' on '" + grant.lockKey() + "' " + how,
                    StepExecutionStatus.COMPLETED));
        } else {
            // Process-level waiter: step it over so its gate re-acquires (now the holder) and runs, or its rollback does.
            goOn(grant.processId());
        }
        // As it was granted: that is what the store remembers, also when another step of the process took it.
        lockService.woken(granted);
    }

    /** Which processes cannot be opened now; absent in hand-built instances (tests). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.services.UnreadableProcesses unreadable;

    private boolean cannotBeOpened(String processId) {
        return unreadable != null && !unreadable.canRead(processId);
    }

    /**
     * Whether a process that holds a lock may not have been told that it was given it: it has a LOCK step parked,
     * it runs under a {@code processLock}, whose queue leaves no trace in the process, or its rollback has a
     * compensation to start. Moving one that did know ({@link #goOn}) changes nothing.
     */
    public boolean mayNotKnowItHasItsLock(String processId) {
        if (cannotBeOpened(processId)) {
            return false;
        }
        var stepExecutions = stepExecutionRepository.findByProcessId(processId);
        return stepExecutions.stream().anyMatch(se -> StepExecutionStatus.WAITING_ON_LOCK.equals(se.getStatus()))
                || undoingToStart(processId, stepExecutions) != null
                || processRepository.findById(processId)
                        .filter(process -> process.getStatus() == ProcessStatus.PENDING
                                || process.getStatus() == ProcessStatus.RUNNING)
                        .map(process -> processLockOf(process) != null).orElse(false);
    }

    /**
     * Whether a failed process has a compensation to start, and this lock is one it waits for: it has those that
     * its flow takes before ({@link #locksToTakeNow}). Given one it is to take later, or not at all, it lets it go: with that one in hand while
     * it waits for an earlier one, it could be what the holder of that one waits for.
     */
    private boolean rollbackWaitsFor(LockService.Grant grant) {
        var stepExecutions = stepExecutionRepository.findByProcessId(grant.processId());
        var decision = undoingToStart(grant.processId(), stepExecutions);
        if (decision == null) {
            return false;
        }
        var process = processRepository.findById(grant.processId()).orElseThrow();
        if (!decision.units().isEmpty() && !ranUnderALock(decision.units().get(0).getStepId(), process, stepExecutions)) {
            return false;
        }
        var held = lockService.heldBy(grant.processId());
        var locks = locksToUndoUnder(process, stepExecutions);
        var granted = new NamedLock(grant.lockName(), grant.lockKey(), false);
        var has = locks.stream().filter(lock -> !lock.equals(granted)
                && held.contains(new LockService.Held(lock.name(), lock.key()))).collect(java.util.stream.Collectors.toSet());
        return locksToTakeNow(process, stepExecutions, locks, has).contains(granted);
    }

    /** Whether the step a lock was granted to ended, or was reset, without it. A completed one already took it. */
    private boolean noLongerWaits(LockService.Grant grant) {
        return stepExecutionRepository.findById(grant.stepExecutionId())
                .map(StepExecution::getStatus)
                .map(status -> status == StepExecutionStatus.CANCELLED || status == StepExecutionStatus.ERROR
                        || status == StepExecutionStatus.TIMEOUT)
                .orElse(false);
    }

    /** Whether the granted process is in a critical section of that lock, which it can only be in while it holds it. */
    private boolean isInsideAlready(LockService.Grant grant) {
        var process = processRepository.findById(grant.processId()).orElse(null);
        return process != null && stillNeedsItsLocks(process.getId())
                && LockSections.open(process, stepExecutionRepository.findByProcess(process)).stream()
                        .filter(lock -> lock.getStatus() == StepExecutionStatus.COMPLETED)
                        .anyMatch(lock -> {
                            var step = pojoFromJson(lock.getStepJson(), Step.class);
                            return grant.lockName().equals(LockSections.nameOf(step, lock))
                                    && grant.lockKey().equals(LockSections.keyOf(step, lock, process));
                        });
    }

    /** Another LOCK step of the granted process parked on the same lock, or null. */
    private String anotherWaitingStep(LockService.Grant grant) {
        var process = processRepository.findById(grant.processId()).orElse(null);
        if (process == null) {
            return null;
        }
        for (var stepExecution : stepExecutionRepository.findByProcessId(grant.processId())) {
            if (!StepExecutionStatus.WAITING_ON_LOCK.equals(stepExecution.getStatus())) {
                continue;
            }
            var step = pojoFromJson(stepExecution.getStepJson(), Step.class);
            if (grant.lockName().equals(lockName(step, stepExecution))
                    && grant.lockKey().equals(waitedKey(step, stepExecution, process))) {
                return stepExecution.id();
            }
        }
        return null;
    }

    /**
     * Whether this process may proceed under its definition's process-level lock: true if it holds
     * the lock (or the definition declares none), false if it was parked in the queue and must wait.
     * Reentrant — a process already holding the lock re-acquires it — so this is safe to call on
     * every step-over.
     */
    private boolean holdsProcessLockOrParks(Process process) {
        // Only an active instance is gated; a paused/cancelled/terminal one is handled elsewhere and
        // its lock is freed by the terminal-state releaseAll.
        if (process.getStatus() != ProcessStatus.RUNNING && process.getStatus() != ProcessStatus.PENDING) {
            return true;
        }
        var lock = processLockOf(process);
        if (lock == null) {
            return true;
        }
        if (lock.key().length() > lockService.maxKeyLength()) {
            // Not unserialized, as in processLockOf: this key says who must wait for whom, and the store cannot hold it.
            failOnItsLockKey(process, lock.key());
            return false;
        }
        var acquired = lockService.acquire(lock.name(), lock.key(), process.getId(), null) == LockService.Outcome.ACQUIRED;
        if (acquired && lock.holdsOnError()) {
            // Running again after a failure that kept its locks (retried, completed by hand): they get a lease.
            lockService.unpin(process.getId());
        }
        return acquired;
    }

    private record NamedLock(String name, String key, boolean holdsOnError) {
    }

    /** The process-level lock this process runs under; null when there is none to take. */
    private static NamedLock processLockOf(Process process) {
        var json = process.getWorkflowDefinitionJson();
        if (json == null || json.isBlank()) {
            return null; // no definition snapshot (e.g. test fixtures) — nothing to gate on
        }
        WorkflowDefinition definition;
        try {
            definition = pojoFromJson(json, WorkflowDefinition.class);
        } catch (Exception e) {
            return null; // an unreadable snapshot must not wedge the process
        }
        var processLock = definition.processLock();
        if (processLock == null) {
            return null;
        }
        var key = LockKeyResolver.resolveExpression(processLock.key(), process,
                "processLock key '" + processLock.key() + "' for definition " + process.getWorkflowDefinitionId());
        if (key == null) {
            // A key that will not evaluate cannot serialize anything; run rather than park forever.
            log.warn("processLock key '{}' for process {} could not be evaluated; running unserialized",
                    processLock.key(), process.getId());
            return null;
        }
        return new NamedLock(processLock.resolvedName(process.getWorkflowDefinitionId()), key, processLock.holdsOnError());
    }

    private String tooLong(String key) {
        return key.length() + " characters long, over the " + lockService.maxKeyLength() + " character limit ("
                + key.substring(0, 80) + "…)";
    }

    private void failOnItsLockKey(Process process, String key) {
        if (logMessageRepository != null) {
            logMessageRepository.save(new io.mateu.workflow.domain.aggregates.LogMessage(
                    java.util.UUID.randomUUID().toString(), io.mateu.workflow.time.EngineClock.now(), process.getId(),
                    null, io.mateu.workflow.dtos.MessageType.Error.name(),
                    "The process cannot start: its processLock key is " + tooLong(key) + ".", "system"));
        }
        var failed = process.withStatus(ProcessStatus.ERROR).withFinished(io.mateu.workflow.time.EngineClock.now());
        processRepository.save(failed);
        workflowMetrics.processErrored(failed.getWorkflowDefinitionId(), WorkflowMetrics.durationOf(failed));
        notifyParentStepService.processReachedTerminalStatus(failed);
        recordProcessTraceService.processReachedTerminalStatus(failed);
    }

    /** Whether the process's definition keeps its locks while it waits in ERROR for an operator. */
    private static boolean holdsLocksOnError(Process process) {
        var json = process.getWorkflowDefinitionJson();
        if (json == null || json.isBlank()) {
            return false;
        }
        try {
            var processLock = pojoFromJson(json, WorkflowDefinition.class).processLock();
            return processLock != null && processLock.holdsOnError();
        } catch (Exception e) {
            return false;
        }
    }

}
