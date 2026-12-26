package io.mateu.workflow.infra.out.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

@Entity
// Declared here as well as in V45, so a schema ddl-auto creates has the purge's indexes too.
@jakarta.persistence.Table(name = "process_entity", indexes = {
        @jakarta.persistence.Index(name = "idx_process_released_business_key", columnList = "releasedBusinessKey"),
        @jakarta.persistence.Index(name = "idx_process_retention", columnList = "workflowDefinitionId, status, finished"),
        @jakarta.persistence.Index(name = "idx_process_parent_step", columnList = "parentStepExecutionId")
})
@Getter@Setter
@NoArgsConstructor@AllArgsConstructor
public class ProcessEntity {
    @Id
    private String id;

    // UNIQUE, and it stays so: it names the run that holds the key now. A run that handed its key over to a
    // later one (CONTINUE_AS_NEW, a businessKeyPolicy reuse) keeps it in releasedBusinessKey instead (V56) —
    // which is what keeps the constraint every older engine relies on during a rolling upgrade.
    @Column(unique = true)
    private String businessKey;

    private String name;

    @Column(columnDefinition = "TEXT")
    private String variables;

    private String status;

    private int completionPercentage;

    @Column(columnDefinition = "TEXT")
    private String log;

    private String workflowDefinitionId;
    private int workflowDefinitionVersion;
    @Column(columnDefinition = "TEXT")
    private String workflowDefinitionJson;

    private LocalDateTime created;
    private LocalDateTime started;
    private LocalDateTime finished;

    /** Set while the process is PAUSED: the moment it was paused. Null otherwise. */
    private LocalDateTime pausedAt;

    /** Parent PROCESS step execution that spawned this process; null for top-level processes. */
    private String parentStepExecutionId;

    /**
     * Optimistic-locking version. Boxed on purpose: Spring Data reads a null version as "never
     * persisted" and inserts, which is what keeps assigned ids working without a separate
     * existence check.
     */
    @jakarta.persistence.Version
    private Integer version;

    /** The shape before a process could reply: callers that build rows by hand keep compiling. */
    public ProcessEntity(String id, String businessKey, String name, String variables, String status,
                         int completionPercentage, String log, String workflowDefinitionId,
                         int workflowDefinitionVersion, String workflowDefinitionJson,
                         LocalDateTime created, LocalDateTime started, LocalDateTime finished,
                         LocalDateTime pausedAt, String parentStepExecutionId, Integer version) {
        this(id, businessKey, name, variables, status, completionPercentage, log, workflowDefinitionId,
                workflowDefinitionVersion, workflowDefinitionJson, created, started, finished, pausedAt,
                parentStepExecutionId, version, null, null, null, null, null, null);
    }

    /** The reply given to a synchronous caller (see {@code ProcessReply}); all null until then. */
    private String replyStepId;
    @Column(columnDefinition = "TEXT")
    private String replyJson;
    @Column(length = 40)
    private String replyOutcome;
    @Column(length = 40)
    private String replyCompensation;
    @Column(columnDefinition = "TEXT")
    private String replyError;
    private LocalDateTime repliedAt;

    /** CONTINUE_AS_NEW: the run this one continues (V56). */
    private String continuedFromProcessId;
    /** CONTINUE_AS_NEW: the run that continues this one (V56). */
    private String continuedAsProcessId;

    /** The business key of a run that handed it over to a later run; null while it holds it (V56). */
    private String releasedBusinessKey;

    /** Audit only: the stable subject that started the process; never a credential (V57). */
    @Column(length = 255)
    private String initiatingActor;

    @Column(nullable = false)
    private boolean testRun;
    @Column(length = 64)
    private String testRunRequestDigest;

    /** Why the engine rolled this process back from outside (its parent cancelled it); null otherwise (V61). */
    @Column(columnDefinition = "TEXT")
    private String rollbackReason;

    /** An inline body's child: the business key its templates read as businessKey (V62). */
    @Column(length = 255)
    private String inheritedBusinessKey;
    /** A forEach child: the variables, comma separated, that templates read as structure (V62). */
    @Column(length = 1024)
    private String structuredVariables;

    /** Who the process runs for, as JSON (an identity, never a token); null when none was captured (V68). */
    @Column(columnDefinition = "TEXT")
    private String initiatorJson;

    /** When the read model was last told of the process; null when it never was (V73). */
    private LocalDateTime announcedAt;

    /** The row before announcements were kept: none. */
    public ProcessEntity(String id, String businessKey, String name, String variables, String status,
                         int completionPercentage, String log, String workflowDefinitionId,
                         int workflowDefinitionVersion, String workflowDefinitionJson,
                         LocalDateTime created, LocalDateTime started, LocalDateTime finished,
                         LocalDateTime pausedAt, String parentStepExecutionId, Integer version,
                         String replyStepId, String replyJson, String replyOutcome, String replyCompensation,
                         String replyError, LocalDateTime repliedAt, String continuedFromProcessId,
                         String continuedAsProcessId, String releasedBusinessKey, String initiatingActor,
                         boolean testRun, String testRunRequestDigest, String rollbackReason,
                         String inheritedBusinessKey, String structuredVariables, String initiatorJson) {
        this(id, businessKey, name, variables, status, completionPercentage, log, workflowDefinitionId,
                workflowDefinitionVersion, workflowDefinitionJson, created, started, finished, pausedAt,
                parentStepExecutionId, version, replyStepId, replyJson, replyOutcome, replyCompensation,
                replyError, repliedAt, continuedFromProcessId, continuedAsProcessId, releasedBusinessKey,
                initiatingActor, testRun, testRunRequestDigest, rollbackReason, inheritedBusinessKey,
                structuredVariables, initiatorJson, null);
    }

    /** The row before initiators were kept: none. */
    public ProcessEntity(String id, String businessKey, String name, String variables, String status,
                         int completionPercentage, String log, String workflowDefinitionId,
                         int workflowDefinitionVersion, String workflowDefinitionJson,
                         LocalDateTime created, LocalDateTime started, LocalDateTime finished,
                         LocalDateTime pausedAt, String parentStepExecutionId, Integer version,
                         String replyStepId, String replyJson, String replyOutcome, String replyCompensation,
                         String replyError, LocalDateTime repliedAt, String continuedFromProcessId,
                         String continuedAsProcessId, String releasedBusinessKey, String initiatingActor,
                         boolean testRun, String testRunRequestDigest, String rollbackReason,
                         String inheritedBusinessKey, String structuredVariables) {
        this(id, businessKey, name, variables, status, completionPercentage, log, workflowDefinitionId,
                workflowDefinitionVersion, workflowDefinitionJson, created, started, finished, pausedAt,
                parentStepExecutionId, version, replyStepId, replyJson, replyOutcome, replyCompensation,
                replyError, repliedAt, continuedFromProcessId, continuedAsProcessId, releasedBusinessKey,
                initiatingActor, testRun, testRunRequestDigest, rollbackReason, inheritedBusinessKey,
                structuredVariables, null);
    }

    /** The row before inline bodies inherited the item and the business key: neither. */
    public ProcessEntity(String id, String businessKey, String name, String variables, String status,
                         int completionPercentage, String log, String workflowDefinitionId,
                         int workflowDefinitionVersion, String workflowDefinitionJson,
                         LocalDateTime created, LocalDateTime started, LocalDateTime finished,
                         LocalDateTime pausedAt, String parentStepExecutionId, Integer version,
                         String replyStepId, String replyJson, String replyOutcome, String replyCompensation,
                         String replyError, LocalDateTime repliedAt, String continuedFromProcessId,
                         String continuedAsProcessId, String releasedBusinessKey, String initiatingActor,
                         boolean testRun, String testRunRequestDigest, String rollbackReason) {
        this(id, businessKey, name, variables, status, completionPercentage, log, workflowDefinitionId,
                workflowDefinitionVersion, workflowDefinitionJson, created, started, finished, pausedAt,
                parentStepExecutionId, version, replyStepId, replyJson, replyOutcome, replyCompensation,
                replyError, repliedAt, continuedFromProcessId, continuedAsProcessId, releasedBusinessKey,
                initiatingActor, testRun, testRunRequestDigest, rollbackReason, null, null);
    }

    /** The row before engine-requested rollbacks: none. */
    public ProcessEntity(String id, String businessKey, String name, String variables, String status,
                         int completionPercentage, String log, String workflowDefinitionId,
                         int workflowDefinitionVersion, String workflowDefinitionJson,
                         LocalDateTime created, LocalDateTime started, LocalDateTime finished,
                         LocalDateTime pausedAt, String parentStepExecutionId, Integer version,
                         String replyStepId, String replyJson, String replyOutcome, String replyCompensation,
                         String replyError, LocalDateTime repliedAt, String continuedFromProcessId,
                         String continuedAsProcessId, String releasedBusinessKey, String initiatingActor,
                         boolean testRun, String testRunRequestDigest) {
        this(id, businessKey, name, variables, status, completionPercentage, log, workflowDefinitionId,
                workflowDefinitionVersion, workflowDefinitionJson, created, started, finished, pausedAt,
                parentStepExecutionId, version, replyStepId, replyJson, replyOutcome, replyCompensation,
                replyError, repliedAt, continuedFromProcessId, continuedAsProcessId, releasedBusinessKey,
                initiatingActor, testRun, testRunRequestDigest, null);
    }

    /** The row before IDE test runs: an ordinary process, with no request fingerprint. */
    public ProcessEntity(String id, String businessKey, String name, String variables, String status,
                         int completionPercentage, String log, String workflowDefinitionId,
                         int workflowDefinitionVersion, String workflowDefinitionJson,
                         LocalDateTime created, LocalDateTime started, LocalDateTime finished,
                         LocalDateTime pausedAt, String parentStepExecutionId, Integer version,
                         String replyStepId, String replyJson, String replyOutcome, String replyCompensation,
                         String replyError, LocalDateTime repliedAt, String continuedFromProcessId,
                         String continuedAsProcessId, String releasedBusinessKey, String initiatingActor) {
        this(id, businessKey, name, variables, status, completionPercentage, log, workflowDefinitionId,
                workflowDefinitionVersion, workflowDefinitionJson, created, started, finished, pausedAt,
                parentStepExecutionId, version, replyStepId, replyJson, replyOutcome, replyCompensation,
                replyError, repliedAt, continuedFromProcessId, continuedAsProcessId, releasedBusinessKey,
                initiatingActor, false, null);
    }

    /** The row before CONTINUE_AS_NEW (V56): no links. */
    public ProcessEntity(String id, String businessKey, String name, String variables, String status,
                         int completionPercentage, String log, String workflowDefinitionId,
                         int workflowDefinitionVersion, String workflowDefinitionJson,
                         LocalDateTime created, LocalDateTime started, LocalDateTime finished,
                         LocalDateTime pausedAt, String parentStepExecutionId, Integer version,
                         String replyStepId, String replyJson, String replyOutcome, String replyCompensation,
                         String replyError, LocalDateTime repliedAt) {
        this(id, businessKey, name, variables, status, completionPercentage, log, workflowDefinitionId,
                workflowDefinitionVersion, workflowDefinitionJson, created, started, finished, pausedAt,
                parentStepExecutionId, version, replyStepId, replyJson, replyOutcome, replyCompensation, replyError,
                repliedAt, null, null, null, null);
    }

    /** The row before the initiating actor was recorded: none. */
    public ProcessEntity(String id, String businessKey, String name, String variables, String status,
                         int completionPercentage, String log, String workflowDefinitionId,
                         int workflowDefinitionVersion, String workflowDefinitionJson,
                         LocalDateTime created, LocalDateTime started, LocalDateTime finished,
                         LocalDateTime pausedAt, String parentStepExecutionId, Integer version,
                         String replyStepId, String replyJson, String replyOutcome, String replyCompensation,
                         String replyError, LocalDateTime repliedAt, String continuedFromProcessId,
                         String continuedAsProcessId, String releasedBusinessKey) {
        this(id, businessKey, name, variables, status, completionPercentage, log, workflowDefinitionId,
                workflowDefinitionVersion, workflowDefinitionJson, created, started, finished, pausedAt,
                parentStepExecutionId, version, replyStepId, replyJson, replyOutcome, replyCompensation, replyError,
                repliedAt, continuedFromProcessId, continuedAsProcessId, releasedBusinessKey, null);
    }
}
