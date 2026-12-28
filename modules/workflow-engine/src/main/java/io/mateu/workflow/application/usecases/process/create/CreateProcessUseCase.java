package io.mateu.workflow.application.usecases.process.create;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.UnknownWorkflowDefinitionException;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import io.mateu.workflow.security.FlowAuthorizationService;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionCommand;
import io.mateu.workflow.application.usecases.stepexecution.update.UpdateStepExecutionUseCase;
import io.mateu.workflow.domain.aggregates.BusinessKeyPolicy;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.services.StepTimeoutDefaults;
import io.mateu.workflow.application.usecases.process.parentnotify.ChildProcesses;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

@Service
@RequiredArgsConstructor
@Slf4j
public class CreateProcessUseCase {

    final ProcessRepository processRepository;
    final WorkflowDefinitionRepository workflowDefinitionRepository;
    final StepExecutionRepository stepExecutionRepository;
    final WorkflowMetrics workflowMetrics;
    // ObjectProvider, like NotifyParentStepService: the step-update pipeline reaches process
    // creation, so a direct dependency would close an injection cycle.
    final ObjectProvider<UpdateStepExecutionUseCase> updateStepExecutionUseCase;
    final ObjectProvider<io.mateu.workflow.application.services.ProcessTrace> processTrace;
    // A provider: cancelling a holder (businessKeyPolicy terminateRunning) reaches back into the step pipeline.
    final ObjectProvider<io.mateu.workflow.application.usecases.process.cancel.CancelProcessUseCase> cancelProcessUseCase;
    final io.mateu.workflow.application.out.ProcessLockService processLockService;

    /** Tells a parent step again of a child that had ended. Optional, so hand-built instances (tests) still compile. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    ObjectProvider<io.mateu.workflow.application.usecases.process.parentnotify.NotifyParentStepService> notifyParentStepService;

    /**
     * Whether a process created with a caller's W3C trace context joins that trace. On by default:
     * it changes nothing for a caller that sends no context, and a caller that sends one is asking
     * for exactly this. Off, every process keeps the trace derived from its id, as before.
     */
    /**
     * The caller's claims kept on the process's initiator, beyond its subject, roles and scopes (comma
     * separated). Empty by default: whatever is listed is stored on every process and sent to every worker.
     */
    @org.springframework.beans.factory.annotation.Value("${workflow.security.context.claims:}")
    List<String> initiatorClaims = List.of();

    @org.springframework.beans.factory.annotation.Value("${workflow.tracing.join-caller-trace:true}")
    boolean joinCallerTrace = true;

    /**
     * Fallback timeout, in milliseconds, for ACTION and RULE steps that declare none. Zero — the
     * default — leaves them with no deadline, which means a lost dispatch or a lost worker reply
     * stops that process permanently and invisibly. See {@link StepTimeoutDefaults}.
     */
    @org.springframework.beans.factory.annotation.Value("${workflow.default-step-timeout-ms:0}")
    long defaultStepTimeoutMillis;

    /**
     * How deeply PROCESS steps may nest — a parent's child's child, and so on. Reaching it refuses
     * the next child and fails the PROCESS step that asked for it.
     *
     * <p>This is the only thing standing between the engine and a recursive definition.
     * {@code checkInvariants} refuses a workflow that names <em>itself</em> as its child, which
     * catches the obvious spelling and none of the others: A starting B starting A validates
     * cleanly, because neither definition can see the other, and each generation starts the next
     * for as long as the database will take rows. A depth limit needs no cross-definition
     * knowledge, and it also catches the case a static check never could — a chain assembled at
     * runtime through dynamically injected steps.
     *
     * <p>Twenty is far past any modelled hierarchy and far short of trouble.
     */
    @org.springframework.beans.factory.annotation.Value("${workflow.max-process-depth:20}")
    int maxProcessDepth;

    /**
     * Whether a definition's {@code requiredScopes}/{@code requiredRoles} are enforced.
     *
     * <p>Off by default, and it has to be: the requirements are declarative and a deployment that has
     * never configured an identity would have every restricted definition refused the moment it
     * upgraded. On, the rule is fail-closed — a caller nobody could identify holds nothing, so a
     * definition that requires anything refuses them.
     */
    @org.springframework.beans.factory.annotation.Value("${workflow.security.flow-authorization.enabled:false}")
    boolean flowAuthorizationEnabled;

    /** Refuses values that only look encrypted; absent in hand-built instances (tests). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.services.VariableProtection protection;

    public void handle(CreateProcessCommand command) {
        if (protection != null && command.parentStepExecutionId() == null && command.continuedFromProcessId() == null) {
            protection.refuseUnreadable(command.variables());
        }
        if (isAPROCESSStepsChild(command) && command.continuedFromProcessId() == null) {
            // Under the parent's lock: whether the step still waits for this child, and the child's
            // creation, are one unit against everything that moves the parent. A cancel of the parent
            // either ran first — the step is CANCELLED and no child is started — or runs after, and its
            // cascade finds the child. Checked outside it, the cancel could land in between and leave
            // the child running for a parent that is gone.
            var parentProcessId = stepExecutionRepository.findById(command.parentStepExecutionId())
                    .map(StepExecution::getProcessId).orElse(null);
            Runnable start = () -> {
                var child = childToStart(command);
                if (child != null) {
                    createChild(child);
                }
            };
            if (parentProcessId == null) {
                start.run();
            } else {
                io.mateu.workflow.application.out.ProcessLockService.runExclusivelyOrThrow(processLockService,
                        parentProcessId, start);
            }
            return;
        }
        create(command);
    }

    /**
     * {@link #create}, for the child of a PROCESS step: a child that cannot be started fails the step
     * that asked for it — for good, the next attempt would ask for the same — instead of leaving it
     * PENDING on a child that will never exist. The definition is unknown (a step injected at run time
     * names one that is not deployed), or it is disabled or archived and accepts no new instances.
     */
    private void createChild(CreateProcessCommand command) {
        String notStarted;
        try {
            notStarted = create(command);
        } catch (UnknownWorkflowDefinitionException unknown) {
            log.error("PROCESS step execution {} names workflow definition '{}', which does not exist",
                    command.parentStepExecutionId(), command.workflowDefinitionId());
            notStarted = "it does not exist";
        }
        if (notStarted != null) {
            updateStepExecutionUseCase.getObject().handle(new UpdateStepExecutionCommand(
                    command.parentStepExecutionId(), List.of(),
                    "Child process not started: workflow '" + command.workflowDefinitionId() + "' " + notStarted + ".",
                    io.mateu.workflow.domain.aggregates.StepExecutionStatus.ERROR, true, null, null, false, null));
        }
    }

    /** @return null when the process was created or the request was a duplicate; else why a definition refused it */
    private String create(CreateProcessCommand command) {
        // Idempotency: a redelivered creation event carries the same processId and/or
        // businessKey — skip silently instead of creating a duplicate process.
        if (command.processId() != null && !command.processId().isBlank()) {
            if (processRepository.findById(command.processId()).isPresent()) {
                log.warn("Process with process Id '{}' already exists, ignoring duplicate creation request",
                        command.processId());
                return null;
            }
        }
        // A key held by a run that may hand it over (businessKeyPolicy, CONTINUE_AS_NEW) is only looked at here:
        // the holder is cancelled and its key released further down, once nothing can refuse this creation any
        // more — a start that is refused must leave the run that holds the key exactly as it was.
        Process keyHolder = null;
        if (command.businessKey() != null && !command.businessKey().isBlank()) {
            keyHolder = processRepository.findByBusinessKey(command.businessKey()).orElse(null);
            if (keyHolder != null && !mayTakeKeyFrom(command, keyHolder)) {
                log.warn("Process with business key '{}' already exists, ignoring duplicate creation request",
                        command.businessKey());
                return null;
            }
        }

        // A child of a child of a child…: refuse before creating anything, and fail the PROCESS
        // step that asked, so a recursive definition surfaces as one failed step instead of as an
        // unbounded fan-out. See maxProcessDepth.
        if (command.parentStepExecutionId() != null && !command.parentStepExecutionId().isBlank()
                && ancestorCount(command.parentStepExecutionId()) >= maxProcessDepth) {
            log.error("Refusing to create a child process of workflow definition '{}' for business key"
                            + " '{}': it would nest more than {} levels deep, which a recursive"
                            + " definition is the usual cause of",
                    command.workflowDefinitionId(), command.businessKey(), maxProcessDepth);
            updateStepExecutionUseCase.getObject().handle(new UpdateStepExecutionCommand(
                    command.parentStepExecutionId(),
                    List.of(),
                    "Child process not started: workflow '" + command.workflowDefinitionId()
                            + "' would nest more than " + maxProcessDepth + " levels deep."
                            + " Check for a cycle between PROCESS steps.",
                    io.mateu.workflow.domain.aggregates.StepExecutionStatus.ERROR));
            return null;
        }

        // The fallback timeout is applied here, at the one moment a definition becomes a
        // process, and nowhere else. Both copies this method freezes — the step's stepJson and
        // the process's definition snapshot — then carry it, while the stored definition the UI
        // reads and writes back stays exactly as its author wrote it. Applying it in the
        // repository instead would let an editor round-trip bake the default in permanently.
        var workflowDefinition = StepTimeoutDefaults.applyTo(
                command.definition() != null ? command.definition()
                        : embeddedDefinition(command)
                        .or(() -> workflowDefinitionRepository.findById(command.workflowDefinitionId()))
                        .orElseThrow(() -> new UnknownWorkflowDefinitionException(command.workflowDefinitionId())),
                defaultStepTimeoutMillis);

        // A disabled workflow accepts no new instances — which the cron scheduler already
        // honoured and this path did not, so anything creating a process directly (the UI, an
        // upstream event, MCP) walked straight past it. Either source can say no: an operator
        // taking it out of service, or the definition itself declaring that it is not to run.
        if (!workflowDefinition.status().accceptsNewInstances()) {
            log.warn("Workflow definition '{}' is {} — process creation for business key '{}' ignored",
                    workflowDefinition.id(), workflowDefinition.status(), command.businessKey());
            return "is " + workflowDefinition.status() + " and accepts no new instances";
        }

        // Who may start this. Checked here rather than at each door because there are four of them —
        // the UI, an upstream record, an MCP call, the cron scheduler — and a rule enforced in four
        // places is a rule that holds in three of them after the fifth door is added.
        refuseIfCallerMayNotStart(workflowDefinition, command);
        // Nothing refuses past this point: the key passes to the new run, which is created next. The key stays
        // UNIQUE in the store, held by one run at a time.
        if (keyHolder != null) {
            takeKeyFrom(command, keyHolder);
        }
        AtomicInteger position = new AtomicInteger(1);
        var stepExecutions = workflowDefinition.steps().stream()
                .map(step -> StepExecution.create(workflowDefinition.runtimeStep(step), command.processId(), position.getAndIncrement())).toList();

        var saved = new java.util.ArrayList<String>();
        try {
            stepExecutions.forEach(stepExecution -> {
                saved.add(stepExecution.getId());
                stepExecutionRepository.save(stepExecution);
            });
        } catch (RuntimeException e) {
            removeStepsWithoutProcess(command.processId(), saved, e);
            throw e;
        }

        var process = Process
                .create(
                        command.processId(),
                        workflowDefinition,
                        command.businessKey(),
                        command.variables() != null?command.variables(): List.of(),
                        command.parentStepExecutionId()
                );
        String initiatingActor = command.caller() == null ? null : command.caller().subject();
        var initiator = io.mateu.workflow.security.Initiator.of(command.caller(), initiatorClaims);
        // The engine starting on someone's behalf (an event trigger whose authcontext was verified): them. From
        // any other caller the field means nothing.
        if (io.mateu.workflow.security.AuthorizationContext.isSystem(command.caller()) && command.onBehalfOf() != null) {
            var behalf = command.onBehalfOf();
            initiator = new io.mateu.workflow.security.Initiator(behalf.type(), behalf.subject(), behalf.roles(),
                    behalf.scopes(), io.mateu.workflow.security.Initiator.allowed(behalf.claims(), initiatorClaims));
            initiatingActor = behalf.subject();
        }
        var parentExecution = command.parentStepExecutionId() == null ? null
                : stepExecutionRepository.findById(command.parentStepExecutionId()).orElse(null);
        var origin = parentExecution == null ? null
                : processRepository.findById(parentExecution.getProcessId()).orElse(null);
        if (command.parentStepExecutionId() != null)
            initiatingActor = origin == null ? null : origin.getInitiatingActor();
        if (origin == null && command.continuedFromProcessId() != null)
            origin = processRepository.findById(command.continuedFromProcessId()).orElse(null);
        boolean testRun = command.testRun() || origin != null && origin.isTestRun();
        String testDigest = command.testRunRequestDigest() != null ? command.testRunRequestDigest()
                : origin == null ? null : origin.getTestRunRequestDigest();
        if (origin != null && origin.isTestRun()) initiatingActor = origin.getInitiatingActor();
        // A sub-process, a CONTINUE_AS_NEW run and a test run run for whoever their origin ran for: the
        // engine starts them (caller SYSTEM), but on that person's behalf.
        if (origin != null && (command.parentStepExecutionId() != null || command.continuedFromProcessId() != null
                || origin.isTestRun())) {
            initiator = origin.getInitiator();
            if (command.continuedFromProcessId() != null && command.parentStepExecutionId() == null)
                initiatingActor = origin.getInitiatingActor();
        }
        if (initiator != null && initiatingActor == null) initiatingActor = initiator.subject();
        var creationEvents = process.popEvents();
        process = process.withInitiatingActor(initiatingActor).withInitiator(initiator).withTestRun(testRun)
                .withTestRunRequestDigest(testDigest);
        if (parentExecution != null && origin != null) {
            process = process.withInheritedBusinessKey(inheritedBusinessKey(parentExecution, origin))
                    .withStructuredVariables(structuredVariables(parentExecution, origin));
        }
        creationEvents.forEach(process::send);
        if (workflowDefinition.paused()) {
            // Born paused: creation is deliberately still accepted while the definition is
            // paused (cron included), but nothing may start — the orchestration gate holds
            // everything until the definition (or the process) is resumed. The @With copies
            // start with an empty event list, so carry the ProcessCreated event over.
            var events = process.popEvents();
            process = process.withStatus(ProcessStatus.PAUSED).withPausedAt(EngineClock.now());
            events.forEach(process::send);
            log.info("Workflow definition '{}' is paused — process {} created PAUSED",
                    workflowDefinition.id(), process.getId());
        }
        // After any @With copy above, which would not carry it.
        if (command.continuedFromProcessId() != null) {
            process.continues(command.continuedFromProcessId());
        }
        try {
            processRepository.save(process);
        } catch (RuntimeException e) {
            removeStepsWithoutProcess(process.getId(), saved, e);
            throw e;
        }

        // Joined before anything reads the process's anchor: the step-over this creation triggers
        // must continue the caller's trace, not the derived one.
        if (joinCallerTrace && command.traceContext() != null && processTrace != null) {
            var trace = processTrace.getIfAvailable();
            if (trace != null) {
                trace.join(process.getId(), command.traceContext());
            }
        }

        workflowMetrics.processStarted(command.workflowDefinitionId());

        // enviar evento proceso creado (para step over)

        return null;
    }

    /**
     * The process could not be stored (another start took its business key first): its steps, stored before it, go
     * too. A database transaction does that by itself. Left alone when the process is there — it was stored, and
     * what failed is what came after — or when that cannot be told.
     */
    private void removeStepsWithoutProcess(String processId, List<String> stepExecutionIds, RuntimeException failure) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            return;
        }
        try {
            if (processRepository.findById(processId).isEmpty()) {
                stepExecutionRepository.deleteAllById(stepExecutionIds);
            }
        } catch (RuntimeException e) {
            failure.addSuppressed(e);
        }
    }

    /**
     * Whether {@code holder}'s business key may be reused by this creation (false: it may not — the creation
     * collapses into the holder, as it always did). Decides only; {@link #takeKeyFrom} acts.
     *
     * <ul>
     *   <li>A CONTINUE_AS_NEW continues its own run: always reused.</li>
     *   <li>A key held by another definition's process is never reused.</li>
     *   <li>Neither is the key of a scheduled start: it names one occurrence of one schedule, and a second
     *       request for it is that occurrence fired again — by another replica, whose scan does not know
     *       what this one's fired — never a new run. Under {@code terminateRunning} each replica cancelled
     *       the run the other had just started; under the {@code allowAfter…} policies a short run ran
     *       once per replica.</li>
     *   <li>Otherwise the definition's {@code businessKeyPolicy} decides (see {@link BusinessKeyPolicy}).</li>
     * </ul>
     */
    private boolean mayTakeKeyFrom(CreateProcessCommand command, Process holder) {
        if (command.continuedFromProcessId() != null) {
            return holder.getId().equals(command.continuedFromProcessId());
        }
        if (!java.util.Objects.equals(holder.getWorkflowDefinitionId(), command.workflowDefinitionId())) {
            return false;
        }
        if (AuthorizationContext.isSystem(command.caller()) && io.mateu.workflow.domain.aggregates.Schedule
                .isScheduledStartKey(command.workflowDefinitionId(), command.businessKey())) {
            return false;
        }
        var definition = keyPolicyDefinition(command);
        return definition != null
                && definition.keyPolicy().decide(holder.getStatus(), rollingBack(holder)) != BusinessKeyPolicy.Decision.KEEP;
    }

    /**
     * Hands {@code holder}'s business key over to the run about to be created: {@code terminateRunning} cancels
     * a running holder first. Called only after every check that can refuse the creation has passed.
     */
    private void takeKeyFrom(CreateProcessCommand command, Process holder) {
        var definition = command.continuedFromProcessId() != null ? null : keyPolicyDefinition(command);
        if (definition != null) {
            var policy = definition.keyPolicy();
            if (policy.decide(holder.getStatus(), rollingBack(holder)) == BusinessKeyPolicy.Decision.TERMINATE_AND_REUSE) {
                log.info("Business key '{}' of workflow '{}' is held by running process {}: cancelled for a new run"
                        + " (businessKeyPolicy terminateRunning)", command.businessKey(), definition.id(), holder.getId());
                cancelProcessUseCase.getObject().handle(
                        new io.mateu.workflow.application.usecases.process.cancel.CancelProcessCommand(holder.getId()));
            } else {
                log.info("Business key '{}' of workflow '{}' passes from {} process {} to a new run"
                                + " (businessKeyPolicy {})", command.businessKey(), definition.id(), holder.getStatus(),
                        holder.getId(), policy.text());
            }
            workflowMetrics.businessKeyReused(definition.id(), policy.text());
        }
        processRepository.releaseBusinessKey(holder.getId());
    }

    private boolean rollingBack(Process holder) {
        return io.mateu.workflow.application.usecases.process.operate.ProcessOperationRules.rollingBack(holder,
                stepExecutionRepository.findByProcess(holder));
    }

    private io.mateu.workflow.domain.aggregates.WorkflowDefinition keyPolicyDefinition(CreateProcessCommand command) {
        return command.definition() != null ? command.definition()
                : workflowDefinitionRepository.findById(command.workflowDefinitionId()).orElse(null);
    }

    /**
     * How many processes stand between this one and a top-level start, walking parent step
     * execution to owning process and up again. Bounded by the limit itself: the answer is only
     * ever compared against it, so there is no reason to walk a chain further than that — and a
     * parent chain that somehow looped would otherwise walk for ever.
     */
    /**
     * The definition's flow-authorization gate.
     *
     * <p><b>Only caller-originated creations are judged.</b> A child spawned by a PROCESS step and a
     * run started by cron are the engine acting on its own behalf, not somebody asking for something:
     * re-judging them would mean a scheduled definition could never run (the scheduler holds no
     * scopes) and a modelled child could never be spawned, which is not authorization, it is
     * breakage. What governs those is who was allowed to author the definition in the first place.
     *
     * @throws FlowAuthorizationDeniedException if the caller is missing anything the definition requires
     */
    private void refuseIfCallerMayNotStart(
            io.mateu.workflow.domain.aggregates.WorkflowDefinition definition, CreateProcessCommand command) {
        boolean namespaces = namespaceAccess != null && namespaceAccess.policy().enabled();
        if (!flowAuthorizationEnabled && !namespaces) {
            return;
        }
        // By identity: a resolved caller whose subject is "system" is not the engine.
        var engineOriginated = AuthorizationContext.isSystem(command.caller()) || isTheChildOfItsParentStep(command);
        if (engineOriginated) {
            return;
        }
        if (namespaces) {
            namespaceAccess.refuseIfHidden(definition, command.caller(), "start workflow '" + definition.id() + "'");
        }
        if (flowAuthorizationEnabled) {
            refuseIfCallerMayNotStart(definition, command.caller(), command.businessKey());
        }
    }

    /** Namespace isolation (workflow.security.namespaces.enabled); absent in hand-built instances (tests): off. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.services.NamespaceAccess namespaceAccess;

    /**
     * Whether this creation is the child a PROCESS step asked for — the only thing a
     * {@code parentStepExecutionId} exempts from the gate. The field arrives in a record anybody able to write
     * to the upstream topic can fill in, so it is believed only when it checks out: the step execution exists,
     * is a PROCESS step of a process that has not ended, the key is one of that step's child keys, and the
     * workflow is the one the step runs. Anything else is a caller's start and is judged as one.
     */
    private boolean isTheChildOfItsParentStep(CreateProcessCommand command) {
        var parentStepExecutionId = command.parentStepExecutionId();
        if (parentStepExecutionId == null || parentStepExecutionId.isBlank() || command.businessKey() == null) {
            return false;
        }
        var firstKey = ChildProcesses.firstKey(parentStepExecutionId);
        if (!command.businessKey().equals(firstKey) && !command.businessKey().startsWith(firstKey + "#")) {
            return false;
        }
        var parentExecution = stepExecutionRepository.findById(parentStepExecutionId).orElse(null);
        if (parentExecution == null) {
            return false;
        }
        var step = parentStep(parentExecution);
        if (step == null || !io.mateu.workflow.domain.aggregates.StepType.PROCESS.equals(step.type())) {
            return false;
        }
        var parent = processRepository.findById(parentExecution.getProcessId()).orElse(null);
        if (parent == null || ENDED.contains(parent.getStatus())) {
            return false;
        }
        return java.util.Objects.equals(command.workflowDefinitionId(),
                io.mateu.workflow.domain.services.EmbeddedProcessDefinitions
                        .childDefinitionIdOf(parent.getWorkflowDefinitionId(), step));
    }

    /** A process in one of these starts no child any more. */
    private static final java.util.Set<ProcessStatus> ENDED = java.util.EnumSet.of(ProcessStatus.COMPLETED,
            ProcessStatus.CANCELLED, ProcessStatus.COMPENSATED, ProcessStatus.COMPENSATION_FAILED);

    /**
     * The check itself, shared with every door that sets up a start the engine will later make on its
     * own behalf — a schedule, an event trigger, a schedule's run-now: whoever creates or edits one must
     * be allowed to start its workflow, or SYSTEM would start it for them.
     *
     * @param context what is being judged, for the log (a business key, a schedule id…)
     * @throws FlowAuthorizationDeniedException if the caller is missing anything the definition requires
     */
    /** A creation a PROCESS step asked for, under the deterministic key of its first child. */
    /**
     * The definition of a child whose PROCESS step writes its workflow in line (see
     * {@link io.mateu.workflow.domain.services.EmbeddedProcessDefinitions}), built from the parent
     * process's snapshot — empty for every other creation.
     *
     * <p>Only the step that owns the body can ask for it: the request must come from that PROCESS step
     * execution, under one of its child keys, and name the id its body becomes. Anything else — an
     * upstream record naming {@code booking.rooms}, the console, MCP — goes to the repository, which
     * holds no such definition, and is refused as unknown. That is what keeps an inline body from being
     * started on its own.
     */
    private java.util.Optional<io.mateu.workflow.domain.aggregates.WorkflowDefinition> embeddedDefinition(
            CreateProcessCommand command) {
        var parentStepExecutionId = command.parentStepExecutionId();
        if (parentStepExecutionId == null || parentStepExecutionId.isBlank() || command.businessKey() == null
                || !command.businessKey().startsWith(ChildProcesses.firstKey(parentStepExecutionId))) {
            return java.util.Optional.empty();
        }
        var parentExecution = stepExecutionRepository.findById(parentStepExecutionId).orElse(null);
        if (parentExecution == null || parentExecution.getStepJson() == null) {
            return java.util.Optional.empty();
        }
        var step = io.mateu.core.infra.JsonSerializer.pojoFromJson(parentExecution.getStepJson(),
                io.mateu.workflow.domain.aggregates.Step.class);
        if (!io.mateu.workflow.domain.services.EmbeddedProcessDefinitions.isInlineProcess(step)) {
            return java.util.Optional.empty();
        }
        var parentProcess = processRepository.findById(parentExecution.getProcessId()).orElse(null);
        if (parentProcess == null) {
            return java.util.Optional.empty();
        }
        var parentDefinition = parentProcess.getWorkflowDefinitionJson() == null ? null
                : io.mateu.core.infra.JsonSerializer.pojoFromJson(parentProcess.getWorkflowDefinitionJson(),
                        io.mateu.workflow.domain.aggregates.WorkflowDefinition.class);
        if (parentDefinition == null) {
            return java.util.Optional.empty();
        }
        var embedded = io.mateu.workflow.domain.services.EmbeddedProcessDefinitions.of(parentDefinition, step);
        if (!embedded.id().equals(command.workflowDefinitionId())) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(embedded);
    }

    /**
     * The business key a child's templates and guards read as {@code businessKey}: for a child an inline
     * body became, the one its parent reads (the owner's — a body is part of its parent's definition, so
     * {@code ${businessKey}} in it means what it means next to it); null — its own — for a named child.
     */
    private static String inheritedBusinessKey(StepExecution parentExecution, Process parent) {
        var step = parentStep(parentExecution);
        return io.mateu.workflow.domain.services.EmbeddedProcessDefinitions.isInlineProcess(step)
                ? parent.templateBusinessKey() : null;
    }

    /**
     * The variables a child reads as structure: those its parent did (they reach it as variables too), and,
     * for the child of one forEach item, the iteration's {@code as} and {@code indexAs} — which arrive as
     * process variables, strings, and would otherwise leave {@code ${room.number}} empty. Null for none.
     */
    private static String structuredVariables(StepExecution parentExecution, Process parent) {
        var names = new java.util.LinkedHashSet<>(parent.structuredVariableNames());
        var step = parentStep(parentExecution);
        if (parentExecution.getParentExecutionId() != null && step != null && step.forEach() != null) {
            names.add(step.forEach().itemVariable());
            names.add(step.forEach().indexVariable());
        }
        return names.isEmpty() ? null : String.join(",", names);
    }

    private static io.mateu.workflow.domain.aggregates.Step parentStep(StepExecution parentExecution) {
        return parentExecution.getStepJson() == null ? null : io.mateu.core.infra.JsonSerializer.pojoFromJson(
                parentExecution.getStepJson(), io.mateu.workflow.domain.aggregates.Step.class);
    }

    private static boolean isAPROCESSStepsChild(CreateProcessCommand command) {
        return command.parentStepExecutionId() != null && !command.parentStepExecutionId().isBlank()
                && ChildProcesses.firstKey(command.parentStepExecutionId()).equals(command.businessKey());
    }

    /**
     * Which child, if any, a PROCESS step's creation request should start — null for none.
     *
     * <p>Plain business-key dedupe is not enough here. A PROCESS step that runs its child again (it
     * retries after the child failed, an operator retries it, the process restarts) asks under the
     * same key as the first time, and dedupe matched it to the child that already finished and
     * dropped it — leaving the parent step PENDING, and the parent RUNNING, forever. So:
     * <ul>
     *   <li>no child yet: start the first one, under {@code parent:<id>} — unless the step has already
     *       left its wait (its process was cancelled before this request was handled), which makes the
     *       request stale: start nothing;</li>
     *   <li>a child still in flight — or failed and still rolling back, which is not ended yet: this is
     *       a redelivery, or a retry after a timeout, which re-attaches to that child — start nothing;</li>
     *   <li>every child finished and the parent step is waiting again: run the child afresh, under
     *       the next key ({@code parent:<id>#2}, …). A parent step that is not waiting (it already
     *       took the child's outcome) makes this a stale redelivery — start nothing.</li>
     * </ul>
     */
    private CreateProcessCommand childToStart(CreateProcessCommand command) {
        var parentStepExecutionId = command.parentStepExecutionId();
        var children = ChildProcesses.of(processRepository, parentStepExecutionId);
        var parentStep = stepExecutionRepository.findById(parentStepExecutionId).orElse(null);
        var waiting = parentStep != null
                && io.mateu.workflow.domain.aggregates.StepExecutionStatus.PENDING.equals(parentStep.getStatus());
        if (children.isEmpty()) {
            if (parentStep != null && !waiting) {
                // The step left its wait before its child was created — its process was cancelled, the
                // step was completed by hand or timed out: a child started now would run for nobody.
                log.info("PROCESS step execution {} is {} — not starting the child process it asked for",
                        parentStepExecutionId, parentStep.getStatus());
                return null;
            }
            return command;
        }
        // Still in flight, or failed and still rolling back: ERROR is not that child's end. An earlier child that
        // undoes something it was told late is history to the step, which would never hear of its end.
        var last = children.get(children.size() - 1);
        var live = children.stream().filter(child -> child == last
                ? !ChildProcesses.hasEnded(child, stepExecutionRepository) : !ChildProcesses.isFinished(child)).findFirst();
        if (live.isPresent()) {
            log.info("PROCESS step execution {} already has child process {} in flight — not starting another",
                    parentStepExecutionId, live.get().getId());
            return null;
        }
        if (!waiting) {
            log.warn("Process with business key '{}' already exists, ignoring duplicate creation request",
                    command.businessKey());
            return null;
        }
        var parentNotifier = notifyParentStepService == null ? null : notifyParentStepService.getIfAvailable();
        if (parentNotifier != null && last.getFinished() != null && parentStep.getStartedAt() != null
                && last.getFinished().isAfter(parentStep.getStartedAt())) {
            // It ended after the step started this run, so it is this run's child: the request is a redelivery, and
            // the step still waits because telling it was cut short. Another child would do the work twice.
            parentNotifier.processHadReachedTerminalStatus(last);
            return null;
        }
        var key = ChildProcesses.key(parentStepExecutionId, children.size() + 1);
        log.info("PROCESS step execution {} runs its child again as '{}' (the previous one ended {})",
                parentStepExecutionId, key, children.get(children.size() - 1).getStatus());
        return new CreateProcessCommand(command.processId(), command.workflowDefinitionId(), key,
                command.variables(), parentStepExecutionId, command.caller(), command.traceContext());
    }

    public static void refuseIfCallerMayNotStart(io.mateu.workflow.domain.aggregates.WorkflowDefinition definition,
                                                 AuthorizationContext caller, String context) {
        var decision = FlowAuthorizationService.authorize(
                caller, definition.requiredScopes(), definition.requiredRoles());
        if (!decision.allowed()) {
            log.warn("Refused to start workflow definition '{}' ({}): caller '{}' is"
                            + " missing scopes {} and roles {}",
                    definition.id(), context,
                    caller == null ? null : caller.subject(),
                    decision.missingScopes(), decision.missingRoles());
            throw FlowAuthorizationDeniedException.of(
                    "start workflow '" + definition.id() + "'",
                    caller == null ? null : caller.subject(),
                    decision.missingScopes(), decision.missingRoles());
        }
    }

    private int ancestorCount(String parentStepExecutionId) {
        int depth = 0;
        var stepExecutionId = parentStepExecutionId;
        while (stepExecutionId != null && depth <= maxProcessDepth) {
            depth++;
            var parentStep = stepExecutionRepository.findById(stepExecutionId).orElse(null);
            if (parentStep == null) {
                break;
            }
            var parentProcess = processRepository.findById(parentStep.getProcessId()).orElse(null);
            if (parentProcess == null) {
                break;
            }
            stepExecutionId = parentProcess.getParentStepExecutionId();
        }
        return depth;
    }

}
