package io.mateu.workflow.domain.aggregates;

import io.mateu.workflow.time.EngineClock;
import io.mateu.uidl.annotations.HiddenInList;
import io.mateu.uidl.interfaces.Identifiable;
import io.mateu.workflow.ddd.AggregateRoot;
import io.mateu.workflow.dtos.MessageType;
import io.mateu.workflow.domain.services.MessageCorrelation;
import io.mateu.workflow.dtos.events.domain.StepExecutionStatusChanged;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.dtos.events.integration.TaskLogEmitted;
import io.mateu.workflow.dtos.events.integration.TaskStatus;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.With;

import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import static io.mateu.core.infra.JsonSerializer.pojoFromJson;
import static io.mateu.core.infra.JsonSerializer.toJson;

@Builder(toBuilder = true)
@With
@NoArgsConstructor
@AllArgsConstructor
@Getter
public final class StepExecution extends AggregateRoot implements Identifiable {

    /**
     * Every task this execution sends carries the namespace of its process (copied onto the step at creation, see
     * {@link WorkflowDefinition#runtimeStep}): one place, rather than at each of the task's constructions.
     */
    @Override
    public synchronized void send(io.mateu.workflow.ddd.DomainEvent event) {
        if (event instanceof io.mateu.workflow.dtos.events.integration.TaskExecutionRequested task
                && task.namespace() == null && stepJson != null && stepJson.contains("\"namespace\"")) {
            var namespace = pojoFromJson(stepJson, Step.class).namespace();
            if (namespace != null) event = task.withNamespace(namespace);
        }
        super.send(event);
    }

    private String id;
    @HiddenInList
    private String processId;
    @HiddenInList
    private String workflowDefinitionId;
    private String stepId;
    @HiddenInList
    private String stepJson;
    @HiddenInList
    private List<Variable> variables;
    private StepExecutionStatus status;
    private String workerId;
    private long order;
    private LocalDateTime startedAt;
    /** Set when the step reaches a terminal status (COMPLETED, CANCELLED, ERROR, TIMEOUT). */
    private LocalDateTime finishedAt;
    /** Number of execution attempts already made (0 = first attempt, 1 = first retry, …). */
    private int attemptCount;
    /**
     * The moment this step needs the engine's attention — a TIMER's due moment or a step's
     * timeout deadline — or null when it needs none (no timeout configured, not started yet, or
     * a TIMER whose date could not be resolved, which fails at start instead).
     *
     * <p>Derived state, materialised so the scheduler can find due work with an indexed range
     * scan instead of evaluating every live step on every tick. It is a pure function of
     * {@code startedAt}, {@code variables} and {@code stepJson}, all frozen at start, and every
     * path that moves the clock recomputes it. {@code withDeadlineAt} is deliberately suppressed
     * so it cannot be set on its own — the builder and the all-args constructor still carry it,
     * because rehydrating a persisted step has to restore the value it was stored with.
     */
    @With(AccessLevel.NONE)
    private LocalDateTime deadlineAt;
    /**
     * The message this step is waiting for, or null when it is not a live WAIT_FOR_MESSAGE.
     * Materialised at start, together with {@link #awaitingCorrelationKey}, so an arriving
     * message finds its subscribers with an indexed lookup instead of a walk over every step
     * waiting anywhere in the engine.
     */
    @With(AccessLevel.NONE)
    private String awaitingMessageName;
    /**
     * The correlation key an arriving message must carry to wake this step, or null when it has
     * none — including a correlation expression that cannot be evaluated, which is how the
     * fail-closed contract survives being indexed: a null key equals nothing, so it matches
     * nothing.
     *
     * <p>Kept current rather than frozen: {@link #rearmedFor(Process)} recomputes it whenever the
     * process variables it derives from change, so a message correlates against the process as it
     * is now — the same contract as evaluating the expression on arrival, which is what this
     * replaced.
     */
    @With(AccessLevel.NONE)
    private String awaitingCorrelationKey;
    /**
     * Optimistic-locking version, or null for a step that has never been persisted.
     *
     * <p>The fence for the window Kafka's ownership guarantee does not cover. A consumer group
     * gives a partition to exactly one consumer, but during a rebalance the outgoing pod can
     * still be mid-flight on a record the incoming one has just been handed. This makes that
     * harmless: the stale writer's update matches no row at its version and fails, instead of
     * quietly overwriting the new owner's work.
     *
     * <p>Costs nothing when there is no conflict — no waiting, no lock to hold, no connection
     * parked — which is why it can replace a pessimistic lock rather than sit next to one.
     */
    @With(AccessLevel.NONE)
    private Integer version;

    /**
     * The id of the DYNAMIC step execution that injected this one at runtime, or null for a step
     * materialised the ordinary way (from the definition, at process creation).
     *
     * <p>The exact idempotency key for injection: a re-delivered {@code StepsInjected} finds the
     * children it already created marked with the injecting step's id and injects nothing more.
     * Also the record of provenance the graph and tooling read to show which steps a running
     * process grew that its definition never declared.
     */
    private String injectedByStepExecutionId;

    /** Stable across automatic retries; cleared only by an explicit process restart. */
    private String invocationId;
    /** Rendered once before dispatch; a retry cannot silently acquire different process input. */
    private String agentRequest;
    /** Why the agent was held: TIMEOUT, CANCELLED, END, or null for a worker-requested review. */
    private String agentHoldReason;
    /** Last accepted worker checkpoint; duplicate/old outbox delivery cannot reverse a review. */
    private Long lastAgentStateSequence;
    /** Kept so a failure deferred by another branch's review retains its retry policy. */
    private boolean failureNonRetryable;

    public StepExecution(String id, String processId, String workflowDefinitionId, String stepId,
                         String stepJson, List<Variable> variables, StepExecutionStatus status,
                         String workerId, long order, LocalDateTime startedAt, LocalDateTime finishedAt,
                         int attemptCount, LocalDateTime deadlineAt, String awaitingMessageName,
                         String awaitingCorrelationKey, Integer version, String injectedByStepExecutionId,
                         String invocationId, String agentRequest, String agentHoldReason, Long lastAgentStateSequence) {
        this(id, processId, workflowDefinitionId, stepId, stepJson, variables, status, workerId, order,
                startedAt, finishedAt, attemptCount, deadlineAt, awaitingMessageName, awaitingCorrelationKey,
                version, injectedByStepExecutionId, invocationId, agentRequest, agentHoldReason, lastAgentStateSequence, false);
    }

    public StepExecution(String id, String processId, String workflowDefinitionId, String stepId,
                         String stepJson, List<Variable> variables, StepExecutionStatus status,
                         String workerId, long order, LocalDateTime startedAt, LocalDateTime finishedAt,
                         int attemptCount, LocalDateTime deadlineAt, String awaitingMessageName,
                         String awaitingCorrelationKey, Integer version, String injectedByStepExecutionId,
                         String invocationId, String agentRequest, String agentHoldReason) {
        this(id, processId, workflowDefinitionId, stepId, stepJson, variables, status, workerId, order,
                startedAt, finishedAt, attemptCount, deadlineAt, awaitingMessageName, awaitingCorrelationKey,
                version, injectedByStepExecutionId, invocationId, agentRequest, agentHoldReason, null);
    }

    public StepExecution(String id, String processId, String workflowDefinitionId, String stepId,
                         String stepJson, List<Variable> variables, StepExecutionStatus status,
                         String workerId, long order, LocalDateTime startedAt, LocalDateTime finishedAt,
                         int attemptCount, LocalDateTime deadlineAt, String awaitingMessageName,
                         String awaitingCorrelationKey, Integer version, String injectedByStepExecutionId,
                         String invocationId, String agentRequest) {
        this(id, processId, workflowDefinitionId, stepId, stepJson, variables, status, workerId, order,
                startedAt, finishedAt, attemptCount, deadlineAt, awaitingMessageName, awaitingCorrelationKey,
                version, injectedByStepExecutionId, invocationId, agentRequest, null);
    }

    public void holdAgent(String reason) {
        agentHoldReason = reason;
        updateStatus(StepExecutionStatus.REVIEW_REQUIRED);
    }

    public StepExecution(String id, String processId, String workflowDefinitionId, String stepId,
                         String stepJson, List<Variable> variables, StepExecutionStatus status,
                         String workerId, long order, LocalDateTime startedAt, LocalDateTime finishedAt,
                         int attemptCount, LocalDateTime deadlineAt, String awaitingMessageName,
                         String awaitingCorrelationKey, Integer version, String injectedByStepExecutionId) {
        this(id, processId, workflowDefinitionId, stepId, stepJson, variables, status, workerId, order,
                startedAt, finishedAt, attemptCount, deadlineAt, awaitingMessageName, awaitingCorrelationKey,
                version, injectedByStepExecutionId, null, null);
    }
    /**
     * Which dispatch of this step execution is the current one: bumped every time the step starts
     * and every time it goes back to CREATED to run again (a restart, a manual or automatic retry).
     *
     * <p>The step execution id does not change when a step runs again, so a worker still busy with
     * the abandoned attempt answers under the same id as the new one. The number travels with the
     * task ({@code TaskExecutionRequested.attempt}), the worker echoes it on its reply, and a reply
     * that carries any other number is a late answer from an attempt that is no longer running —
     * dropped instead of taken for the current attempt's result. Never reset, unlike
     * {@link #attemptCount}, which a restart puts back to zero.
     */
    @With(AccessLevel.NONE)
    private int dispatchCount;

    /**
     * The loop pass this execution belongs to: 0 for the first run of a step, then one more each
     * time a {@code repeat} or a {@code loopBack} runs it again. Every pass is its own execution;
     * the one it replaced is {@link #superseded}.
     */
    private int iteration;

    /**
     * Replaced by a later pass of a loop (or discarded by a restart): history, kept for the
     * timeline and for compensation, but no longer the step's current execution. The orchestrator
     * reasons over the current executions only — which is what resets a loop section's JOIN
     * barriers and CHOICE latches when it runs again.
     */
    private boolean superseded;

    /**
     * The latched outcome of this execution's {@code repeat.until} / {@code loopBack.while}, decided
     * once on the first step-over after it completed: {@link #LOOP_EXITED}, {@link #LOOP_LOOPED} or
     * {@link #LOOP_EXHAUSTED}; {@link #LOOP_DISCARDED} for history a restart left behind. Null while
     * undecided, and for a step that does not loop.
     */
    private String loopDecision;

    /**
     * For a forEach iteration, the container execution it belongs to; null for every other execution.
     * Iterations are driven by their container, never by the precondition graph.
     */
    private String parentExecutionId;

    /** For a forEach iteration, its 0-based position in the list; null otherwise. */
    private Integer itemIndex;

    /**
     * For a forEach iteration, the variables laid over the process's for it (the item, its index, and
     * for a compensation iteration what the iteration it undoes reported), as a JSON object of
     * strings. For a container, {@code {"total": n}} — or with {@code "compensates"} for a
     * compensation run over several units. Null for an ordinary execution: a top-level execution
     * that carries a scope is a container.
     */
    private String scopeJson;

    /**
     * For a forEach iteration, what it reported, as a JSON object (an iteration never writes the
     * process's variables). For a container, the collected {@code output} once it completed. For an
     * ordinary run of a step that declares a compensation, what that run reported — written to the process
     * too — so its compensation sees it whatever a later pass of a loop reported since.
     */
    private String outputJson;

    /**
     * For a forEach iteration, what the forEach's {@code label} made of its item — "Hab. 101" — evaluated
     * once, when the iteration was materialised; null without one (the console then says "item N").
     */
    private String itemLabel;

    /**
     * Who did this step when it was a person, not a worker: {@code user:<subject>} for whoever completed a human
     * task. Audit only — the process's initiator is who the process runs for; this is who did this step. An
     * operator's manual operations are audited in the process log ({@code OperatorAudit}). Null otherwise.
     */
    private String actor;

    /**
     * Up to when a resume has already moved this step's clocks past the pause. Only a store that keeps the whole
     * step carries it (MongoDB): there each step is written on its own, and a resume cut short between two of them
     * and asked for again must not move the first one twice. Null otherwise.
     */
    private LocalDateTime clocksMovedTo;

    /**
     * The message kept in the buffer that completed this wait. Only a store that keeps the whole step carries it
     * (MongoDB): there the message is taken and the step stored in two writes, and a take cut short between the two is
     * told by this from one that was used. Null otherwise.
     */
    @With(AccessLevel.NONE)
    private String takenMessageId;

    /** What the store read or last saved this execution as; its own, never part of the state. Copies carry it. */
    @With(AccessLevel.NONE)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private transient Object storeStamp;

    public void storeStamp(Object stamp) {
        this.storeStamp = stamp;
    }

    /** Records the kept message that is about to complete this wait. */
    public void takesMessage(String messageId) {
        this.takenMessageId = messageId;
    }

    /** Source compatibility for the constructor shape before {@code takenMessageId}. */
    public StepExecution(String id, String processId, String workflowDefinitionId, String stepId,
            String stepJson, List<Variable> variables, StepExecutionStatus status, String workerId,
            long order, LocalDateTime startedAt, LocalDateTime finishedAt, int attemptCount,
            LocalDateTime deadlineAt, String awaitingMessageName, String awaitingCorrelationKey, Integer version,
            String injectedByStepExecutionId, String invocationId, String agentRequest, String agentHoldReason,
            Long lastAgentStateSequence, boolean failureNonRetryable, int dispatchCount, int iteration,
            boolean superseded, String loopDecision, String parentExecutionId, Integer itemIndex,
            String scopeJson, String outputJson, String itemLabel, String actor, LocalDateTime clocksMovedTo) {
        this(id, processId, workflowDefinitionId, stepId, stepJson, variables, status, workerId,
                order, startedAt, finishedAt, attemptCount, deadlineAt, awaitingMessageName, awaitingCorrelationKey, version,
                injectedByStepExecutionId, invocationId, agentRequest, agentHoldReason, lastAgentStateSequence,
                failureNonRetryable, dispatchCount, iteration, superseded, loopDecision, parentExecutionId, itemIndex,
                scopeJson, outputJson, itemLabel, actor, clocksMovedTo, null, null);
    }

    /** Source compatibility for the constructor shape before {@code clocksMovedTo}. */
    public StepExecution(String id, String processId, String workflowDefinitionId, String stepId,
            String stepJson, List<Variable> variables, StepExecutionStatus status, String workerId,
            long order, LocalDateTime startedAt, LocalDateTime finishedAt, int attemptCount,
            LocalDateTime deadlineAt, String awaitingMessageName, String awaitingCorrelationKey, Integer version,
            String injectedByStepExecutionId, String invocationId, String agentRequest, String agentHoldReason,
            Long lastAgentStateSequence, boolean failureNonRetryable, int dispatchCount, int iteration,
            boolean superseded, String loopDecision, String parentExecutionId, Integer itemIndex,
            String scopeJson, String outputJson, String itemLabel, String actor) {
        this(id, processId, workflowDefinitionId, stepId, stepJson, variables, status, workerId,
                order, startedAt, finishedAt, attemptCount, deadlineAt, awaitingMessageName, awaitingCorrelationKey, version,
                injectedByStepExecutionId, invocationId, agentRequest, agentHoldReason, lastAgentStateSequence,
                failureNonRetryable, dispatchCount, iteration, superseded, loopDecision, parentExecutionId, itemIndex,
                scopeJson, outputJson, itemLabel, actor, null);
    }

    /** Source compatibility for the constructor shape before {@code actor}. */
    public StepExecution(String id, String processId, String workflowDefinitionId, String stepId,
            String stepJson, List<Variable> variables, StepExecutionStatus status, String workerId,
            long order, LocalDateTime startedAt, LocalDateTime finishedAt, int attemptCount,
            LocalDateTime deadlineAt, String awaitingMessageName, String awaitingCorrelationKey, Integer version,
            String injectedByStepExecutionId, String invocationId, String agentRequest, String agentHoldReason,
            Long lastAgentStateSequence, boolean failureNonRetryable, int dispatchCount, int iteration,
            boolean superseded, String loopDecision, String parentExecutionId, Integer itemIndex,
            String scopeJson, String outputJson, String itemLabel) {
        this(id, processId, workflowDefinitionId, stepId, stepJson, variables, status, workerId,
                order, startedAt, finishedAt, attemptCount, deadlineAt, awaitingMessageName, awaitingCorrelationKey, version,
                injectedByStepExecutionId, invocationId, agentRequest, agentHoldReason, lastAgentStateSequence,
                failureNonRetryable, dispatchCount, iteration, superseded, loopDecision, parentExecutionId, itemIndex,
                scopeJson, outputJson, itemLabel, (String) null);
    }

    /** Source compatibility for the constructor shape before {@code itemLabel}. */
    public StepExecution(String id, String processId, String workflowDefinitionId, String stepId,
            String stepJson, List<Variable> variables, StepExecutionStatus status, String workerId,
            long order, LocalDateTime startedAt, LocalDateTime finishedAt, int attemptCount,
            LocalDateTime deadlineAt, String awaitingMessageName, String awaitingCorrelationKey, Integer version,
            String injectedByStepExecutionId, String invocationId, String agentRequest, String agentHoldReason,
            Long lastAgentStateSequence, boolean failureNonRetryable, int dispatchCount, int iteration,
            boolean superseded, String loopDecision, String parentExecutionId, Integer itemIndex,
            String scopeJson, String outputJson) {
        this(id, processId, workflowDefinitionId, stepId, stepJson, variables, status, workerId,
                order, startedAt, finishedAt, attemptCount, deadlineAt, awaitingMessageName, awaitingCorrelationKey, version,
                injectedByStepExecutionId, invocationId, agentRequest, agentHoldReason, lastAgentStateSequence,
                failureNonRetryable, dispatchCount, iteration, superseded, loopDecision, parentExecutionId, itemIndex,
                scopeJson, outputJson, null);
    }

    public static final String LOOP_EXITED = "EXITED";
    public static final String LOOP_LOOPED = "LOOPED";
    public static final String LOOP_EXHAUSTED = "EXHAUSTED";
    public static final String LOOP_DISCARDED = "DISCARDED";


    /** Source compatibility for the previous constructor shape. */
    public StepExecution(String id, String processId, String workflowDefinitionId, String stepId,
            String stepJson, List<Variable> variables, StepExecutionStatus status, String workerId,
            long order, LocalDateTime startedAt, LocalDateTime finishedAt, int attemptCount,
            LocalDateTime deadlineAt, String awaitingMessageName, String awaitingCorrelationKey, Integer version,
            String injectedByStepExecutionId, int dispatchCount, int iteration, boolean superseded,
            String loopDecision, String parentExecutionId, Integer itemIndex, String scopeJson,
            String outputJson) {
        this(id, processId, workflowDefinitionId, stepId, stepJson, variables, status, workerId,
                order, startedAt, finishedAt, attemptCount, deadlineAt, awaitingMessageName, awaitingCorrelationKey, version,
                injectedByStepExecutionId, null, null, null, null, false, dispatchCount, iteration,
                superseded, loopDecision, parentExecutionId, itemIndex, scopeJson, outputJson);
    }

    /** Source compatibility for the previous constructor shape. */
    public StepExecution(String id, String processId, String workflowDefinitionId, String stepId,
            String stepJson, List<Variable> variables, StepExecutionStatus status, String workerId,
            long order, LocalDateTime startedAt, LocalDateTime finishedAt, int attemptCount,
            LocalDateTime deadlineAt, String awaitingMessageName, String awaitingCorrelationKey, Integer version,
            String injectedByStepExecutionId, String invocationId, String agentRequest, String agentHoldReason,
            Long lastAgentStateSequence, boolean failureNonRetryable) {
        this(id, processId, workflowDefinitionId, stepId, stepJson, variables, status, workerId,
                order, startedAt, finishedAt, attemptCount, deadlineAt, awaitingMessageName, awaitingCorrelationKey, version,
                injectedByStepExecutionId, invocationId, agentRequest, agentHoldReason, lastAgentStateSequence, failureNonRetryable, 0, 0,
                false, null, null, null, null, null);
    }

    public static StepExecution create(Step step, String processId, int position) {
        return create(step, processId, position, null);
    }

    /**
     * Materialises a step execution, optionally marked as injected by a DYNAMIC step. Normal
     * creation passes null; runtime injection passes the injecting step execution's id, which is
     * what makes a re-delivered injection idempotent and what the graph reads as provenance.
     */
    public static StepExecution create(Step step, String processId, int position,
                                       String injectedByStepExecutionId) {
        var stepExecution = StepExecution.builder()
                .id(UUID.randomUUID().toString())
                .processId(processId)
                .workflowDefinitionId(step.workflowDefinitionId())
                .stepId(step.id())
                .stepJson(toJson(step))
                .variables(List.of())
                .status(StepExecutionStatus.CREATED)
                .order(position)
                .injectedByStepExecutionId(injectedByStepExecutionId)
                .build();
        return stepExecution;
    }

    @Override
    public String id() {
        return id;
    }

    /**
     * Moves this step's clock, recomputing {@link #deadlineAt} so the two cannot drift apart.
     * Hand-written on purpose: Lombok's generated {@code withStartedAt} would copy the old
     * deadline, silently freezing a timer at its pre-shift moment. Pause/resume shifts the clock
     * of every in-flight step by the pause duration, and that is the only caller today — but the
     * invariant belongs here, not in the caller.
     */
    public StepExecution withStartedAt(LocalDateTime startedAt) {
        var shifted = toBuilder().startedAt(startedAt).build();
        if (StepExecutionStatus.AWAITING_RETRY.equals(status)) {
            // A step waiting out its backoff carries the backoff wake in deadlineAt, not a
            // timeout: recomputing it from the step would drop it (a step with no timeout gets
            // null) and the retry scan — AWAITING_RETRY with a past deadlineAt — would never find
            // the step again. The wake moves with the clock, by exactly as much.
            shifted.deadlineAt = deadlineAt == null || this.startedAt == null || startedAt == null
                    ? deadlineAt
                    : EngineClock.plus(deadlineAt, EngineClock.between(this.startedAt, startedAt));
            return shifted;
        }
        var step = pojoFromJson(stepJson, Step.class);
        // A TIMER's until is an absolute moment kept current by rearmedFor: a pause does not move
        // a check-in date, and recomputing from the start snapshot would undo a moved one.
        shifted.deadlineAt = step.until() != null && deadlineAt != null ? deadlineAt
                : shifted.computeDeadline(startedAt == null ? null : EngineClock.zoned(startedAt));
        return shifted;
    }

    /**
     * This in-flight step with its clocks moved forward by {@code pause} — the time its process spent
     * paused, during which nothing was counting down:
     *
     * <ul>
     *   <li>its start, and with it its timeout, a TIMER's duration, a USER_TASK's escalations and a
     *       backoff's wake ({@link #withStartedAt});</li>
     *   <li>the start of its group, frozen into its variables, which the group's timeout is counted
     *       from ({@link #groupDeadline()});</li>
     *   <li>the wake of a loop's pass parked for its {@code delay} ({@link #parkUntil}), which has not
     *       started and so has no start to move.</li>
     * </ul>
     */
    public StepExecution resumedAt(LocalDateTime pausedAt, LocalDateTime now) {
        if (pausedAt == null) {
            return resumedAfter(java.time.Duration.ZERO);
        }
        var from = clocksMovedTo != null && clocksMovedTo.isAfter(pausedAt) ? clocksMovedTo : pausedAt;
        var resumed = resumedAfter(EngineClock.between(from, now));
        return resumed == this ? this : resumed.toBuilder().clocksMovedTo(now).build();
    }

    /** Relative clocks move with the pause. A business deadline follows the current process data. */
    public StepExecution resumedFor(Process process, LocalDateTime now) {
        var shifted = resumedAt(process.getPausedAt(), now);
        if (shifted == this || startedAt == null || status == StepExecutionStatus.AWAITING_RETRY) {
            return shifted;
        }
        var step = pojoFromJson(stepJson, Step.class);
        if (step.deadline() != null) {
            // Never reuse a relative limit as the absolute fallback: it moved with the pause. The date the
            // step started with still bounds it, if the process no longer has one.
            var group = groupDeadline();
            boolean relative = deadlineAt != null && ((step.timeout() > 0 && deadlineAt.equals(timeoutAt()))
                    || deadlineAt.equals(group));
            shifted.deadlineAt = shifted.deadlineFollowing(process, relative ? deadlineAtStart(step) : deadlineAt);
        }
        return shifted;
    }

    private LocalDateTime deadlineAtStart(Step step) {
        try {
            return variables == null ? null : local(Step.onTheEngineClock(step.deadline().resolveZoned(variables)));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** This step with its clocks moved {@code pause} on, or itself when none is running. */
    public StepExecution resumedAfter(java.time.Duration pause) {
        if (startedAt != null) {
            var groupStarts = io.mateu.workflow.domain.services.StepGroups.shiftedBy(pause, variables);
            return (groupStarts == variables ? this : toBuilder().variables(groupStarts).build())
                    .withStartedAt(EngineClock.plus(startedAt, pause));
        }
        if (StepExecutionStatus.AWAITING_RETRY.equals(status) && deadlineAt != null) {
            return toBuilder().deadlineAt(EngineClock.plus(deadlineAt, pause)).build();
        }
        return this;
    }

    /**
     * Recomputes every derived lookup field — the deadline and the message subscription — from
     * the state this step already carries, returning {@code this} untouched when nothing moved.
     *
     * <p>Two callers, for two reasons. Process variables change while a step waits (a parallel
     * branch completing can change the very variable a correlation expression reads), and before
     * the key was stored that was free: it was evaluated on arrival, against whatever the process
     * held then. Storing it means every path that updates process variables has to come through
     * here. And a step that started under a version without these fields carries none, so the
     * boot-time rearm brings it up to date the same way.
     */
    public StepExecution rearmedFor(Process process) {
        // An AWAITING_RETRY step's deadlineAt is its backoff wake, which nothing here derives:
        // recomputing it as a timeout would erase the retry.
        if (startedAt == null || StepExecutionStatus.AWAITING_RETRY.equals(status)) {
            return this;
        }
        var step = pojoFromJson(stepJson, Step.class);
        var followsProcess = followsProcess(step);
        var deadline = followsProcess ? deadlineFollowing(process) : computeDeadline(startedMoment());
        // A WAIT_FOR_MESSAGE, or an HTTP_CALL / PUBLISH_EVENT waiting for the reply to its request.
        var wait = step.messageWait();
        var waiting = StepExecutionStatus.PENDING.equals(status)
                && step.awaitsMessage()
                && wait.messageName() != null && !wait.messageName().isBlank();
        var messageName = waiting ? wait.messageName() : null;
        var correlationKey = waiting ? MessageCorrelation.expectedKey(wait, process) : null;
        if (Objects.equals(deadline, deadlineAt)
                && Objects.equals(messageName, awaitingMessageName)
                && Objects.equals(correlationKey, awaitingCorrelationKey)) {
            return this;
        }
        var rearmed = toBuilder().build();
        if (rearmed.failedOnItsKey(step, correlationKey)) {
            return rearmed;
        }
        rearmed.deadlineAt = deadline;
        rearmed.awaitingMessageName = messageName;
        rearmed.awaitingCorrelationKey = correlationKey;
        if (!Objects.equals(messageName, awaitingMessageName) || !Objects.equals(correlationKey, awaitingCorrelationKey)) {
            // The subscription moved with the process's data: withdraw the old one and announce the new one, so
            // routing follows it and a buffered message kept for the new key is handed over.
            if (awaitingMessageName != null && awaitingCorrelationKey != null) {
                rearmed.send(new io.mateu.workflow.dtos.events.domain.MessageSubscriptionChanged(
                        id, awaitingMessageName, awaitingCorrelationKey, false, processId));
            }
            if (messageName != null && correlationKey != null) {
                rearmed.send(new io.mateu.workflow.dtos.events.domain.MessageSubscriptionChanged(
                        id, messageName, correlationKey, true, processId));
            }
        }
        if (followsProcess && deadlineAt != null && !Objects.equals(deadline, deadlineAt)) {
            rearmed.momentMoved(step, deadlineAt, deadline);
        }
        return rearmed;
    }

    /** Whether this step's due moment or deadline is computed from the process's data, and follows it. */
    private static boolean followsProcess(Step step) {
        return step.until() != null || step.deadline() != null;
    }

    /**
     * The deadline recomputed from the process's variables as they are now — a moved check-in moves
     * the timer. When the moment cannot be resolved any more (its date variable was cleared), the one
     * already armed is kept: a waiting step is never silently disarmed.
     */
    private LocalDateTime deadlineFollowing(Process process) {
        return deadlineFollowing(process, deadlineAt);
    }

    private LocalDateTime deadlineFollowing(Process process, LocalDateTime previous) {
        if (!StepExecutionStatus.PENDING.equals(status) && !StepExecutionStatus.RUNNING.equals(status)) {
            return deadlineAt;
        }
        var current = process.getVariables() == null ? List.<Variable>of() : process.getVariables();
        if (parentExecutionId != null && scopeJson != null) {
            // An iteration's moment reads its item too ("${d.due}"): the process as this iteration sees it.
            current = io.mateu.workflow.domain.services.MultiInstance.overlay(current, scope());
        }
        try {
            var step = pojoFromJson(stepJson, Step.class);
            if (StepType.TIMER.equals(step.type())) {
                var due = step.dueMoment(startedMoment(), current);
                return due == null ? deadlineAt : local(due);
            }
            var limit = step.timeLimit(startedMoment(), current,
                    () -> previous == null ? null : momentOf(step, previous));
            return local(boundedByGroup(limit));
        } catch (IllegalArgumentException e) {
            return deadlineAt;
        }
    }

    /**
     * Records that the moment moved, and applies a TIMER's {@code ifPast: timeout} when it moved into
     * the past — the same decision {@link #start(Process)} takes when it starts past it. With
     * {@code fire}, a moment in the past is simply due, and the scheduler fires it on its next tick.
     */
    private void momentMoved(Step step, LocalDateTime was, LocalDateTime now) {
        var what = StepType.TIMER.equals(step.type()) ? "Timer" : "Deadline";
        send(new TaskLogEmitted(id, MessageType.Info,
                what + " of step " + step.name() + " moved with the process's data: now due " + now + " (was " + was + ")."));
        if (StepType.TIMER.equals(step.type()) && step.until() != null && step.until().timesOutIfPast()
                && StepExecutionStatus.PENDING.equals(status) && EngineClock.reached(momentOf(step, now))) {
            send(new TaskLogEmitted(id, MessageType.Error,
                    "Timer " + step.name() + ": its moment (" + step.until().describe() + ") moved into the past ("
                            + now + ")."));
            updateStatus(StepExecutionStatus.TIMEOUT, true);
        }
    }

    /**
     * When this started step is due (a TIMER) or times out (any other step), as the engine holds it
     * now: for a step whose moment follows the process, the materialised deadline — rearm keeps it
     * current; otherwise recomputed from the start snapshot, as it always was. Null when it has none
     * or it cannot be resolved.
     */
    public LocalDateTime currentDeadline() {
        return local(currentDeadlineMoment());
    }

    /** When its own {@code timeout} runs out, counted from its start; only for a started step that has one. */
    public LocalDateTime timeoutAt() {
        return local(startedMoment().plus(pojoFromJson(stepJson, Step.class).timeout(), ChronoUnit.MILLIS));
    }

    /** Whether {@link #currentDeadline()} has come. */
    public boolean deadlineReached() {
        var due = currentDeadlineMoment();
        return due != null && EngineClock.reached(due);
    }

    private ZonedDateTime currentDeadlineMoment() {
        var step = pojoFromJson(stepJson, Step.class);
        if (followsProcess(step) && deadlineAt != null) {
            return momentOf(step, deadlineAt);
        }
        ZonedDateTime limit;
        try {
            limit = step.dueMoment(startedMoment(), variables);
        } catch (IllegalArgumentException e) {
            limit = null;
        }
        if (StepType.TIMER.equals(step.type())) {
            return limit;
        }
        return boundedByGroup(limit);
    }

    private ZonedDateTime boundedByGroup(ZonedDateTime limit) {
        var group = groupDeadlineMoment();
        return group != null && (limit == null || group.isBefore(limit)) ? group : limit;
    }

    /**
     * The instant of a deadline that is only stored as local time. Within the repeated hour of the night the clocks
     * go back that is one of two: the one the step's own fields give, when they still give this deadline.
     */
    private ZonedDateTime momentOf(Step step, LocalDateTime stored) {
        try {
            var computed = step.dueMoment(startedMoment(), variables);
            if (computed != null && same(computed.toLocalDateTime(), stored)) {
                return computed;
            }
        } catch (IllegalArgumentException e) {
            // it follows the process's data, which this execution's snapshot may no longer resolve
        }
        return stored.atZone(EngineClock.zone());
    }

    /**
     * When this step started, as an instant. Started within the repeated hour it is one of two: the one that gives
     * the deadline that was stored at the start, when the instant was known.
     */
    private ZonedDateTime startedMoment() {
        if (startedAt == null) {
            return null;
        }
        var started = EngineClock.zoned(startedAt);
        var first = started.withEarlierOffsetAtOverlap();
        var second = started.withLaterOffsetAtOverlap();
        if (deadlineAt == null || first.getOffset().equals(second.getOffset())) {
            return started;
        }
        for (var candidate : List.of(first, second)) {
            var deadline = computeDeadline(candidate);
            if (deadline != null && same(deadline, deadlineAt)) {
                return candidate;
            }
        }
        return started;
    }

    /** The same moment, whatever fraction of a second the database rounded away. */
    private static boolean same(LocalDateTime one, LocalDateTime other) {
        return java.time.Duration.between(one, other).abs().compareTo(java.time.Duration.ofSeconds(1)) < 0;
    }

    private static LocalDateTime local(ZonedDateTime moment) {
        return moment == null ? null : moment.toLocalDateTime();
    }

    /**
     * This step's type as a plain name, for persistence to store in a column of its own.
     *
     * <p>Null when the step JSON cannot be read, which is the same answer a row written before
     * that column existed gives — and both are handled the same way where it is queried: as
     * "unknown", not as "not the type you are looking for".
     */
    public String stepTypeName() {
        try {
            var type = pojoFromJson(stepJson, Step.class).type();
            return type == null ? null : type.name();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The destination this step's task is dispatched to, or null for the default one.
     *
     * <p>Read from the step frozen on this execution rather than from the definition, for the same
     * reason everything else here is: the definition may have been re-imported since, and a task
     * already at a worker has to be cancelled on the topic it was actually sent to, not on the one
     * the current definition would choose. Null on unreadable step JSON, which
     * {@link io.mateu.workflow.application.out.DownstreamEventPublisher#destinationFor(String)}
     * turns into the default — a task on the default topic is recoverable, an exception here would
     * strand the step.
     */
    public String topic() {
        try {
            // A built-in task's default topic (http-calls, llm-calls, agent-calls) when the step names none.
            return io.mateu.workflow.domain.services.BuiltInTasks.topicOf(pojoFromJson(stepJson, Step.class));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The deadline implied by the current {@code startedAt}, {@code variables} and step, or null
     * when this step has none or has not started. A TIMER whose date cannot be resolved yields
     * null rather than throwing: {@link #start(Process)} already fails such a step, so there is
     * nothing left for the scheduler to fire.
     */
    private LocalDateTime computeDeadline(ZonedDateTime started) {
        if (started == null || isContainer()) {
            return null;
        }
        ZonedDateTime limit;
        try {
            limit = pojoFromJson(stepJson, Step.class).dueMoment(started, variables);
        } catch (IllegalArgumentException e) {
            limit = null;
        }
        // The step's group's own timeout bounds it too: the earlier of the two is when it times out. Not a
        // TIMER's: its moment is when it completes, and the timer path would fire it early.
        if (!isTimer()) {
            limit = boundedByGroup(limit);
        }
        // A USER_TASK's next escalation needs the engine's attention as much as its time limit does:
        // the earlier of the two is what the deadline scan finds it by (CheckTimeoutUseCase tells
        // them apart). Derived from the same frozen state plus the count of escalations already fired.
        var escalation = nextEscalation(started);
        if (escalation == null) {
            return local(limit);
        }
        return local(limit == null || escalation.isBefore(limit) ? escalation : limit);
    }

    // ------------------------------------------------------------------ step groups

    /**
     * When the group this step belongs to times out — its first step's start (kept on the process, frozen
     * into this execution's variables at start) plus the group's {@code timeout} — or null when the step is
     * in no group with a timeout, or has not started.
     */
    public LocalDateTime groupDeadline() {
        return local(groupDeadlineMoment());
    }

    private ZonedDateTime groupDeadlineMoment() {
        if (stepJson == null || variables == null) {
            return null;
        }
        Step step;
        try {
            step = pojoFromJson(stepJson, Step.class);
        } catch (RuntimeException e) {
            return null;
        }
        if (!step.inGroup() || step.groupSpec() == null || !step.groupSpec().hasTimeout()) {
            return null;
        }
        var name = io.mateu.workflow.domain.services.StepGroups.startedAtVariable(step.group());
        return variables.stream()
                .filter(variable -> name.equals(variable.name()) && variable.value() != null)
                .findFirst()
                .map(variable -> {
                    try {
                        return EngineClock.zoned(LocalDateTime.parse(variable.value().trim()))
                                .plus(step.groupSpec().timeout(), ChronoUnit.MILLIS);
                    } catch (RuntimeException e) {
                        return null;
                    }
                })
                .orElse(null);
    }

    private boolean isTimer() {
        try {
            return StepType.TIMER.equals(pojoFromJson(stepJson, Step.class).type());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Marks this TIMEOUT as caused by its group's deadline: the group routes it, the step's own on-timeout does not. */
    public void markTimedOutByGroup() {
        var updated = new ArrayList<Variable>();
        if (variables != null) {
            variables.stream()
                    .filter(variable -> !io.mateu.workflow.domain.services.StepGroups.TIMED_OUT_BY_GROUP_VARIABLE.equals(variable.name()))
                    .forEach(updated::add);
        }
        updated.add(new Variable(io.mateu.workflow.domain.services.StepGroups.TIMED_OUT_BY_GROUP_VARIABLE, "true"));
        this.variables = updated;
    }

    // ------------------------------------------------------------------ human task escalation

    /**
     * The step variable counting the escalations of this USER_TASK that already fired. Kept with the
     * task's other frozen variables (next to {@code formId} and the assignment), so the deadline stays
     * derivable from this execution alone and a retry — which starts the step afresh — starts its
     * escalations over.
     */
    public static final String ESCALATIONS_VARIABLE = "__escalations";

    /** One escalation of this task that is due: its 1-based level and what it does. */
    public record DueEscalation(int level, Escalation escalation) {
    }

    /** How many of this USER_TASK's escalations have fired. */
    public int escalationsFired() {
        if (variables == null) {
            return 0;
        }
        var fired = engineValue(ESCALATIONS_VARIABLE);
        if (fired == null) {
            return 0;
        }
        try {
            return Integer.parseInt(fired.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * When this USER_TASK's next escalation is due — its creation plus the {@code after} of the first
     * one that has not fired — or null when it has none left, has not started, or is not a USER_TASK.
     */
    public LocalDateTime nextEscalationAt() {
        return local(nextEscalation(startedMoment()));
    }

    private ZonedDateTime nextEscalation(ZonedDateTime started) {
        var escalations = escalationsOfThisTask();
        var fired = escalationsFired();
        if (started == null || fired >= escalations.size()) {
            return null;
        }
        return started.plus(escalations.get(fired).afterDuration());
    }

    /**
     * The escalations of this task that are due at {@code now} and have not fired, in the order they
     * fire. Empty for a step that is not live.
     */
    public List<DueEscalation> escalationsDue(LocalDateTime now) {
        if (startedAt == null || now == null
                || !(StepExecutionStatus.PENDING.equals(status) || StepExecutionStatus.RUNNING.equals(status))) {
            return List.of();
        }
        var escalations = escalationsOfThisTask();
        var due = new ArrayList<DueEscalation>();
        var started = startedMoment();
        var moment = EngineClock.zoned(now);
        for (var i = escalationsFired(); i < escalations.size(); i++) {
            if (started.plus(escalations.get(i).afterDuration()).isAfter(moment)) {
                break;
            }
            due.add(new DueEscalation(i + 1, escalations.get(i)));
        }
        return due;
    }

    private List<Escalation> escalationsOfThisTask() {
        if (isContainer()) {
            return List.of();
        }
        try {
            var step = pojoFromJson(stepJson, Step.class);
            return StepType.USER_TASK.equals(step.type()) ? step.escalations() : List.of();
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /**
     * Records that escalation {@code level} fired, and tells the task's worker side (the forms engine).
     *
     * <ul>
     *   <li>the count of fired escalations moves to {@code level}, and with it the deadline, to the
     *       next escalation or the time limit — so a redelivered scan does not fire it again;</li>
     *   <li>a reassignment replaces the task's assignment ({@code __task}) as this execution
     *       remembers it;</li>
     *   <li>an {@code escalateTo} becomes this execution's on-timeout route: the step it names is
     *       where the flow goes when the step now ends {@code TIMEOUT} — the same route, read the same
     *       way, as a declared {@code onTimeoutStepId}. Only this execution's copy of the step changes;
     *       the definition does not.</li>
     * </ul>
     */
    public void escalated(int level, String action, io.mateu.workflow.dtos.humantasks.HumanTaskAssignment assignment,
                          String escalateTo) {
        var updated = new ArrayList<Variable>();
        if (variables != null) {
            variables.stream()
                    .filter(variable -> !ESCALATIONS_VARIABLE.equals(variable.name()))
                    .filter(variable -> assignment == null
                            || !io.mateu.workflow.dtos.humantasks.HumanTaskAssignment.VARIABLE.equals(variable.name()))
                    .forEach(updated::add);
        }
        updated.add(new Variable(ESCALATIONS_VARIABLE, String.valueOf(level)));
        if (assignment != null) {
            updated.add(new Variable(io.mateu.workflow.dtos.humantasks.HumanTaskAssignment.VARIABLE, assignment.toJson()));
        }
        this.variables = updated;
        if (escalateTo != null && !escalateTo.isBlank()) {
            this.stepJson = toJson(pojoFromJson(stepJson, Step.class).withOnTimeoutStepId(escalateTo));
        }
        this.deadlineAt = computeDeadline(startedMoment());
        send(new io.mateu.workflow.dtos.humantasks.HumanTaskEscalationRequested(id, processId, stepId, level, action,
                assignment, escalateTo, EngineClock.instant().toString()));
    }

    /** This task's assignment as it was rendered when it was created (or last reassigned); null when none. */
    public io.mateu.workflow.dtos.humantasks.HumanTaskAssignment assignment() {
        if (variables == null) {
            return null;
        }
        var assignment = engineValue(io.mateu.workflow.dtos.humantasks.HumanTaskAssignment.VARIABLE);
        return assignment == null ? null : io.mateu.workflow.dtos.humantasks.HumanTaskAssignment.fromJson(assignment);
    }

    /**
     * The value of one of the engine's own variables of this execution: the last of that name. The engine
     * writes its own after the process's ({@link #start}, {@link #escalated}), so this is its value even on
     * an execution frozen before process data was kept from using the name.
     */
    private String engineValue(String name) {
        String value = null;
        if (variables != null) {
            for (var variable : variables) {
                if (name.equals(variable.name())) {
                    value = variable.value();
                }
            }
        }
        return value;
    }

    /**
     * The process's variables as a task receives them: without the names reserved for the engine
     * ({@link io.mateu.workflow.dtos.ReservedVariables}), so nothing the process holds can stand in for what
     * the engine tells the task — its assignment, its rendered request, its escalation count. The one
     * exception is the clock of a step group, which the engine itself keeps on the process and this
     * execution's deadline is derived from. {@code alsoOwned} are the engine's unprefixed names for this
     * kind of task ({@code formId}, {@code ruleId}).
     */
    private static List<Variable> processVariables(List<Variable> variables, String... alsoOwned) {
        var owned = java.util.Set.of(alsoOwned);
        return variables.stream()
                .filter(variable -> variable != null && variable.name() != null)
                .filter(variable -> !owned.contains(variable.name()))
                .filter(variable -> !io.mateu.workflow.dtos.ReservedVariables.isReserved(variable.name())
                        || io.mateu.workflow.domain.services.StepGroups.isStartedAtVariable(variable.name()))
                .toList();
    }

    public StepExecution start(Process process) {
        this.dispatchCount++;
        // A forEach iteration sees the process with its item and index laid over the variables — its
        // own scope, which nothing it does writes back. Everything below reads this view.
        var scope = scope();
        var typedScope = typedScope();
        if (!scope.isEmpty() && parentExecutionId != null) {
            process = process.withVariables(io.mateu.workflow.domain.services.MultiInstance.overlay(
                    process.getVariables(), scope));
        }
        var variables = processVariables(process.getVariables() == null ? List.<Variable>of() : process.getVariables());
        this.variables = variables;
        this.startedAt = EngineClock.now();
        var step = pojoFromJson(stepJson, Step.class);
        if (StepType.REMOVED.equals(step.type())) {
            // Frozen by an older engine with a step type this one no longer runs: nothing to dispatch.
            failRemovedStepType();
            return this;
        }
        if (parentExecutionId == null && step.forEach() != null) {
            // A forEach container runs no task of its own: the orchestrator materialises its
            // iterations (beginIterations) and drives them. Reaching here means it was started by a
            // path that does not know that; leave it pending for the orchestrator.
            this.deadlineAt = null;
            status = StepExecutionStatus.PENDING;
            return this;
        }
        // Materialise the deadline now, while everything it derives from is being frozen. A
        // misconfigured TIMER leaves it null and errors below, so nothing is ever left armed
        // without a moment to fire at.
        this.deadlineAt = computeDeadline(EngineClock.zoned(startedAt));
        if (step.input() != null && step.type() != null
                && io.mateu.workflow.analysis.IoMappingRules.MAPPED_TYPES.contains(step.type().name())) {
            // The step's input: what the worker, the form, the rule or the child receives — that and nothing
            // else. Rendered at every dispatch, from the process as it stands now.
            try {
                variables = io.mateu.workflow.domain.services.StepIoMapping.input(step, process, id, typedScope, variables);
            } catch (io.mateu.workflow.domain.services.StepIoMapping.MappingException e) {
                send(new TaskLogEmitted(id, MessageType.Error,
                        "Step " + step.name() + ": the input could not be rendered: " + e.getMessage()));
                updateStatus(StepExecutionStatus.ERROR);
                return this;
            }
            this.variables = variables;
        }
        if (StepType.START.equals(step.type()) || StepType.FORK.equals(step.type())
                || StepType.JOIN.equals(step.type()) || StepType.CHOICE.equals(step.type())) {
            // Pure control-flow nodes involve no worker: START marks the entry point, FORK's
            // fan-out, JOIN's barrier and CHOICE's exclusive split are entirely the orchestrator's
            // eligibility rules (preconditions), so the node itself just completes instantly when
            // started.
            send(new TaskLogEmitted(id, MessageType.Info,
                    step.type() + " step " + step.name() + " passed through."));
            updateStatus(StepExecutionStatus.COMPLETED);
            return this;
        } else if (StepType.USER_TASK.equals(step.type())) {
            if (step.formId() == null || step.formId().isEmpty()) {
                send(new TaskLogEmitted(id, MessageType.Error, "Step " + step.name() + " has no form id defined."));
                // updateStatus (not a bare assignment) so StepExecutionStatusChanged is
                // emitted and the normal failure pipeline (retry/compensation/process
                // status) engages instead of freezing the process.
                updateStatus(StepExecutionStatus.ERROR);
                return this;
            }
            // Who the task is for, rendered now from the process (an iteration's item included) — the
            // forms engine receives the result, never an expression. One that cannot be rendered
            // fails the step with the reason, like an HTTP_CALL whose request cannot be.
            io.mateu.workflow.dtos.humantasks.HumanTaskAssignment assignment;
            try {
                assignment = io.mateu.workflow.domain.services.HumanTaskAssignments.resolve(step, process, id, typedScope);
            } catch (IllegalArgumentException | io.mateu.workflow.template.Templates.TemplateException e) {
                send(new TaskLogEmitted(id, MessageType.Error,
                        "Step " + step.name() + ": the task assignment could not be rendered: " + e.getMessage()));
                updateStatus(StepExecutionStatus.ERROR);
                return this;
            }
            var taskVariables = new ArrayList<>(processVariables(variables, io.mateu.workflow.dtos.ReservedVariables.FORM_ID));
            taskVariables.add(new Variable(io.mateu.workflow.dtos.ReservedVariables.FORM_ID, step.formId()));
            taskVariables.add(new Variable(io.mateu.workflow.dtos.humantasks.HumanTaskAssignment.VARIABLE, assignment.toJson()));
            this.variables = taskVariables;
            if (assignment.restricted()) {
                send(new TaskLogEmitted(id, MessageType.Info, "Task " + step.name() + " assigned"
                        + (assignment.assignee() == null ? "" : " to " + assignment.assignee())
                        + (assignment.candidateUsers().isEmpty() ? "" : ", candidate users " + assignment.candidateUsers())
                        + (assignment.candidateGroups().isEmpty() ? "" : ", candidate groups " + assignment.candidateGroups())
                        + "."));
            }
            send(new TaskExecutionRequested(id, processId, workflowDefinitionId, stepId,
                    io.mateu.workflow.domain.services.BuiltInTasks.taskIdOf(StepType.USER_TASK), taskVariables.stream()
                    .map(variable -> new io.mateu.workflow.dtos.Variable(variable.name(), variable.value()))
                    .toList(), dispatchCount));
        } else if (StepType.WAIT_FOR_MESSAGE.equals(step.type())) {
            // A message catch involves no worker: the step just stays PENDING and
            // CorrelateMessageUseCase completes it when a matching MessageReceived
            // arrives. The wait is durable — only persisted state is involved.
            if (step.messageName() == null || step.messageName().isBlank()) {
                send(new TaskLogEmitted(id, MessageType.Error,
                        "Step " + step.name() + " has no message name defined."));
                // updateStatus (not a bare assignment) so the normal failure pipeline
                // engages instead of freezing the process — same as USER_TASK above.
                updateStatus(StepExecutionStatus.ERROR);
                return this;
            }
            // Materialise what this step is waiting for, so an arriving message can find it by
            // index. A correlation expression that will not evaluate yields a null key, which
            // matches nothing — the same fail-closed outcome as evaluating it on arrival.
            var expectedKey = MessageCorrelation.expectedKey(step, process);
            if (failedOnItsKey(step, expectedKey)) {
                return this;
            }
            this.awaitingMessageName = step.messageName();
            this.awaitingCorrelationKey = expectedKey;
            send(new TaskLogEmitted(id, MessageType.Info,
                    "Waiting for message '" + step.messageName() + "' on step " + step.name() + "."));
            // Announce the subscription so a sharded router can send a matching message straight to
            // this shard (layer 2). A null key matches nothing, so there is nothing to route to.
            if (this.awaitingCorrelationKey != null) {
                send(new io.mateu.workflow.dtos.events.domain.MessageSubscriptionChanged(
                        id, this.awaitingMessageName, this.awaitingCorrelationKey, true, processId));
            }
        } else if (StepType.SEND_MESSAGE.equals(step.type())) {
            // A message throw involves no worker: compute the target correlation key, emit
            // the MessageReceived through the outbox and complete immediately. Delivery is
            // fire-and-forget — it is not acknowledged, and a message that matches no
            // waiting process is discarded on the receiving side (not buffered).
            if (step.messageName() == null || step.messageName().isBlank()
                    || step.correlationExpression() == null || step.correlationExpression().isBlank()) {
                send(new TaskLogEmitted(id, MessageType.Error,
                        "Step " + step.name() + " must define a messageName and a correlationExpression."));
                // updateStatus (not a bare assignment) so the normal failure pipeline
                // engages instead of freezing the process — same as USER_TASK above.
                updateStatus(StepExecutionStatus.ERROR);
                return this;
            }
            var correlationKey = MessageCorrelation.expectedKey(step, process);
            if (correlationKey == null) {
                // Fail loud, unlike guard evaluation: a send whose key cannot be computed
                // cannot fulfil its purpose, and dropping the message silently would leave
                // no trace of the failure.
                send(new TaskLogEmitted(id, MessageType.Error,
                        "Step " + step.name() + ": correlation expression '"
                                + step.correlationExpression() + "' could not be evaluated."));
                updateStatus(StepExecutionStatus.ERROR);
                return this;
            }
            var messageVariables = step.messageVariables() == null ? List.<io.mateu.workflow.dtos.Variable>of()
                    : variables.stream()
                            .filter(variable -> step.messageVariables().contains(variable.name()))
                            .map(variable -> new io.mateu.workflow.dtos.Variable(variable.name(), variable.value()))
                            .toList();
            send(new MessageReceived(step.messageName(), correlationKey, messageVariables)
                    // Rides the outbox: relayed twice, it is still one message.
                    .withDeliveryId(java.util.UUID.randomUUID().toString()));
            send(new TaskLogEmitted(id, MessageType.Info,
                    "Message '" + step.messageName() + "' sent with correlation key '" + correlationKey + "'."));
            updateStatus(StepExecutionStatus.COMPLETED);
            return this;
        } else if (StepType.TIMER.equals(step.type())) {
            // A timer involves no worker: the step just stays PENDING and the timer
            // scheduler completes it once the due moment passes. The due moment is
            // recomputed from persisted state, so the wait survives restarts.
            try {
                var started = EngineClock.zoned(startedAt);
                var due = step.dueMoment(started, variables);
                var dueAt = due.toLocalDateTime();
                if (step.until() != null && !due.isAfter(started) && step.until().timesOutIfPast()) {
                    // The moment had already passed when the step started (a booking made too late
                    // for "3 days before check-in"), and the definition asked not to fire it anyway:
                    // a timeout, which goes down onTimeoutStepId if there is one and fails otherwise.
                    // Final — a retry would find the same past moment.
                    send(new TaskLogEmitted(id, MessageType.Error,
                            "Timer " + step.name() + ": its moment (" + step.until().describe() + ") had already passed ("
                                    + dueAt + ") when the step started."));
                    updateStatus(StepExecutionStatus.TIMEOUT, true);
                    return this;
                }
                send(new TaskLogEmitted(id, MessageType.Info,
                        "Timer armed for step " + step.name() + ", due at " + dueAt
                                + (step.until() == null ? "" : " (" + step.until().describe() + " → "
                                        + step.until().resolveZoned(variables).zoned() + ")")
                                + "."));
            } catch (IllegalArgumentException e) {
                send(new TaskLogEmitted(id, MessageType.Error,
                        "Step " + step.name() + ": " + e.getMessage()));
                // updateStatus (not a bare assignment) so the normal failure pipeline
                // engages instead of freezing the process — same as USER_TASK above.
                updateStatus(StepExecutionStatus.ERROR);
                return this;
            }
        } else if (StepType.PROCESS.equals(step.type())) {
            // The child workflow is the one the step names, or the one its inline body becomes inside
            // this step's own definition (see EmbeddedProcessDefinitions) — which CreateProcessUseCase
            // builds from this process's snapshot, as nothing in the repository holds it.
            var childDefinitionId = io.mateu.workflow.domain.services.EmbeddedProcessDefinitions
                    .childDefinitionIdOf(process.getWorkflowDefinitionId(), step);
            if (childDefinitionId == null) {
                send(new TaskLogEmitted(id, MessageType.Error,
                        "Step " + step.name() + " has no child workflow definition id defined."));
                // updateStatus (not a bare assignment) so the normal failure pipeline
                // engages instead of freezing the process — same as USER_TASK above.
                updateStatus(StepExecutionStatus.ERROR);
                return this;
            }
            // A child workflow involves no worker: the step stays PENDING and
            // NotifyParentStepService completes it when the child process reaches a terminal
            // status. The deterministic businessKey "parent:<stepExecutionId>" makes
            // redeliveries idempotent (CreateProcessUseCase dedupes by businessKey).
            send(new ProcessCreationRequested(childDefinitionId, "parent:" + id,
                    variables.stream()
                            .map(variable -> new io.mateu.workflow.dtos.Variable(variable.name(), variable.value()))
                            .toList(),
                    id));
            send(new TaskLogEmitted(id, MessageType.Info,
                    "Started child process of workflow '" + childDefinitionId
                            + "' for step " + step.name() + "."));
        } else if (StepType.RULE.equals(step.type())) {
            if (step.ruleId() == null || step.ruleId().isEmpty()) {
                send(new TaskLogEmitted(id, MessageType.Error, "Step " + step.name() + " has no rule id defined."));
                // updateStatus (not a bare assignment) so the normal failure pipeline
                // engages instead of freezing the process — same as USER_TASK above.
                updateStatus(StepExecutionStatus.ERROR);
                return this;
            }
            var taskVariables = new ArrayList<>(processVariables(variables, io.mateu.workflow.dtos.ReservedVariables.RULE_ID));
            taskVariables.add(new Variable(io.mateu.workflow.dtos.ReservedVariables.RULE_ID, step.ruleId()));
            this.variables = taskVariables;
            send(new TaskExecutionRequested(id, processId, workflowDefinitionId, stepId,
                    io.mateu.workflow.domain.services.BuiltInTasks.taskIdOf(StepType.RULE), taskVariables.stream()
                    .map(variable -> new io.mateu.workflow.dtos.Variable(variable.name(), variable.value()))
                    .toList(), dispatchCount));
        } else if (StepType.LOCK.equals(step.type()) || StepType.UNLOCK.equals(step.type())) {
            // A lock step involves no worker: the step stays PENDING and the step-over use case,
            // which has the LockService the domain cannot reach, resolves it in the same
            // transaction — acquiring/releasing and then completing it, or parking it in
            // WAITING_ON_LOCK. Here we only validate the key resolves and record the intent; a key
            // that will not evaluate is a misconfiguration, failed loud like the others above.
            var lockKey = io.mateu.workflow.domain.services.LockKeyResolver.resolve(step, process);
            if (lockKey == null) {
                send(new TaskLogEmitted(id, MessageType.Error,
                        "Step " + step.name() + ": lockKey '" + step.lockKey()
                                + "' could not be evaluated."));
                updateStatus(StepExecutionStatus.ERROR);
                return this;
            }
            send(new TaskLogEmitted(id, MessageType.Info,
                    step.type() + " step " + step.name() + " on key '" + lockKey + "'."));
        } else if (StepType.AGENT.equals(step.type())) {
            try {
                if (invocationId == null) invocationId = UUID.randomUUID().toString();
                if (agentRequest == null) {
                    // deadlineAt is engine time (EngineClock.now()), so it is read in the engine clock's zone —
                    // not the JVM's, which a test clock or a container's TZ can set apart from it.
                    var deadline = deadlineAt == null ? null : deadlineAt.atZone(EngineClock.zone())
                            .toInstant().toString();
                    var payload = io.mateu.workflow.domain.services.AgentRequestRenderer.render(step, process, id, deadline, typedScope);
                    var digest = java.security.MessageDigest.getInstance("SHA-256").digest(
                            toJson(payload).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    payload.put("requestDigest", java.util.HexFormat.of().formatHex(digest));
                    agentRequest = toJson(payload);
                }
                this.variables = List.of(new Variable(io.mateu.workflow.domain.services.AgentRequestRenderer.REQUEST_VARIABLE, agentRequest));
                send(new TaskExecutionRequested(id, processId, workflowDefinitionId, stepId,
                        io.mateu.workflow.domain.services.AgentRequestRenderer.TASK_ID,
                        List.of(new io.mateu.workflow.dtos.Variable(io.mateu.workflow.domain.services.AgentRequestRenderer.REQUEST_VARIABLE, agentRequest)), dispatchCount, step.priority(), invocationId));
            } catch (Exception e) {
                send(new TaskLogEmitted(id, MessageType.Error, "Agent request could not be rendered: " + e.getMessage()));
                updateStatus(StepExecutionStatus.ERROR, true);
                return this;
            }
        } else if (StepType.HTTP_CALL.equals(step.type())) {
            // Rendered here, from the process as it stands, then dispatched to the built-in http-call
            // worker task like any worker step (timeouts, retries, compensation, cancellation).
            if (step.awaitsReply() && !armReplyWait(step, process)) {
                return this;
            }
            String request;
            try {
                request = io.mateu.workflow.domain.services.HttpRequestRenderer.render(step, process, id, typedScope);
            } catch (RuntimeException e) {
                send(new TaskLogEmitted(id, MessageType.Error,
                        "Step " + step.name() + ": the HTTP request could not be rendered: " + e.getMessage()));
                updateStatus(StepExecutionStatus.ERROR);
                return this;
            }
            var taskVariables = new ArrayList<>(variables);
            taskVariables.add(new Variable(io.mateu.workflow.domain.services.HttpRequestRenderer.REQUEST_VARIABLE, request));
            this.variables = taskVariables;
            send(new TaskExecutionRequested(id, processId, workflowDefinitionId, stepId,
                    io.mateu.workflow.domain.services.HttpRequestRenderer.TASK_ID, taskVariables.stream()
                    .map(variable -> new io.mateu.workflow.dtos.Variable(variable.name(), variable.value()))
                    .toList(), dispatchCount));
        } else if (StepType.LLM_CALL.equals(step.type())) {
            // The prompts are rendered here, from the process as it stands, then dispatched to the
            // built-in llm-call worker task like any worker step — as HTTP_CALL does.
            String request;
            try {
                request = io.mateu.workflow.domain.services.LlmRequestRenderer.render(step, process, id, typedScope);
            } catch (RuntimeException e) {
                send(new TaskLogEmitted(id, MessageType.Error,
                        "Step " + step.name() + ": the LLM prompt could not be rendered: " + e.getMessage()));
                updateStatus(StepExecutionStatus.ERROR);
                return this;
            }
            var taskVariables = new ArrayList<>(variables);
            taskVariables.add(new Variable(io.mateu.workflow.domain.services.LlmRequestRenderer.REQUEST_VARIABLE, request));
            this.variables = taskVariables;
            send(new TaskExecutionRequested(id, processId, workflowDefinitionId, stepId,
                    io.mateu.workflow.domain.services.LlmRequestRenderer.TASK_ID, taskVariables.stream()
                    .map(variable -> new io.mateu.workflow.dtos.Variable(variable.name(), variable.value()))
                    .toList(), dispatchCount));
        } else if (StepType.PUBLISH_EVENT.equals(step.type())) {
            // The step-over renders the event (it holds the destinations this aggregate cannot reach) and
            // dispatches it to the built-in publish-event task (dispatchPublication), in this same unit of
            // work; the worker sends it and completes the step — or, with an awaitReply, the reply does,
            // its wait armed here before the event is even rendered.
            send(new TaskLogEmitted(id, MessageType.Info, "PUBLISH_EVENT step " + step.name() + " reached."));
            if (step.awaitsReply() && !armReplyWait(step, process)) {
                return this;
            }
        } else if (StepType.CONTINUE_AS_NEW.equals(step.type())) {
            // No worker: the orchestration ends the process here as an END does, and the step-over starts
            // the next run of the chain in the same transaction (StepOverProcessUseCase#continueAsNew).
            send(new TaskLogEmitted(id, MessageType.Info, "CONTINUE_AS_NEW step " + step.name() + " reached."));
        } else if (StepType.TRANSFORM.equals(step.type())) {
            // No worker, as for a REPLY: the step stays PENDING and the step-over use case, which holds
            // the process, renders `set`, writes the variables and completes the step in the same
            // transaction (StepOverProcessUseCase#resolveTransformSteps).
            send(new TaskLogEmitted(id, MessageType.Info, "TRANSFORM step " + step.name() + " reached."));
        } else if (StepType.REPLY.equals(step.type())) {
            // A reply involves no worker: the step stays PENDING and the step-over use case, which
            // holds the process as well as the step, computes the payload, records it on the
            // process and completes the step in the same transaction — the LOCK/UNLOCK pattern.
            send(new TaskLogEmitted(id, MessageType.Info, "REPLY step " + step.name() + " reached."));
        } else {
            // ACTION (and any other worker step): the taskId is the step's task contract reference
            // when it declares one — `<id>@<version>`, already pinned at import — so a worker can
            // resolve its handler by contract rather than by stepId. Empty when no contract is
            // referenced, which is what every ACTION sent before task contracts existed, and what
            // the runtime falls back to stepId for.
            var taskId = io.mateu.workflow.domain.services.BuiltInTasks.taskIdOf(step);
            send(new TaskExecutionRequested(id, processId, workflowDefinitionId, stepId, taskId, variables.stream()
                    .map(variable -> new io.mateu.workflow.dtos.Variable(variable.name(), variable.value()))
                    .toList(), dispatchCount));
        }
        status = StepExecutionStatus.PENDING;
        return this;
    }

    /**
     * Arms the wait of an HTTP_CALL / PUBLISH_EVENT with an {@code awaitReply}: the message and key it
     * waits for are materialised — and the routing subscription announced — on this very step, before
     * the request is dispatched, so they are saved in the unit of work that sends the request and a reply
     * can never arrive ahead of them. False (the step failed) when the reply names no message.
     */
    private boolean armReplyWait(Step step, Process process) {
        var wait = step.messageWait();
        if (wait.messageName() == null || wait.messageName().isBlank()) {
            send(new TaskLogEmitted(id, MessageType.Error,
                    "Step " + step.name() + ": awaitReply has no message name defined."));
            updateStatus(StepExecutionStatus.ERROR);
            return false;
        }
        var expectedKey = MessageCorrelation.expectedKey(wait, process);
        if (failedOnItsKey(step, expectedKey)) {
            return false;
        }
        this.awaitingMessageName = wait.messageName();
        this.awaitingCorrelationKey = expectedKey;
        send(new TaskLogEmitted(id, MessageType.Info,
                "Waiting for reply '" + wait.messageName() + "' on step " + step.name()
                        + (this.awaitingCorrelationKey == null ? " (its correlation expression could not be evaluated:"
                        + " no reply will match)" : " with key '" + this.awaitingCorrelationKey + "'") + "."));
        if (this.awaitingCorrelationKey != null) {
            send(new io.mateu.workflow.dtos.events.domain.MessageSubscriptionChanged(
                    id, this.awaitingMessageName, this.awaitingCorrelationKey, true, processId));
        }
        return true;
    }

    /** Fails this step, saying why, when it cannot wait for {@code key}: the same key would fail it on every retry. */
    private boolean failedOnItsKey(Step step, String key) {
        var why = MessageCorrelation.unusable(key);
        if (why == null) {
            return false;
        }
        send(new TaskLogEmitted(id, MessageType.Error, "Step " + step.name() + ": " + why + "."));
        updateStatus(StepExecutionStatus.ERROR, true);
        return true;
    }

    /**
     * This step's task waits for a permit of its topic's rate limit: it stays PENDING, and the clock of its
     * timeout is not running — it starts when the task is actually dispatched ({@link #withStartedAt}).
     */
    public StepExecution deferredByRateLimit() {
        this.deadlineAt = null;
        send(new TaskLogEmitted(id, MessageType.Info, "Waiting for a permit of the rate limit of topic '"
                + topic() + "' before the task is dispatched."));
        return this;
    }

    /**
     * Dispatches a PUBLISH_EVENT's rendered event to the built-in publish-event task, which sends it to
     * its destination and reports back like any worker. The event travels as a task variable, so a
     * redelivered or re-dispatched task sends the same event, with the same id.
     */
    public void dispatchPublication(io.mateu.workflow.dtos.events.integration.ExternalEventRequested event) {
        var request = io.mateu.workflow.domain.services.ExternalEventRenderer.REQUEST_VARIABLE;
        var taskVariables = new ArrayList<>(variables == null ? List.<Variable>of() : variables.stream()
                .filter(variable -> !request.equals(variable.name())).toList());
        taskVariables.add(new Variable(request, toJson(event)));
        this.variables = taskVariables;
        send(new TaskExecutionRequested(id, processId, workflowDefinitionId, stepId,
                io.mateu.workflow.domain.services.ExternalEventRenderer.TASK_ID, taskVariables.stream()
                .map(variable -> new io.mateu.workflow.dtos.Variable(variable.name(), variable.value()))
                .toList(), dispatchCount));
    }

    /** Queues an event for the outside world on this step, to be written to the outbox with it. */
    public void publish(io.mateu.workflow.dtos.events.integration.ExternalEventRequested event) {
        send(event);
    }

    /** Records an info line in this step's log. */
    public void logInfo(String message) {
        send(new TaskLogEmitted(id, MessageType.Info, message));
    }

    /** Records an error line in this step's log — for failures decided outside {@link #start}. */
    public void logError(String message) {
        send(new TaskLogEmitted(id, MessageType.Error, message));
    }

    public void updateStatus(StepExecutionStatus status) {
        updateStatus(status, false);
    }

    /**
     * Records who holds this execution's task — the worker a RUNNING report names (an HTTP worker's
     * activation does). A redelivery to another worker replaces it; a retry or a rerun clears it.
     * Blank is ignored: the holder stays what it was.
     */
    /** Records the person who did this step (see {@link #actor}); null or blank changes nothing. */
    public void recordActor(String actor) {
        if (actor != null && !actor.isBlank()) {
            this.actor = actor;
        }
    }

    public void assignWorker(String workerId) {
        if (workerId != null && !workerId.isBlank()) {
            this.workerId = workerId;
        }
    }

    /**
     * Announces this execution's current status again, unchanged, so the process is looked at once
     * more by the handler of status changes — which derives everything from persisted state, so an
     * extra look is harmless. Used to wake a parent whose saga rollback waits on a child that has just
     * finished rolling back.
     */
    public void announceStatusAgain() {
        send(new StepExecutionStatusChanged(id, announced(status), List.of(), processId,
                failureNonRetryable, invocationId));
    }

    /**
     * The status a status event carries. A step that waits for its retry or for a lock is announced as PENDING:
     * {@link TaskStatus} is what a task can be in, and has neither.
     */
    static TaskStatus announced(StepExecutionStatus status) {
        return switch (status) {
            case AWAITING_RETRY, WAITING_ON_LOCK -> TaskStatus.PENDING;
            default -> TaskStatus.valueOf(status.name());
        };
    }

    /**
     * @param nonRetryable the failure was declared final by the worker: the engine does not spend
     *                     the step's retries on it
     */
    public void updateStatus(StepExecutionStatus status, boolean nonRetryable) {
        if (StepExecutionStatus.CREATED.equals(status)) {
            // Back to CREATED is a step about to run again: whatever was dispatched before is not
            // the attempt any more, and its late reply must not count.
            this.dispatchCount++;
            // And its next completion is a new one, whose loop condition has not been asked yet.
            this.loopDecision = null;
            if (wasStoppedByTheFailure()) {
                this.variables = without(STOPPED_BY_THE_FAILURE_VARIABLE, variables);
            }
        }
        this.status = status;
        this.failureNonRetryable = nonRetryable;
        if (status.isTerminal()) {
            this.finishedAt = EngineClock.now();
        } else {
            this.finishedAt = null;
        }
        send(new StepExecutionStatusChanged(id, announced(status), List.of(), processId, nonRetryable, invocationId));
        // A WAIT_FOR_MESSAGE step that reaches a terminal status is no longer waiting: drop its
        // routing subscription (keyed by this step, so the delete is idempotent).
        if (status.isTerminal() && awaitingMessageName != null) {
            send(new io.mateu.workflow.dtos.events.domain.MessageSubscriptionChanged(
                    id, awaitingMessageName, awaitingCorrelationKey, false, processId));
        }
    }

    /**
     * Returns this step to the state it was created in, so the process can run it again as if it
     * never had: no attempt behind it, no start, no deadline and nothing subscribed.
     *
     * <p>Distinct from {@link #scheduleRetry(java.time.Duration)}, which is the automatic retry of a step that just
     * failed and deliberately keeps counting attempts against the step's own retry budget. This is
     * an operator restarting a whole process from the beginning, where a step that already
     * succeeded is going to run a second time and its history of the first run is no longer the
     * history of this attempt. The frozen {@code variables} are left alone because
     * {@link #start(Process)} overwrites them with the process's, which is the only thing that
     * could be right by then.
     *
     * <p>Does NOT emit a status change — the caller drives the next cycle — but does log, because
     * a step going from COMPLETED back to CREATED is the kind of thing an operator reading the
     * timeline later needs to see explained.
     */
    public void resetForRerun() {
        resetForRerun("Step " + stepId + " reset to run again from the start of the process");
    }

    /**
     * {@link #resetForRerun()}, logging {@code why} instead — an operator running the process again
     * from one of its steps rather than from the start.
     */
    public void resetForRerun(String why) {
        if (status == StepExecutionStatus.REVIEW_REQUIRED) {
            throw new IllegalStateException("Reconcile the agent invocation before restarting");
        }
        this.invocationId = null;
        this.agentRequest = null;
        this.agentHoldReason = null;
        this.lastAgentStateSequence = null;
        this.failureNonRetryable = false;
        this.dispatchCount++;
        this.loopDecision = null;
        if (parentExecutionId == null) {
            // A container starts over: its iterations are discarded by the restart and it
            // materialises new ones when it runs again.
            this.scopeJson = null;
            this.outputJson = null;
        }
        if (isRetakingItsLock()) {
            this.variables = without(RETAKING_LOCK_VARIABLE, variables);
        }
        this.status = StepExecutionStatus.CREATED;
        this.startedAt = null;
        this.finishedAt = null;
        this.attemptCount = 0;
        this.deadlineAt = null;
        this.awaitingMessageName = null;
        this.awaitingCorrelationKey = null;
        this.workerId = null;
        send(new TaskLogEmitted(id, MessageType.Info, why));
    }

    /**
     * Schedules a new attempt after a backoff delay instead of re-dispatching immediately.
     * Increments {@code attemptCount}, parks the step in {@link StepExecutionStatus#AWAITING_RETRY}
     * with {@code deadlineAt} set to {@code now + backoff}, and logs it. The timeout scheduler wakes
     * the step once the deadline passes and {@link #releaseForRetry()} returns it to CREATED so the
     * process re-dispatches it. A zero or negative backoff still parks the step for the scheduler's
     * next tick rather than spinning here — a failing worker must never be hammered in a tight loop.
     *
     * <p>Does NOT emit a {@code StepExecutionStatusChanged} — the step is not yet running again and
     * the wait is driven off {@code deadlineAt}, not off the normal status pipeline.
     */
    public void scheduleRetry(java.time.Duration backoff) {
        this.attemptCount++;
        this.status = StepExecutionStatus.AWAITING_RETRY;
        this.finishedAt = null;
        this.workerId = null;
        var delay = backoff == null || backoff.isNegative() ? java.time.Duration.ZERO : backoff;
        this.deadlineAt = EngineClock.after(delay);
        send(new TaskLogEmitted(id, MessageType.Info,
                "Auto-retry attempt " + attemptCount + " for step " + stepId
                        + " scheduled in " + delay.toMillis() + " ms (at " + deadlineAt + ")"));
    }

    /**
     * Returns a step parked in {@link StepExecutionStatus#AWAITING_RETRY} to CREATED so the process
     * can dispatch it again. Keeps {@code attemptCount} (this is a retry, not a fresh run) and clears
     * the backoff deadline; {@link #start(Process)} arms a new one. Does NOT emit a domain event —
     * the caller drives the next step-over.
     */
    /**
     * The cancellation of this step's current dispatch. It names the attempt, so a worker that receives it
     * after the step was retried does not drop the retry (see {@code CancelledTasks}).
     */
    public io.mateu.workflow.dtos.events.integration.TaskCancellationRequested cancellation() {
        return new io.mateu.workflow.dtos.events.integration.TaskCancellationRequested(id, invocationId, dispatchCount);
    }

    public void releaseForRetry() {
        this.dispatchCount++;
        this.status = StepExecutionStatus.CREATED;
        this.finishedAt = null;
        this.deadlineAt = null;
        send(new TaskLogEmitted(id, MessageType.Info,
                "Backoff elapsed; re-dispatching step " + stepId + " (attempt " + attemptCount + ")"));
    }

    /**
     * Parks a LOCK step in {@link StepExecutionStatus#WAITING_ON_LOCK}: it could not take its lock
     * and is queued behind the current holder. Set directly, without a {@code StepExecutionStatusChanged}
     * — like {@link #scheduleRetry(java.time.Duration)}, the wait is not driven off the status
     * pipeline (nothing should re-dispatch it); the holder's release wakes it, completing the step
     * through the ordinary update path. {@code WAITING_ON_LOCK} is also absent from the wire
     * {@code TaskStatus}, so it must not go through {@link #updateStatus(StepExecutionStatus)}.
     */
    // ------------------------------------------------------------------ loops and multi-instance

    /** Whether this is a forEach iteration. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isIteration() {
        return parentExecutionId != null;
    }

    /**
     * How an iteration is named to a person: its forEach label ({@code "Room 101"}) when it has one,
     * {@code "item 2"} otherwise. A compensation's iteration carries the label of the run it undoes.
     */
    public String iterationName() {
        return itemLabel != null && !itemLabel.isBlank() ? itemLabel
                : "item " + (itemIndex == null ? "?" : itemIndex);
    }

    /** {@code "Iteration 2"}, or {@code "Iteration 2 (Room 101)"} when the iteration has a label. */
    public String iterationPhrase() {
        return "Iteration " + itemIndex
                + (itemLabel != null && !itemLabel.isBlank() ? " (" + itemLabel + ")" : "");
    }

    /**
     * Whether this is a forEach container: a top-level execution of a step with a {@code forEach}, or
     * one that runs a compensation over several units (it then carries a scope).
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isContainer() {
        if (parentExecutionId != null) {
            return false;
        }
        if (scopeJson != null) {
            return true;
        }
        try {
            return stepJson != null && pojoFromJson(stepJson, Step.class).forEach() != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Whether analytics counts this execution as a run of its step: every execution but a started
     * forEach container (a top-level execution carrying a scope), whose iterations are the runs —
     * so a forEach of N items is N runs, not N + 1, and its duration is not the iterations' sum
     * counted again. Decided on stored columns only, so the JPA queries ask exactly the same:
     * {@code not (parentExecutionId is null and scopeJson is not null)}.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isRunOfItsStep() {
        return !(parentExecutionId == null && scopeJson != null);
    }

    /** This execution's scope (see {@link #scopeJson}), as strings; empty when it has none. */
    public java.util.Map<String, String> scope() {
        var scope = io.mateu.workflow.domain.services.MultiInstance.stringMap(scopeJson);
        if (scope.containsKey(PLAIN_SCOPE)) {
            scope = new java.util.LinkedHashMap<>(scope);
            scope.remove(PLAIN_SCOPE);
        }
        return scope;
    }

    /** In a scope: its names are process variables as they stood, not an iteration's item and index. */
    public static final String PLAIN_SCOPE = "__plain";

    /**
     * This scope as templates read it: an iteration's JSON as structure. Empty when the scope is made of
     * process variables as they stood: a template reads those as it reads any variable of the process.
     */
    public java.util.Map<String, Object> typedScope() {
        var scope = io.mateu.workflow.domain.services.MultiInstance.stringMap(scopeJson);
        return scope.containsKey(PLAIN_SCOPE) ? java.util.Map.of()
                : io.mateu.workflow.domain.services.MultiInstance.typed(scope);
    }

    /** What this iteration reported (see {@link #outputJson}); empty when nothing yet. */
    public java.util.Map<String, String> output() {
        return io.mateu.workflow.domain.services.MultiInstance.stringMap(outputJson);
    }

    /** How many iterations this container runs, or -1 when it has not materialised them. */
    public int totalIterations() {
        var total = scope().get("total");
        try {
            return total == null ? -1 : Integer.parseInt(total);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** For a compensation container, the step whose units it undoes; null otherwise. */
    public String compensatedStepId() {
        return scope().get("compensates");
    }

    /**
     * For a compensation container, the ids of the units it undoes; null when it did not record them
     * (one started by an engine before 2.39, or not a compensation container).
     */
    public List<String> compensatedUnitIdsInOrder() {
        var units = scope().get("units");
        if (units == null || units.isBlank()) {
            return null;
        }
        return List.of(units.split(","));
    }

    /** As {@link #compensatedUnitIdsInOrder()}, as a set. */
    public java.util.Set<String> compensatedUnitIds() {
        var units = scope().get("units");
        if (units == null || units.isBlank()) {
            return null;
        }
        return java.util.Set.of(units.split(","));
    }

    /**
     * Marks a compensation run over several units as a <b>cleanup</b>: it undoes the completed work of
     * a branch the flow abandoned — the losing branch of an XOR join, or a branch cut short because
     * another one reached END — in a process that has not failed. Not a saga rollback: it neither moves
     * the process status nor triggers one, and when it fails it is an incident to look at (it shows in
     * the Errors tab), not a failure of the process.
     *
     * @param reason what abandoned the branch, e.g. {@code xor:<joinStepId>} or {@code end:<endStepId>}
     */
    public void markCleanup(String reason) {
        var scope = new java.util.LinkedHashMap<String, String>(scope());
        scope.put("cleanup", reason);
        this.scopeJson = io.mateu.workflow.domain.services.MultiInstance.toJson(scope);
        send(new TaskLogEmitted(id, MessageType.Info, compensatedStepId() == null
                ? "Cleanup (" + reason + "): step " + stepId + " goes on undoing the completed work of an abandoned branch."
                : "Cleanup compensation of step " + compensatedStepId()
                + " (" + reason + "): undoing the completed work of an abandoned branch."));
    }

    /**
     * Marks a compensation run that undoes the one run of an ordinary step: what it reports goes to the
     * process, as what any step reports does. A run over several units keeps its reports to itself.
     */
    public void reportToProcess() {
        var scope = new java.util.LinkedHashMap<String, Object>(scope());
        scope.put("reports", "process");
        this.scopeJson = io.mateu.workflow.domain.services.MultiInstance.toJson(scope);
    }

    /** Whether this is a compensation run marked with {@link #reportToProcess()}. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean reportsToProcess() {
        return parentExecutionId == null && scopeJson != null && compensatedStepId() != null
                && scope().containsKey("reports");
    }

    /** Whether this is a cleanup compensation run (see {@link #markCleanup(String)}). */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isCleanupCompensation() {
        return parentExecutionId == null && scopeJson != null && scope().containsKey("cleanup");
    }

    /**
     * Records the answer of a worker — or of a child process — that completed this run after the engine
     * had already cancelled it: a forEach iteration (its forEach failed fast, or stopped because the
     * process failed), or a step on a parallel branch of a process whose rollback cancelled it. The
     * cancellation raced with the work and lost: the unit of work exists, so it is kept as a completed
     * run — with what it reported — for the saga to compensate, instead of being dropped and left
     * behind in the system it was done in.
     *
     * <p>What it reported goes to the run's own output, never to the process variables: the process
     * has failed and its variables describe that; the compensation that undoes this run sees the
     * output laid over them (as an iteration's compensation always has).
     */
    public void completeAfterCancellation(List<Variable> reported) {
        recordOutput(reported);
        send(new TaskLogEmitted(id, MessageType.Info, (isIteration() ? iterationPhrase() + " of step " : "Step ")
                + stepId + " completed after it had been cancelled: kept as a completed run, so the saga compensates it."));
        updateStatus(StepExecutionStatus.COMPLETED);
    }

    /**
     * Starts this execution as a container of {@code total} iterations: no task of its own, no
     * deadline (each iteration has its own), PENDING until its iterations say otherwise.
     *
     * @param compensates for a compensation run over several units, the step it undoes; else null
     */
    public void beginIterations(Process process, int total, String compensates) {
        beginIterations(process, total, compensates, null);
    }

    /**
     * As {@link #beginIterations(Process, int, String)}, for a compensation run over several units that
     * records which units it undoes ({@code unitIds}, in run order), so a unit that completes only after
     * this run was decided — an iteration whose late answer arrived after it had been cancelled — is
     * recognised as not yet undone (see {@link #compensatedUnitIds()}).
     */
    public void beginIterations(Process process, int total, String compensates, List<String> unitIds) {
        this.dispatchCount++;
        this.variables = process.getVariables() == null ? List.of() : process.getVariables();
        this.startedAt = EngineClock.now();
        this.finishedAt = null;
        this.deadlineAt = null;
        var scope = new java.util.LinkedHashMap<String, Object>();
        scope.put("total", total);
        if (compensates != null) {
            scope.put("compensates", compensates);
        }
        if (unitIds != null && !unitIds.isEmpty()) {
            scope.put("units", String.join(",", unitIds));
        }
        this.scopeJson = io.mateu.workflow.domain.services.MultiInstance.toJson(scope);
        this.status = StepExecutionStatus.PENDING;
        send(new TaskLogEmitted(id, MessageType.Info, compensates != null
                ? "Compensating " + total + " completed runs of step " + compensates + ", newest first."
                : "forEach on step " + stepId + ": " + total + (total == 1 ? " iteration." : " iterations.")));
    }

    /** A new iteration of {@code container}, CREATED, with its own id and scope. */
    public static StepExecution iterationOf(StepExecution container, String stepJson, int index,
                                            java.util.Map<String, String> scope) {
        return iterationOf(container, stepJson, index, scope, null);
    }

    /** A new iteration of {@code container}, CREATED, with its own id, scope and label (null for none). */
    public static StepExecution iterationOf(StepExecution container, String stepJson, int index,
                                            java.util.Map<String, String> scope, String label) {
        return StepExecution.builder()
                .id(UUID.randomUUID().toString())
                .processId(container.getProcessId())
                .workflowDefinitionId(container.getWorkflowDefinitionId())
                .stepId(container.getStepId())
                .stepJson(stepJson)
                .variables(List.of())
                .status(StepExecutionStatus.CREATED)
                .order(container.getOrder())
                .iteration(container.getIteration())
                .injectedByStepExecutionId(container.getInjectedByStepExecutionId())
                .parentExecutionId(container.getId())
                .itemIndex(index)
                .scopeJson(io.mateu.workflow.domain.services.MultiInstance.toJson(scope))
                .itemLabel(label)
                .build();
    }

    /** The next pass of a loop over this execution's step: same frozen step, CREATED, one iteration on. */
    public static StepExecution nextPassOf(StepExecution previous) {
        return StepExecution.builder()
                .id(UUID.randomUUID().toString())
                .processId(previous.getProcessId())
                .workflowDefinitionId(previous.getWorkflowDefinitionId())
                .stepId(previous.getStepId())
                .stepJson(previous.getStepJson())
                .variables(List.of())
                .status(StepExecutionStatus.CREATED)
                .order(previous.getOrder())
                .iteration(previous.getIteration() + 1)
                .injectedByStepExecutionId(previous.getInjectedByStepExecutionId())
                .build();
    }

    /** Marks this execution as replaced by a later pass (history from now on). */
    /**
     * A forEach re-plan kept this iteration: its item is still in the list (same key), maybe changed and at
     * another position. Takes the new position, scope and label; a started iteration whose moment follows the
     * process (an {@code until} or {@code deadline} over its item) has it re-rendered, as a change of a process
     * variable would. True when the item itself changed.
     */
    public boolean rescope(int index, java.util.Map<String, String> newScope, String label, Process process) {
        boolean changed = !java.util.Objects.equals(new java.util.LinkedHashMap<>(newScope), new java.util.LinkedHashMap<>(scope()));
        this.itemIndex = index;
        this.itemLabel = label;
        this.scopeJson = io.mateu.workflow.domain.services.MultiInstance.toJson(newScope);
        if (changed && startedAt != null && process != null) {
            var step = pojoFromJson(stepJson, Step.class);
            if (followsProcess(step)) {
                var before = deadlineAt;
                var after = deadlineFollowing(process);
                if (after != null && !after.equals(before)) {
                    this.deadlineAt = after;
                    if (before != null) {
                        momentMoved(step, before, after);
                    }
                }
            }
        }
        return changed;
    }

    /** A forEach container re-planned to {@code total} items (see {@code ForEachReplan}); the rest of its scope stays. */
    public void replanned(int total, String why) {
        var scope = new java.util.LinkedHashMap<String, Object>(scope());
        scope.put("total", total);
        this.scopeJson = io.mateu.workflow.domain.services.MultiInstance.toJson(scope);
        logInfo(why);
    }

    public void supersede(String decision) {
        this.superseded = true;
        if (decision != null) {
            this.loopDecision = decision;
        }
    }

    /** Records the latched outcome of this execution's loop condition. */
    public void decideLoop(String decision) {
        this.loopDecision = decision;
    }

    /**
     * Ends a loop that would run past one of its caps: the step fails, finally — a retry would only
     * hit the same cap — so the process's failure handling engages.
     */
    public void exhaustLoop(String reason) {
        this.loopDecision = LOOP_EXHAUSTED;
        send(new TaskLogEmitted(id, MessageType.Error, reason));
        updateStatus(StepExecutionStatus.ERROR, true);
    }

    /**
     * Parks a new pass until {@code wake} (a loop's {@code delay}): AWAITING_RETRY with its wake in
     * {@code deadlineAt}, which the retry scheduler releases like any backoff — without counting an
     * attempt, since nothing failed.
     */
    public void parkUntil(LocalDateTime wake) {
        this.status = StepExecutionStatus.AWAITING_RETRY;
        this.deadlineAt = wake;
        send(new TaskLogEmitted(id, MessageType.Info,
                "Run " + (iteration + 1) + " of step " + stepId + " scheduled at " + wake + "."));
    }

    /** Cancels a step that never started, with no event: nothing was dispatched, nobody to tell. */
    public void cancelQuietly() {
        this.status = StepExecutionStatus.CANCELLED;
        this.finishedAt = EngineClock.now();
    }

    /** Records what this iteration reported, merged over what it reported before. */
    public void recordOutput(List<Variable> reported) {
        if (reported == null || reported.isEmpty()) {
            return;
        }
        var merged = new java.util.LinkedHashMap<String, String>(output());
        reported.forEach(variable -> merged.put(variable.name(), variable.value()));
        this.outputJson = io.mateu.workflow.domain.services.MultiInstance.toJson(merged);
    }

    /**
     * Keeps what an ordinary run reported on the run itself as well, when its step declares a compensation:
     * the report went to the process variables, which the next pass of a loop ({@code repeat}, a
     * {@code loopBack} section) overwrites — and the compensation that undoes <em>this</em> pass needs what
     * this pass reported (the booking it made), not what the last one did. Nothing is kept for a step with
     * no compensation, nor for an iteration or a container, which keep theirs already.
     */
    public void keepOutputForCompensation(List<Variable> reported) {
        if (isIteration() || isContainer() || reported == null || reported.isEmpty() || stepJson == null) {
            return;
        }
        try {
            var step = pojoFromJson(stepJson, Step.class);
            if (step.compensable() && step.compensationStepId() != null && !step.compensationStepId().isBlank()) {
                recordOutput(reported);
            }
        } catch (RuntimeException e) {
            // A step that cannot be read declares nothing.
        }
    }

    /** Completes this container with its collected {@code output} (null when it declares none). */
    public void completeIterations(String collectedOutput, String why) {
        this.outputJson = collectedOutput;
        send(new TaskLogEmitted(id, MessageType.Info, why));
        updateStatus(StepExecutionStatus.COMPLETED);
    }

    /**
     * Fails this execution, final, because its step's type was removed from the engine (it reads back as
     * {@link StepType#REMOVED} from a process persisted by an older version): logged with the error code
     * {@code STEP_TYPE_REMOVED} and what to use instead. No retry spends itself on it; the failure pipeline
     * — compensation, the process ending ERROR, an operator migrating the process — takes it from there.
     */
    public void failRemovedStepType() {
        this.deadlineAt = null;
        send(new TaskLogEmitted(id, MessageType.Error, io.mateu.workflow.analysis.RemovedStepTypes.ERROR_CODE
                + ": step " + stepId + " cannot run on this engine: "
                + io.mateu.workflow.analysis.RemovedStepTypes.message("AGENT_CALL").orElseThrow()));
        updateStatus(StepExecutionStatus.ERROR, true);
    }

    /** Fails this container because of one of its iterations: final, the iteration spent the retries. */
    public void failIterations(StepExecutionStatus status, String why) {
        send(new TaskLogEmitted(id, MessageType.Error, why));
        updateStatus(status, true);
    }

    // ------------------------------------------------------------------ migration (2.31)

    /**
     * Moves this execution onto a step of another version of its definition — an operator migrating
     * the process. It takes the target step's id, frozen copy and position; its id, status, attempts and
     * dispatch number stay, so a task kept at its worker still answers this execution.
     *
     * <p>A started, unfinished step is re-armed against the target: its deadline recomputed from its
     * start (a TIMER keeps the time it has already waited; an AWAITING_RETRY keeps its backoff wake), and
     * its message subscription from the target's wait — announced again, with the old one withdrawn,
     * when the message or its key changed.
     *
     * @param refreshVariables whether the variables frozen at its start are replaced with the process's —
     *                         for a step that waits rather than one whose worker already has them, so a
     *                         timer's {@code untilVariable} the target introduces resolves
     */
    public void migrateTo(String targetStepJson, long position, Process process, boolean refreshVariables, String why) {
        var step = pojoFromJson(targetStepJson, Step.class);
        // A human task keeps the escalation levels that fired (matched by position, the counter in its
        // variables untouched); an escalateTo among them stays its on-timeout route, as escalated() left it.
        var fired = StepType.USER_TASK.equals(step.type()) ? escalationsFired() : 0;
        if (fired > 0) {
            var levels = step.escalations();
            String route = null;
            for (int i = 0; i < Math.min(fired, levels.size()); i++) {
                var escalateTo = levels.get(i).escalateTo();
                if (escalateTo != null && !escalateTo.isBlank()) {
                    route = escalateTo;
                }
            }
            if (route != null) {
                step = step.withOnTimeoutStepId(route);
                targetStepJson = toJson(step);
            }
        }
        this.stepId = step.id();
        this.stepJson = targetStepJson;
        this.order = position;
        boolean started = startedAt != null && status != null && !status.isTerminal()
                && !StepExecutionStatus.CREATED.equals(status);
        if (started) {
            if (refreshVariables && parentExecutionId == null && process != null) {
                this.variables = process.getVariables() == null ? List.of() : process.getVariables();
            }
            if (!StepExecutionStatus.AWAITING_RETRY.equals(status)) {
                this.deadlineAt = migratedDeadline(step, process);
            }
            rearmSubscription(step, process);
        }
        send(new TaskLogEmitted(id, MessageType.Info, why));
    }

    /** The deadline of a started step under {@code step}: from the process's data when it follows them, else from its start. */
    private LocalDateTime migratedDeadline(Step step, Process process) {
        if (isContainer()) {
            return null;
        }
        try {
            LocalDateTime limit;
            if (followsProcess(step) && process != null) {
                var recomputed = local(step.dueMoment(startedMoment(),
                        process.getVariables() == null ? List.of() : process.getVariables()));
                limit = recomputed == null ? deadlineAt : recomputed;
            } else {
                limit = local(step.dueMoment(startedMoment(), variables));
            }
            // A human task's next escalation, from the target's levels, counted from when the task was created.
            var escalation = nextEscalationAt();
            return escalation == null ? limit : limit == null || escalation.isBefore(limit) ? escalation : limit;
        } catch (IllegalArgumentException e) {
            return deadlineAt;
        }
    }

    /** The message subscription under {@code step}, re-announced when it moved. */
    private void rearmSubscription(Step step, Process process) {
        var wait = step.messageWait();
        var waiting = StepExecutionStatus.PENDING.equals(status) && step.awaitsMessage()
                && wait.messageName() != null && !wait.messageName().isBlank();
        var name = waiting ? wait.messageName() : null;
        var key = waiting && process != null ? MessageCorrelation.expectedKey(wait, process) : null;
        if (MessageCorrelation.unusable(key) != null) {
            key = null; // the rearm that follows the migration fails the step for it (rearmedFor)
        }
        if (Objects.equals(name, awaitingMessageName) && Objects.equals(key, awaitingCorrelationKey)) {
            return;
        }
        if (awaitingMessageName != null) {
            send(new io.mateu.workflow.dtos.events.domain.MessageSubscriptionChanged(
                    id, awaitingMessageName, awaitingCorrelationKey, false, processId));
        }
        this.awaitingMessageName = name;
        this.awaitingCorrelationKey = key;
        if (name != null && key != null) {
            send(new io.mateu.workflow.dtos.events.domain.MessageSubscriptionChanged(id, name, key, true, processId));
        }
    }

    /**
     * A step a migration added upstream of where the process already is: recorded COMPLETED without
     * running, so it neither runs late nor holds the flow. Its frozen copy is marked not compensable —
     * it did nothing, so a rollback has nothing of it to undo.
     */
    public static StepExecution passedByMigration(Step step, String processId, int position, String why) {
        var passed = create(step.withCompensable(false), processId, position);
        passed.status = StepExecutionStatus.COMPLETED;
        passed.finishedAt = EngineClock.now();
        passed.send(new TaskLogEmitted(passed.id, MessageType.Info, why));
        return passed;
    }

    /** Moves a history execution (a superseded pass) under its step's new id; its frozen copy stays what ran. */
    public void renameStep(String newStepId) {
        this.stepId = newStepId;
    }

    public void markWaitingOnLock() {
        this.status = StepExecutionStatus.WAITING_ON_LOCK;
        this.finishedAt = null;
    }

    /** The execution variable marking a LOCK that takes again the lock its process gave up (see {@link #retakeLock}). */
    public static final String RETAKING_LOCK_VARIABLE = "__retakingLock";

    /**
     * Sends a LOCK that had completed back to wait for its lock: its process stopped inside the critical section, gave
     * the lock up and goes on now. The step-over takes the lock, or queues for it, on the key it was taken on the first
     * time; the steps of the section that had completed stay so, and the others do not start until then.
     */
    public void retakeLock(String why) {
        var marked = new ArrayList<Variable>(without(RETAKING_LOCK_VARIABLE, variables));
        marked.add(new Variable(RETAKING_LOCK_VARIABLE, "true"));
        this.variables = marked;
        markWaitingOnLock();
        logInfo(why);
    }

    /** Whether this LOCK was sent back by {@link #retakeLock} and has not started afresh since. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isRetakingItsLock() {
        return variables != null && variables.stream().anyMatch(v -> RETAKING_LOCK_VARIABLE.equals(v.name()));
    }

    /** The execution variable naming the child a failed PROCESS step waits for again (see {@link #waitAgainFor}). */
    public static final String WAITS_AGAIN_FOR_VARIABLE = "__waitsAgainFor";

    /**
     * Sends a PROCESS step that failed with its child back to wait for that same child, which an operator has picked
     * up. Not a new run of the step: no child is asked for. Its time limit counts from now.
     *
     * @param process as it goes on: the clock of the step's group is the one it has
     */
    public void waitAgainFor(String childId, Process process) {
        var step = pojoFromJson(stepJson, Step.class);
        var kept = without(WAITS_AGAIN_FOR_VARIABLE, variables);
        if (step.inGroup()) {
            var clock = io.mateu.workflow.domain.services.StepGroups.startedAtVariable(step.group());
            if (process.getVariables() == null || process.getVariables().stream().noneMatch(v -> clock.equals(v.name()))) {
                kept = without(clock, kept);
            }
        }
        var marked = new ArrayList<Variable>(kept);
        marked.add(new Variable(WAITS_AGAIN_FOR_VARIABLE, childId));
        this.variables = marked;
        this.status = StepExecutionStatus.PENDING;
        this.failureNonRetryable = false;
        this.finishedAt = null;
        this.startedAt = EngineClock.now();
        this.deadlineAt = computeDeadline(EngineClock.zoned(startedAt));
        logInfo("Step " + stepId + " waits again for its child process " + childId + ", which runs again.");
    }

    public boolean waitsAgainFor(String childId) {
        return variables != null && variables.stream()
                .anyMatch(v -> WAITS_AGAIN_FOR_VARIABLE.equals(v.name()) && childId.equals(v.value()));
    }

    private static List<Variable> without(String mark, List<Variable> variables) {
        return variables == null ? List.of() : variables.stream().filter(v -> !mark.equals(v.name())).toList();
    }

    /** The execution variable marking a forEach cancelled only because its process failed (see {@link #stopForTheFailure}). */
    public static final String STOPPED_BY_THE_FAILURE_VARIABLE = "__stoppedByTheFailure";

    /**
     * Cancels a forEach at work because another step failed the process. It did nothing wrong and nobody decided
     * against it: if the process goes on after all, so does it (see {@link #wasStoppedByTheFailure}).
     */
    public void stopForTheFailure() {
        var marked = new ArrayList<Variable>(without(STOPPED_BY_THE_FAILURE_VARIABLE, variables));
        marked.add(new Variable(STOPPED_BY_THE_FAILURE_VARIABLE, "true"));
        this.variables = marked;
        updateStatus(StepExecutionStatus.CANCELLED);
        logInfo("forEach on step " + stepId + " stopped: the process failed.");
    }

    /** Whether this forEach is cancelled by {@link #stopForTheFailure} and nothing else. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean wasStoppedByTheFailure() {
        return status == StepExecutionStatus.CANCELLED && variables != null
                && variables.stream().anyMatch(v -> STOPPED_BY_THE_FAILURE_VARIABLE.equals(v.name()));
    }
}
