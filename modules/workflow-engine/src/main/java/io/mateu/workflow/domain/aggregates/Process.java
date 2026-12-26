package io.mateu.workflow.domain.aggregates;

import io.mateu.workflow.time.EngineClock;
import io.mateu.uidl.annotations.Hidden;
import io.mateu.uidl.annotations.ReadOnly;
import io.mateu.uidl.interfaces.Identifiable;
import io.mateu.workflow.ddd.AggregateRoot;
import io.mateu.workflow.dtos.events.domain.ProcessCreated;
import io.mateu.core.infra.valuegenerators.UUIDValueGenerator;
import io.mateu.uidl.annotations.Colspan;
import io.mateu.uidl.annotations.GeneratedValue;
import io.mateu.uidl.annotations.HiddenInCreate;
import io.mateu.uidl.annotations.KPI;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.With;

import java.time.LocalDateTime;
import java.util.List;

import static io.mateu.core.infra.JsonSerializer.toJson;

@ReadOnly
@Builder
@Getter
@NoArgsConstructor
@AllArgsConstructor
@With
public class Process extends AggregateRoot implements Identifiable {
    @HiddenInCreate
    @GeneratedValue(UUIDValueGenerator.class)
    private String id;
    private String name;
    @ReadOnly
    private String workflowDefinitionId;
    @ReadOnly
    private int workflowDefinitionVersion;
    @Hidden
    private String workflowDefinitionJson;
    @ReadOnly
    private String businessKey;
    // Not edited through this class: the console shows a process through SimpleProcessViewModel, and
    // the aggregate is @ReadOnly, so the @MasterDetail that stood here opened no form anywhere.
    @Colspan(2)
    private List<Variable> variables;
    @KPI
    private ProcessStatus status;
    @KPI
    private int completionPercentage;
    @ReadOnly
    private LocalDateTime created;
    @ReadOnly
    private LocalDateTime started;
    @ReadOnly
    private LocalDateTime finished;
    /**
     * Set while the process is PAUSED: the moment it was paused. On resume the in-flight step
     * clocks (startedAt) are shifted by the pause duration, freezing timers and timeouts.
     */
    @Hidden
    private LocalDateTime pausedAt;
    /**
     * Set when this process was started by a PROCESS step of a parent process: the id of that
     * parent step execution, notified when this process reaches a terminal status. Null for
     * top-level processes.
     */
    @Hidden
    private String parentStepExecutionId;
    /**
     * Optimistic-locking version, or null for a process that has never been persisted.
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
    @Hidden
    private Integer version;
    /**
     * The answer this process gave its synchronous caller — from a REPLY step, or the one the
     * engine gave on its behalf when it failed, was cancelled, or completed without replying. Null
     * until then. Recorded at most once: the first answer is the one the caller got.
     */
    @Hidden
    private ProcessReply reply;
    /**
     * The run this one continues (CONTINUE_AS_NEW): the previous process of the chain, same business key.
     * Null for a process that started any other way.
     */
    @Hidden
    private String continuedFromProcessId;
    /**
     * The run that continues this one: set when a CONTINUE_AS_NEW step ended this process (COMPLETED,
     * outcome {@code continued}). Null otherwise.
     */
    @Hidden
    private String continuedAsProcessId;
    /**
     * Whether this run has handed its business key over to a later run (a CONTINUE_AS_NEW, or a start the
     * definition's {@code businessKeyPolicy} let reuse the key). It still shows the key; it no longer holds it:
     * the store keeps a released key apart ({@code process_entity.released_business_key}) so the UNIQUE column
     * {@code business_key} names only the run that holds it now.
     */
    @Hidden
    private boolean businessKeyReleased;

    /** Audit only: stable initiator subject. Never a credential or an authorization grant. */
    @Hidden
    private String initiatingActor;

    /** A manually started IDE test; its definition is frozen without publishing it. */
    @Hidden
    private boolean testRun;
    /** Immutable fingerprint of the original test request, not of its mutable process variables. */
    @Hidden
    private String testRunRequestDigest;

    /**
     * Set when the engine rolls this process back from outside: its parent cancelled the PROCESS step
     * that started it while it was still running (the parent is rolling back, its forEach failed fast,
     * or the flow abandoned the branch with {@code compensateLosers}/{@code compensateAbandoned}). The
     * process is then failed without a step of its own having failed: what it has in flight is
     * cancelled and its completed compensable steps are undone, as for any saga rollback. Also set when
     * its own flow reaches an END with {@code compensate: true} — a business decision to undo what the
     * process did, rolled back the same way. Null for every other process — including one an operator
     * cancels, which is not rolled back.
     */
    @Hidden
    private String rollbackReason;

    /**
     * Set on a child an inline PROCESS body ({@code steps:}) became: the business key its templates and
     * guards read as {@code businessKey} — the one of the process that owns the body (itself inherited,
     * for a body inside a body). The child keeps its own key ({@code parent:<id>}, {@link #businessKey})
     * for everything else. Null for every other process, which reads its own. See
     * {@link #templateBusinessKey()}.
     */
    @Hidden
    private String inheritedBusinessKey;

    /**
     * Set on a child a PROCESS step started for one item of its {@code forEach}: the names, comma
     * separated, of the variables that came from the iteration's scope (its {@code as} and
     * {@code indexAs}, and those its parent had itself). Templates and guards read them as structure — a
     * variable holding a JSON object or array is that object or array, so {@code ${room.number}} works
     * in the child as it does in an iteration of any other step. Null for every other process.
     */
    @Hidden
    private String structuredVariables;

    /**
     * Who this process runs for (see {@link io.mateu.workflow.security.Initiator}): captured from the caller
     * when it was created, inherited by its sub-processes and later runs, never changed. Null for a process
     * created before initiators were kept, or by a caller nobody identified. {@link #initiatingActor} is its
     * subject.
     */
    @Hidden
    private io.mateu.workflow.security.Initiator initiator;

    /**
     * The TRANSFORM runs whose variables are in this process, of the last step-over that wrote any. Only a store that
     * keeps the whole process carries it (MongoDB): there the process is written before its steps, and a step-over
     * cut short in between and repeated must not compute them again from its own result. Null otherwise.
     */
    @Hidden
    private List<String> transformsApplied;

    /** What the store read or last saved this process as; its own, never part of the state. Copies carry it. */
    @Hidden
    @With(lombok.AccessLevel.NONE)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private transient Object storeStamp;

    public void storeStamp(Object stamp) {
        this.storeStamp = stamp;
    }

    /**
     * When the read model was last told of this process: the {@code occurredAt} of its last
     * {@code ProcessStatusChanged}. Null when it never was. See {@link #announcedNow()}.
     */
    @Hidden
    private LocalDateTime announcedAt;

    /**
     * The moment to stamp the next announcement with: now, or just after the last one when this pod's clock is
     * behind the one of the pod that made it. The read model keeps the latest, so the order must be that of the
     * process's own changes and not of the clocks. A millisecond, the least every store tells apart.
     */
    public LocalDateTime announcedNow() {
        var now = EngineClock.now();
        var next = announcedAt == null ? null : announcedAt.plus(1, java.time.temporal.ChronoUnit.MILLIS);
        announcedAt = next == null || now.isAfter(next) ? now : next;
        return announcedAt;
    }

    /** This process, last announced at {@code announcedAt}: what a store reads back. */
    public Process announcedAt(LocalDateTime announcedAt) {
        this.announcedAt = announcedAt;
        return this;
    }

    /** Source compatibility for the shape before {@code storeStamp}. */
    public Process(String id, String name, String workflowDefinitionId, int workflowDefinitionVersion,
                   String workflowDefinitionJson, String businessKey, List<Variable> variables,
                   ProcessStatus status, int completionPercentage, LocalDateTime created,
                   LocalDateTime started, LocalDateTime finished, LocalDateTime pausedAt,
                   String parentStepExecutionId, Integer version, ProcessReply reply,
                   String continuedFromProcessId, String continuedAsProcessId, boolean businessKeyReleased,
                   String initiatingActor, boolean testRun, String testRunRequestDigest, String rollbackReason,
                   String inheritedBusinessKey, String structuredVariables,
                   io.mateu.workflow.security.Initiator initiator, List<String> transformsApplied) {
        this(id, name, workflowDefinitionId, workflowDefinitionVersion, workflowDefinitionJson, businessKey,
                variables, status, completionPercentage, created, started, finished, pausedAt,
                parentStepExecutionId, version, reply, continuedFromProcessId, continuedAsProcessId,
                businessKeyReleased, initiatingActor, testRun, testRunRequestDigest, rollbackReason,
                inheritedBusinessKey, structuredVariables, initiator, transformsApplied, null, null);
    }

    /** Source compatibility for the shape before {@code transformsApplied}. */
    public Process(String id, String name, String workflowDefinitionId, int workflowDefinitionVersion,
                   String workflowDefinitionJson, String businessKey, List<Variable> variables,
                   ProcessStatus status, int completionPercentage, LocalDateTime created,
                   LocalDateTime started, LocalDateTime finished, LocalDateTime pausedAt,
                   String parentStepExecutionId, Integer version, ProcessReply reply,
                   String continuedFromProcessId, String continuedAsProcessId, boolean businessKeyReleased,
                   String initiatingActor, boolean testRun, String testRunRequestDigest, String rollbackReason,
                   String inheritedBusinessKey, String structuredVariables,
                   io.mateu.workflow.security.Initiator initiator) {
        this(id, name, workflowDefinitionId, workflowDefinitionVersion, workflowDefinitionJson, businessKey,
                variables, status, completionPercentage, created, started, finished, pausedAt,
                parentStepExecutionId, version, reply, continuedFromProcessId, continuedAsProcessId,
                businessKeyReleased, initiatingActor, testRun, testRunRequestDigest, rollbackReason,
                inheritedBusinessKey, structuredVariables, initiator, null);
    }

    /** Whether the variables of the TRANSFORM run {@code run} are already in this process. */
    public boolean hasTransformApplied(String run) {
        return transformsApplied != null && transformsApplied.contains(run);
    }

    /** Records the TRANSFORM runs whose variables this process carries, for the save that stores them. */
    public void transformsApplied(List<String> runs) {
        this.transformsApplied = List.copyOf(runs);
    }

    /** Source compatibility for processes created before initiators were kept. */
    public Process(String id, String name, String workflowDefinitionId, int workflowDefinitionVersion,
                   String workflowDefinitionJson, String businessKey, List<Variable> variables,
                   ProcessStatus status, int completionPercentage, LocalDateTime created,
                   LocalDateTime started, LocalDateTime finished, LocalDateTime pausedAt,
                   String parentStepExecutionId, Integer version, ProcessReply reply,
                   String continuedFromProcessId, String continuedAsProcessId, boolean businessKeyReleased,
                   String initiatingActor, boolean testRun, String testRunRequestDigest, String rollbackReason,
                   String inheritedBusinessKey, String structuredVariables) {
        this(id, name, workflowDefinitionId, workflowDefinitionVersion, workflowDefinitionJson, businessKey,
                variables, status, completionPercentage, created, started, finished, pausedAt,
                parentStepExecutionId, version, reply, continuedFromProcessId, continuedAsProcessId,
                businessKeyReleased, initiatingActor, testRun, testRunRequestDigest, rollbackReason,
                inheritedBusinessKey, structuredVariables, null);
    }

    /** Source compatibility for processes created before inline bodies inherited the item and the key. */
    public Process(String id, String name, String workflowDefinitionId, int workflowDefinitionVersion,
                   String workflowDefinitionJson, String businessKey, List<Variable> variables,
                   ProcessStatus status, int completionPercentage, LocalDateTime created,
                   LocalDateTime started, LocalDateTime finished, LocalDateTime pausedAt,
                   String parentStepExecutionId, Integer version, ProcessReply reply,
                   String continuedFromProcessId, String continuedAsProcessId, boolean businessKeyReleased,
                   String initiatingActor, boolean testRun, String testRunRequestDigest, String rollbackReason) {
        this(id, name, workflowDefinitionId, workflowDefinitionVersion, workflowDefinitionJson, businessKey,
                variables, status, completionPercentage, created, started, finished, pausedAt,
                parentStepExecutionId, version, reply, continuedFromProcessId, continuedAsProcessId,
                businessKeyReleased, initiatingActor, testRun, testRunRequestDigest, rollbackReason, null, null);
    }

    /**
     * What a template or a guard reads as {@code businessKey}: inside an inline PROCESS body, the key of
     * the process that owns the body (see {@link #inheritedBusinessKey}); this process's own otherwise.
     */
    public String templateBusinessKey() {
        return inheritedBusinessKey != null ? inheritedBusinessKey : businessKey;
    }

    /** The names in {@link #structuredVariables}; empty for a process that has none. */
    public java.util.Set<String> structuredVariableNames() {
        if (structuredVariables == null || structuredVariables.isBlank()) {
            return java.util.Set.of();
        }
        var names = new java.util.LinkedHashSet<String>();
        for (var name : structuredVariables.split(",")) {
            if (!name.isBlank()) {
                names.add(name.strip());
            }
        }
        return names;
    }

    /**
     * The process variables as templates and guards see them: by name, each one's value — read as
     * structure for the variables in {@link #structuredVariables}, as the string it is for the rest.
     */
    public java.util.Map<String, Object> expressionVariables() {
        var structured = structuredVariableNames();
        var values = new java.util.HashMap<String, Object>();
        if (variables != null) {
            variables.forEach(variable -> values.put(variable.name(), structured.contains(variable.name())
                    ? io.mateu.workflow.domain.services.MultiInstance.structured(variable.value())
                    : variable.value()));
        }
        return values;
    }

    /** Source compatibility for processes created before engine-requested rollbacks. */
    public Process(String id, String name, String workflowDefinitionId, int workflowDefinitionVersion,
                   String workflowDefinitionJson, String businessKey, List<Variable> variables,
                   ProcessStatus status, int completionPercentage, LocalDateTime created,
                   LocalDateTime started, LocalDateTime finished, LocalDateTime pausedAt,
                   String parentStepExecutionId, Integer version, ProcessReply reply,
                   String continuedFromProcessId, String continuedAsProcessId, boolean businessKeyReleased,
                   String initiatingActor, boolean testRun, String testRunRequestDigest) {
        this(id, name, workflowDefinitionId, workflowDefinitionVersion, workflowDefinitionJson, businessKey,
                variables, status, completionPercentage, created, started, finished, pausedAt,
                parentStepExecutionId, version, reply, continuedFromProcessId, continuedAsProcessId,
                businessKeyReleased, initiatingActor, testRun, testRunRequestDigest, null, null, null);
    }

    /** Whether the engine asked this process to roll back (see {@link #rollbackReason}). */
    public boolean isRollbackRequested() {
        return rollbackReason != null;
    }

    /** Source compatibility for processes created before IDE test runs. */
    public Process(String id, String name, String workflowDefinitionId, int workflowDefinitionVersion,
                   String workflowDefinitionJson, String businessKey, List<Variable> variables,
                   ProcessStatus status, int completionPercentage, LocalDateTime created,
                   LocalDateTime started, LocalDateTime finished, LocalDateTime pausedAt,
                   String parentStepExecutionId, Integer version, ProcessReply reply,
                   String continuedFromProcessId, String continuedAsProcessId, boolean businessKeyReleased,
                   String initiatingActor) {
        this(id, name, workflowDefinitionId, workflowDefinitionVersion, workflowDefinitionJson, businessKey,
                variables, status, completionPercentage, created, started, finished, pausedAt,
                parentStepExecutionId, version, reply, continuedFromProcessId, continuedAsProcessId,
                businessKeyReleased, initiatingActor, false, null);
    }

    public Process(String id, String name, String workflowDefinitionId, int workflowDefinitionVersion,
                   String workflowDefinitionJson, String businessKey, List<Variable> variables,
                   ProcessStatus status, int completionPercentage, LocalDateTime created,
                   LocalDateTime started, LocalDateTime finished, LocalDateTime pausedAt,
                   String parentStepExecutionId, Integer version, ProcessReply reply) {
        this(id, name, workflowDefinitionId, workflowDefinitionVersion, workflowDefinitionJson, businessKey,
                variables, status, completionPercentage, created, started, finished, pausedAt,
                parentStepExecutionId, version, reply, null, null, false, null);
    }

    /** The shape before the initiating actor was recorded: none. */
    public Process(String id, String name, String workflowDefinitionId, int workflowDefinitionVersion,
                   String workflowDefinitionJson, String businessKey, List<Variable> variables,
                   ProcessStatus status, int completionPercentage, LocalDateTime created,
                   LocalDateTime started, LocalDateTime finished, LocalDateTime pausedAt,
                   String parentStepExecutionId, Integer version, ProcessReply reply,
                   String continuedFromProcessId, String continuedAsProcessId, boolean businessKeyReleased) {
        this(id, name, workflowDefinitionId, workflowDefinitionVersion, workflowDefinitionJson, businessKey,
                variables, status, completionPercentage, created, started, finished, pausedAt,
                parentStepExecutionId, version, reply, continuedFromProcessId, continuedAsProcessId,
                businessKeyReleased, null);
    }

    public static Process create(
            String processId,
            WorkflowDefinition workflowDefinition,
            String businessKey,
            List<Variable> variables) {
        return create(processId, workflowDefinition, businessKey, variables, null);
    }

    public static Process create(
            String processId,
            WorkflowDefinition workflowDefinition,
            String businessKey,
            List<Variable> variables,
            String parentStepExecutionId) {
        variables = withoutReserved(variables);
        var process = Process.builder()
                .id(processId)
                .name(workflowDefinition.name())
                .workflowDefinitionId(workflowDefinition.id())
                .workflowDefinitionJson(toJson(workflowDefinition))
                .workflowDefinitionVersion(workflowDefinition.version())
                .businessKey(businessKey)
                .variables(variables)
                .status(ProcessStatus.PENDING)
                .created(EngineClock.now())
                .parentStepExecutionId(parentStepExecutionId)
                .build();
        process.send(new ProcessCreated(processId, variables.stream()
                .map(variable -> new io.mateu.workflow.dtos.Variable(variable.name(), variable.value()))
                .toList()));
        return process;
    }

    @Override
    public String toString() {
        return businessKey;
    }

        @Override
        public String id() {
            return id;
        }

        public String searchableText() {
        // Never the word "null": a process without a name or a key has nothing there to find.
        return (name == null ? "" : name) + " " + (businessKey == null ? "" : businessKey);
        }

    /**
     * The variables as a process takes them from outside: without the names reserved for the engine
     * ({@link io.mateu.workflow.dtos.ReservedVariables}). What a caller starts a process with, what a
     * parent hands its child, a worker's result, a message, an operator's correction — none of them may
     * write {@code __task}, {@code __escalations} or a group's clock. The engine's own bookkeeping does not
     * come this way: the orchestrator sets it with {@code withVariables}.
     */
    public static List<Variable> withoutReserved(List<Variable> variables) {
        if (variables == null) {
            return List.of();
        }
        if (variables.stream().noneMatch(Process::reserved)) {
            return variables;
        }
        return variables.stream().filter(variable -> !reserved(variable)).toList();
    }

    private static boolean reserved(Variable variable) {
        return variable != null && io.mateu.workflow.dtos.ReservedVariables.isReserved(variable.name());
    }

    /**
     * Writes variables given from outside the engine — a worker's result, a message, an update, an
     * operator's correction. Names reserved for the engine are not written ({@link #withoutReserved}).
     */
    public void updateVariables(List<Variable> variables) {
        if (variables == null) {
            return;
        }
        variables = withoutReserved(variables);
        if (this.variables == null) {
            this.variables = new java.util.ArrayList<>();
        } else if (!(this.variables instanceof java.util.ArrayList)) {
            this.variables = new java.util.ArrayList<>(this.variables);
        }
        variables.forEach(v -> {
            this.variables.removeIf(x -> x.name().equals(v.name()));
        });
        this.variables.addAll(variables);
    }

    /**
     * Deletes the named variables, if present — an operator's correction of a live process
     * ({@code SetProcessVariablesUseCase}). Names it does not hold are ignored.
     */
    public void removeVariables(java.util.Collection<String> names) {
        if (names == null || names.isEmpty() || this.variables == null) {
            return;
        }
        if (!(this.variables instanceof java.util.ArrayList)) {
            this.variables = new java.util.ArrayList<>(this.variables);
        }
        // The engine's own (a group's clock) are not an operator's to delete either.
        this.variables.removeIf(variable -> names.contains(variable.name()) && !reserved(variable));
    }

    /** {@code continued} for a run a CONTINUE_AS_NEW ended (the next run carries on), else null. */
    public String outcome() {
        return continuedAsProcessId != null ? "continued" : null;
    }

    /** Hands this run's business key over to a later run: it keeps showing it, no longer holds it. */
    public void releaseBusinessKey() {
        if (businessKey != null && !businessKey.isBlank()) {
            this.businessKeyReleased = true;
        }
    }

    /** Marks this new process as the run that continues {@code previousRunId} (CONTINUE_AS_NEW). */
    public void continues(String previousRunId) {
        this.continuedFromProcessId = previousRunId;
    }

    /** Ends this run as continued by {@code nextProcessId}: COMPLETED, with the link to its successor. */
    public void continueAs(String nextProcessId) {
        this.continuedAsProcessId = nextProcessId;
    }

    /** Whether this process has already given its (one) reply. */
    public boolean hasReplied() {
        return reply != null;
    }

    /**
     * Records this process's reply, unless it has already replied — the first answer is the one
     * the caller got, so a second one (a REPLY reached after an operator retried a failed process,
     * or a redelivered event) is ignored.
     *
     * @return true if the reply was recorded now
     */
    public boolean recordReply(ProcessReply newReply) {
        if (newReply == null || this.reply != null) {
            return false;
        }
        this.reply = newReply;
        return true;
    }

    public List<Variable> getVariables() {
        return this.variables == null ? List.of() : java.util.Collections.unmodifiableList(this.variables);
    }
}
