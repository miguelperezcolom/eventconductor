package io.mateu.workflow.infra.out.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.Id;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/**
 * <p>The indexes are declared here as well as in the Flyway migrations, and that duplication is
 * deliberate. A schema created by {@code ddl-auto} — which is what the embedded path and every
 * test harness use — gets tables from the entities and nothing from the migrations, so without
 * this the engine runs with primary keys only. Every deadline scan, outbox claim and correlation
 * lookup then becomes a sequential scan, and the queries this engine was built around stop being
 * lookups at all. Measured on a cluster where they were missing: PostgreSQL pinned at 750m of CPU
 * and throughput down from tens of process instances a second to about one.
 */
@Entity
@Table(name = "step_execution_entity", indexes = {
        // The timer/timeout scheduler asks for live steps whose deadline has passed.
        @Index(name = "idx_step_exec_deadline", columnList = "deadlineAt"),
        // The timer and timeout checks look up the live steps of one process.
        @Index(name = "idx_step_exec_process_status", columnList = "processId, status"),
        // The scheduler still lists live steps system-wide at boot.
        @Index(name = "idx_step_exec_status", columnList = "status"),
        // An arriving message finds its subscribers by name and correlation key.
        @Index(name = "idx_step_exec_awaiting_message", columnList = "awaitingMessageName, awaitingCorrelationKey"),
        // The lease reaper finds a lock's waiting/holding steps by the key they carry.
        @Index(name = "idx_step_exec_lock", columnList = "lockName, lockKey, status")
})
@Getter@Setter
@NoArgsConstructor@AllArgsConstructor
public class StepExecutionEntity {
    @Id
    private String id;

    String processId;

    String workflowDefinitionId;

    String stepId;

    @Column(columnDefinition = "TEXT")
    String stepJson;

    /**
     * The step's type, lifted out of {@link #stepJson} so it can be queried.
     *
     * <p>Only the stalled-step count needs it, and needs it for a reason worth the column: whether
     * a live step with no deadline is a problem or the entire point depends on what kind of step
     * it is, and asking that question of a JSON blob is not a query any database can serve. Null
     * on rows written before this column existed — see the count query for what that means.
     */
    String stepType;

    @Column(columnDefinition = "TEXT")
    String  variables;

    String status;

    String workerId;

    @Column(name = "_order")
    long order;

    LocalDateTime startedAt;

    LocalDateTime finishedAt;

    int attemptCount;

    LocalDateTime deadlineAt;

    String awaitingMessageName;

    String awaitingCorrelationKey;

    /**
     * The named lock a step in {@code WAITING_ON_LOCK} (or holding one) is bound to, lifted out so
     * the lease reaper can find it and so re-entry after a restart is idempotent. Null for every
     * step that is not a lock step. Wired by the engine in P3.
     */
    String lockName;

    String lockKey;

    /**
     * Optimistic-locking version. Boxed on purpose: Spring Data reads a null version as "never
     * persisted" and inserts, which is what keeps assigned ids working without a separate
     * existence check.
     */
    @jakarta.persistence.Version
    Integer version;

    /**
     * The id of the DYNAMIC step execution that injected this row at runtime, or null for a step
     * created the ordinary way from the definition. Nullable and unindexed: it is read only when
     * walking a single process's steps (which is already an indexed lookup), never queried across
     * processes.
     */
    String injectedByStepExecutionId;

    /** AGENT: the invocation id, stable across redeliveries; null for every other step (V57). */
    @Column(length = 255)
    String invocationId;
    /** AGENT: the request rendered once before the first dispatch; sealed when the process has sensitive variables (V57). */
    @Column(columnDefinition = "TEXT")
    String agentRequest;
    /** AGENT: why the invocation is held for review — TIMEOUT, CANCELLED, END — or null (V57). */
    @Column(length = 255)
    String agentHoldReason;
    /** AGENT: the last state sequence accepted from the runtime (V57). */
    Long lastAgentStateSequence;
    /** Whether the step's failure was final, kept while another branch's review holds the retry decision (V57). */
    @Column(nullable = false)
    boolean failureNonRetryable;

    /** Source compatibility for the previous constructor shape. */
    public StepExecutionEntity(String id, String processId, String workflowDefinitionId, String stepId,
            String stepJson, String stepType, String  variables, String status,
            String workerId, long order, LocalDateTime startedAt, LocalDateTime finishedAt,
            int attemptCount, LocalDateTime deadlineAt, String awaitingMessageName, String awaitingCorrelationKey,
            String lockName, String lockKey, Integer version, String injectedByStepExecutionId,
            Integer dispatchCount, Integer iteration, Boolean superseded, String loopDecision,
            String parentExecutionId, Integer itemIndex, String scopeJson, String outputJson) {
        this(id, processId, workflowDefinitionId, stepId, stepJson, stepType, variables, status,
                workerId, order, startedAt, finishedAt, attemptCount, deadlineAt, awaitingMessageName, awaitingCorrelationKey,
                lockName, lockKey, version, injectedByStepExecutionId, null, null, null, null,
                false, dispatchCount, iteration, superseded, loopDecision, parentExecutionId, itemIndex, scopeJson,
                outputJson);
    }

    /** Source compatibility for the previous constructor shape. */
    public StepExecutionEntity(String id, String processId, String workflowDefinitionId, String stepId,
            String stepJson, String stepType, String  variables, String status,
            String workerId, long order, LocalDateTime startedAt, LocalDateTime finishedAt,
            int attemptCount, LocalDateTime deadlineAt, String awaitingMessageName, String awaitingCorrelationKey,
            String lockName, String lockKey, Integer version, String injectedByStepExecutionId,
            String invocationId, String agentRequest, String agentHoldReason, Long lastAgentStateSequence,
            boolean failureNonRetryable) {
        this(id, processId, workflowDefinitionId, stepId, stepJson, stepType, variables, status,
                workerId, order, startedAt, finishedAt, attemptCount, deadlineAt, awaitingMessageName, awaitingCorrelationKey,
                lockName, lockKey, version, injectedByStepExecutionId, invocationId, agentRequest, agentHoldReason, lastAgentStateSequence,
                failureNonRetryable, null, null, null, null, null, null, null,
                null);
    }

    public StepExecutionEntity(String id, String processId, String workflowDefinitionId, String stepId,
            String stepJson, String stepType, String variables, String status, String workerId, long order,
            LocalDateTime startedAt, LocalDateTime finishedAt, int attemptCount, LocalDateTime deadlineAt,
            String awaitingMessageName, String awaitingCorrelationKey, String lockName, String lockKey,
            Integer version, String injectedByStepExecutionId, String invocationId, String agentRequest,
            String agentHoldReason, Long lastAgentStateSequence) {
        this(id, processId, workflowDefinitionId, stepId, stepJson, stepType, variables, status, workerId,
                order, startedAt, finishedAt, attemptCount, deadlineAt, awaitingMessageName,
                awaitingCorrelationKey, lockName, lockKey, version, injectedByStepExecutionId, invocationId,
                agentRequest, agentHoldReason, lastAgentStateSequence, false);
    }

    public StepExecutionEntity(String id, String processId, String workflowDefinitionId, String stepId,
            String stepJson, String stepType, String variables, String status, String workerId, long order,
            LocalDateTime startedAt, LocalDateTime finishedAt, int attemptCount, LocalDateTime deadlineAt,
            String awaitingMessageName, String awaitingCorrelationKey, String lockName, String lockKey,
            Integer version, String injectedByStepExecutionId, String invocationId, String agentRequest, String agentHoldReason) {
        this(id, processId, workflowDefinitionId, stepId, stepJson, stepType, variables, status, workerId,
                order, startedAt, finishedAt, attemptCount, deadlineAt, awaitingMessageName,
                awaitingCorrelationKey, lockName, lockKey, version, injectedByStepExecutionId, invocationId, agentRequest, agentHoldReason, null);
    }

    public StepExecutionEntity(String id, String processId, String workflowDefinitionId, String stepId,
            String stepJson, String stepType, String variables, String status, String workerId, long order,
            LocalDateTime startedAt, LocalDateTime finishedAt, int attemptCount, LocalDateTime deadlineAt,
            String awaitingMessageName, String awaitingCorrelationKey, String lockName, String lockKey,
            Integer version, String injectedByStepExecutionId, String invocationId, String agentRequest) {
        this(id, processId, workflowDefinitionId, stepId, stepJson, stepType, variables, status, workerId,
                order, startedAt, finishedAt, attemptCount, deadlineAt, awaitingMessageName,
                awaitingCorrelationKey, lockName, lockKey, version, injectedByStepExecutionId, invocationId, agentRequest, null);
    }

    public StepExecutionEntity(String id, String processId, String workflowDefinitionId, String stepId,
            String stepJson, String stepType, String variables, String status, String workerId, long order,
            LocalDateTime startedAt, LocalDateTime finishedAt, int attemptCount, LocalDateTime deadlineAt,
            String awaitingMessageName, String awaitingCorrelationKey, String lockName, String lockKey,
            Integer version, String injectedByStepExecutionId) {
        this(id, processId, workflowDefinitionId, stepId, stepJson, stepType, variables, status, workerId,
                order, startedAt, finishedAt, attemptCount, deadlineAt, awaitingMessageName,
                awaitingCorrelationKey, lockName, lockKey, version, injectedByStepExecutionId, null, null);
    }

    /**
     * Which dispatch of the step is the current one (see {@code StepExecution.dispatchCount}). Boxed:
     * rows written before the column existed read null, which is the same as zero.
     */
    Integer dispatchCount;

    /*
     * Loops and multi-instance (V47). All boxed and nullable: rows written before read as the first
     * pass of an ordinary step. See StepExecution for what each one means.
     */
    Integer iteration;

    Boolean superseded;

    String loopDecision;

    String parentExecutionId;

    Integer itemIndex;

    @Column(columnDefinition = "TEXT")
    String scopeJson;

    @Column(columnDefinition = "TEXT")
    String outputJson;

    /** forEach iteration: what the forEach's label made of its item (V60), sealed like the scope; null without one. */
    @Column(columnDefinition = "TEXT")
    String itemLabel;

    /** The business error code the execution failed with (V64); null without one. */
    String failureCode;

    /** What a scope boundary did on this execution (V64); null otherwise. See StepExecution. */
    String boundaryOutcome;

    /** Source compatibility for the constructor shape before {@code failureCode} and {@code boundaryOutcome}. */
    public StepExecutionEntity(String id, String processId, String workflowDefinitionId, String stepId,
            String stepJson, String stepType, String variables, String status, String workerId, long order,
            LocalDateTime startedAt, LocalDateTime finishedAt, int attemptCount, LocalDateTime deadlineAt,
            String awaitingMessageName, String awaitingCorrelationKey, String lockName, String lockKey,
            Integer version, String injectedByStepExecutionId, String invocationId, String agentRequest,
            String agentHoldReason, Long lastAgentStateSequence, boolean failureNonRetryable,
            Integer dispatchCount, Integer iteration, Boolean superseded, String loopDecision,
            String parentExecutionId, Integer itemIndex, String scopeJson, String outputJson, String itemLabel) {
        this(id, processId, workflowDefinitionId, stepId, stepJson, stepType, variables, status, workerId,
                order, startedAt, finishedAt, attemptCount, deadlineAt, awaitingMessageName,
                awaitingCorrelationKey, lockName, lockKey, version, injectedByStepExecutionId, invocationId,
                agentRequest, agentHoldReason, lastAgentStateSequence, failureNonRetryable, dispatchCount,
                iteration, superseded, loopDecision, parentExecutionId, itemIndex, scopeJson, outputJson, itemLabel,
                null, null);
    }

    /** Source compatibility for the constructor shape before {@code itemLabel}. */
    public StepExecutionEntity(String id, String processId, String workflowDefinitionId, String stepId,
            String stepJson, String stepType, String variables, String status, String workerId, long order,
            LocalDateTime startedAt, LocalDateTime finishedAt, int attemptCount, LocalDateTime deadlineAt,
            String awaitingMessageName, String awaitingCorrelationKey, String lockName, String lockKey,
            Integer version, String injectedByStepExecutionId, String invocationId, String agentRequest,
            String agentHoldReason, Long lastAgentStateSequence, boolean failureNonRetryable,
            Integer dispatchCount, Integer iteration, Boolean superseded, String loopDecision,
            String parentExecutionId, Integer itemIndex, String scopeJson, String outputJson) {
        this(id, processId, workflowDefinitionId, stepId, stepJson, stepType, variables, status, workerId,
                order, startedAt, finishedAt, attemptCount, deadlineAt, awaitingMessageName,
                awaitingCorrelationKey, lockName, lockKey, version, injectedByStepExecutionId, invocationId,
                agentRequest, agentHoldReason, lastAgentStateSequence, failureNonRetryable, dispatchCount,
                iteration, superseded, loopDecision, parentExecutionId, itemIndex, scopeJson, outputJson, null);
    }

    /**
     * Backward-compatible constructor for the callers that predate the lock columns (the write-side
     * mapping in {@code StepExecutionDBRepository}). They arrive null; only lock steps set them,
     * once the engine wires that in. Kept as an overload rather than reordering the fields, the same
     * way {@code Step} evolves its constructors.
     */
    public StepExecutionEntity(String id, String processId, String workflowDefinitionId, String stepId,
            String stepJson, String stepType, String variables, String status, String workerId, long order,
            LocalDateTime startedAt, LocalDateTime finishedAt, int attemptCount, LocalDateTime deadlineAt,
            String awaitingMessageName, String awaitingCorrelationKey, Integer version,
            String injectedByStepExecutionId) {
        this(id, processId, workflowDefinitionId, stepId, stepJson, stepType, variables, status, workerId,
                order, startedAt, finishedAt, attemptCount, deadlineAt, awaitingMessageName,
                awaitingCorrelationKey, null, null, version, injectedByStepExecutionId, null,
                null, null, null, null, null, null, null);
    }

}
