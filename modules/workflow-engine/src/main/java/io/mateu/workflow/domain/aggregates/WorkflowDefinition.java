package io.mateu.workflow.domain.aggregates;

import io.mateu.core.infra.valuegenerators.UUIDValueGenerator;
import io.mateu.uidl.StyleConstants;
import io.mateu.uidl.annotations.*;
import io.mateu.uidl.annotations.FormLayout;
import io.mateu.uidl.annotations.Status;
import io.mateu.uidl.data.*;
import io.mateu.uidl.di.MateuBeanProvider;
import io.mateu.uidl.interfaces.HttpRequest;
import io.mateu.uidl.interfaces.Identifiable;
import io.mateu.uidl.interfaces.LookupOptionsSupplier;
import io.mateu.uidl.interfaces.SearchableText;
import io.mateu.uidl.interfaces.VisibilitySupplier;
import io.mateu.workflow.application.usecases.lifecycle.DisableWorkflowDefinitionUseCase;
import io.mateu.workflow.application.usecases.lifecycle.EnableWorkflowDefinitionUseCase;
import io.mateu.workflow.infra.in.ui.WorkflowHome;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;

import java.util.List;
import java.util.Map;

@FormLayout(columns = 5)
@Style(StyleConstants.FULL_WIDTH_WITH_PADDING)
public record WorkflowDefinition(
        @GeneratedValue(UUIDValueGenerator.class)
        @HiddenInEditor
        String id,
        @NotEmpty
        String name,
        @Hidden
        int version,
        @Colspan(2)
        @Stereotype(FieldStereotype.textarea)
        String description,
        boolean limitConcurrentExecutions,
        @Min(0)
        @Hidden("!state.limitConcurrentExecutions")
        int maxConcurrentExecutions,
        @Hidden("!state.limitConcurrentExecutions")
        boolean enqueueOnLimit,
        String cronExpression,
        @Min(0)
        int defaultMaxStepExecutions,
        @Colspan(5)
        @DetailFormCustomisation(position = FormPosition.modalRight, style = "display: block; min-width: 70rem;")
        List<Step> steps,
        // Runtime pause flag: while true, all this definition's processes are held and new
        // instances are created already PAUSED (creation itself is still accepted, cron
        // included). Never in the .ec — toggled through Pause/ResumeWorkflowUseCase.
        @Hidden
        boolean paused,
        /**
         * What this workflow's own definition declares — ACTIVE, DISABLED or ARCHIVED — carried in
         * the file as `status`.
         *
         * <p>It is a floor, not a suggestion: the runtime can take a workflow out of service that
         * the file allows, and cannot put one into service that the file does not. That asymmetry
         * is the point — the file is in version control and reviewed, the toggle is a button — and
         * it is what lets a definition live in the repository without being live.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonProperty("status")
        WorkflowStatus declaredStatus,
        /**
         * What an operator (or the git-import prune, which archives a definition that disappeared
         * from its repository) has decided. Engine state, never file syntax, and preserved across
         * imports rather than overwritten by them.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonIgnore
        WorkflowStatus runtimeStatus,
        /**
         * Flow-authorization: the scopes and roles a caller must hold to CREATE a process of this
         * definition, checked in {@code CreateProcessUseCase} against the caller the door resolved
         * (see {@code AuthorizationContext}), requires-all. Empty (the default) means open — no
         * restriction. What the engine starts for itself — cron, a PROCESS step — is not judged
         * against it. Enforced only when {@code workflow.security.flow-authorization.enabled}.
         */
        List<String> requiredScopes,
        List<String> requiredRoles,
        /**
         * Cap on how many step executions one process instance of this definition may ever hold,
         * runtime injections included (see {@code InjectStepsUseCase}). A per-definition override
         * of the engine-wide {@code workflow.dynamic.max-steps-per-process}: 0 — the default —
         * falls back to that global default; any positive value takes precedence over it. Additive:
         * a definition file (or a row) written before this field existed deserialises to 0.
         */
        @Min(0)
        int maxSteps,
        /**
         * Where each step's node sits on the diagram, by step id — the arrangement whoever authored
         * this workflow made by hand, carried in the file as `layout`.
         *
         * <p>The only component here that says nothing about what the workflow does. It is in the
         * definition rather than beside it because the console draws its graphs from the engine, not
         * from the author's working copy: a layout the engine did not carry would be a layout only
         * the person who made it ever saw.
         *
         * <p>Null when nobody has arranged anything, and null is what the exporter omits — so a file
         * that was never touched by hand stays exactly as its author wrote it. A step id with no
         * entry is placed by the auto-layout, which is also what happens to the steps a DYNAMIC step
         * injects at runtime.
         */
        @Hidden
        Map<String, NodePosition> layout,
        /**
         * Serialize every instance of this definition by a key (process-level lock). Null — the
         * default — means no process-level serialization. Carried in the file as {@code processLock};
         * see {@link ProcessLock}.
         */
        @Colspan(2)
        ProcessLock processLock,
        /**
         * Whether — and how — instances of this definition can be invoked synchronously over HTTP
         * and answered by a REPLY step. Null, the default, means the definition is not
         * sync-invocable (its REPLY steps still record a reply; see {@link SyncInvocation}).
         */
        @Colspan(2)
        SyncInvocation syncInvocation,
        /**
         * Scheduled starts, each with its own cron, zone and initial variables (see
         * {@link CronSchedule}). Null — the default — means none beyond {@link #cronExpression()},
         * which keeps working as the shorthand for one schedule with no variables; both may be set.
         * Rendered by the detail view, not by the generic form.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        List<CronSchedule> schedules,
        /**
         * Event triggers: the domain events that start a process of this definition (see
         * {@link EventTrigger}). Null — the default — means none. Rendered by the detail view, not by
         * the generic form.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        List<EventTrigger> triggers,
        /**
         * Tags: short labels for finding and grouping definitions — and the processes of those
         * definitions — in the console ({@code billing}, {@code team:payments}; see {@code TagRules}).
         * Null — the default — means none. Metadata: changing them mints no version. Rendered by the
         * detail view, not by the generic form.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        List<String> tags,
        /**
         * How long a finished process of this definition is kept before the purge job deletes it —
         * {@code retention: P30D}, or per terminal status {@code retention: { completed: P30D, error: P180D }}
         * (see {@link ProcessRetention}). Null — the default — leaves it to the engine-wide
         * {@code workflow.processes.retention*} defaults, which are off unless configured. Metadata:
         * changing it mints no version, and the purge judges every process by the definition as it is
         * now. Rendered by the detail view, not by the generic form.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        ProcessRetention retention,
        /**
         * Search attributes: named values every process of this definition is indexed by, computed from
         * its variables whenever it is saved — {@code customerId: "${customerId}"}, or
         * {@code amount: { value: "${total}", type: number }} (see {@code SearchAttributeRules}). Kept as
         * the file writes it, so it exports unchanged. Null — the default — means none. Part of the
         * version: a process indexes by the attributes of the version it runs.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Map<String, Object> searchAttributes,
        /**
         * The variables whose values are sensitive — names or globs, {@code [cardNumber, "patient.*"]}
         * (see {@code SensitiveVariableRules}): stored and transported only encrypted, masked in the
         * console, REST and MCP, never a search attribute, kept out of LLM prompts unless a step opts in.
         * Null — the default — means none (a step can still mark its outputs with
         * {@code sensitiveOutputs}). Part of the version: a process protects what the version it runs
         * declares.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        List<String> sensitiveVariables,
        /**
         * The named updates a process of this definition accepts — validated writes to a live process that
         * answer with a result (see {@link UpdateDefinition}). Null — the default — means none. Part of the
         * version: a process accepts the updates of the version it runs. Rendered by the detail view, not by
         * the generic form.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        List<UpdateDefinition> updates,
        /**
         * Per-key flow control of this definition's starts — debounce, throttle, singleton (see
         * {@link StartPolicy}) — applied to REST, MCP and console starts, synchronous invocations, and the
         * event triggers that declare no policy of their own. Null — the default — means none. Part of the
         * version (what starts a workflow is part of it, as its triggers are).
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        StartPolicy startPolicy,
        /**
         * Whether a start may reuse a business key a process of this definition already holds:
         * {@code unique} (the default, as before 2.33), {@code allowAfterFinished}, {@code allowAfterFailed}
         * or {@code terminateRunning} (see {@link BusinessKeyPolicy}). Null means unique and is what the
         * exporter omits.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String businessKeyPolicy,
        /**
         * The groups its steps may belong to ({@code group} on a step): steps that fail, are compensated and
         * route on as one, with an optional timeout of their own (see {@link StepGroup}). Null — the default —
         * means none. Part of the version.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        List<StepGroup> groups,
        /**
         * The namespace its processes and their tasks belong to: what they are listed and filtered by and, with
         * {@code workflow.security.namespaces.enabled}, who sees them (role or scope {@code namespace:<name>}).
         * Null — the default — means none: global, everyone sees it. Part of the version.
         */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String namespace
) implements Identifiable, SearchableText, LookupOptionsSupplier, VisibilitySupplier {

    /**
     * Neither status is ever null inside the record: absent in a file, absent in a row written
     * before the column existed, and absent from a copy made by an older caller all mean active.
     * Defaulting in the accessors instead left the components themselves null, so two definitions
     * that mean the same thing were not equal — which is how a definition stopped round-tripping
     * through its own exporter.
     */
    public WorkflowDefinition {
        declaredStatus = declaredStatus == null ? WorkflowStatus.ACTIVE : declaredStatus;
        runtimeStatus = runtimeStatus == null ? WorkflowStatus.ACTIVE : runtimeStatus;
        // Absent in a file, in an old row, or in a copy from an older caller all mean "no requirement".
        requiredScopes = requiredScopes == null ? List.of() : List.copyOf(requiredScopes);
        requiredRoles = requiredRoles == null ? List.of() : List.copyOf(requiredRoles);
        // Not defaulted to an empty map, unlike the lists above: "nobody arranged this" and
        // "somebody arranged it and then moved every node back" are worth telling apart, and only
        // null is omitted by the exporter's NON_NULL inclusion. An empty map would write
        // `layout: {}` into every file the engine ever exported.
        layout = layout == null ? null : Map.copyOf(layout);
        // Null kept apart from empty for the same reason as the layout: only null is omitted on export.
        schedules = schedules == null ? null : List.copyOf(schedules);
        triggers = triggers == null ? null : List.copyOf(triggers);
        // Trimmed, as written: the author's case is kept, matching is case-insensitive (TagRules).
        tags = tags == null ? null : tags.stream().map(t -> t == null ? null : t.trim()).toList();
        // Order kept (it is the order the console shows them in); null kept apart from empty, as the layout.
        searchAttributes = searchAttributes == null ? null
                : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(searchAttributes));
        // Trimmed, as written; null kept apart from empty so a definition without them exports and hashes as before.
        sensitiveVariables = sensitiveVariables == null ? null
                : sensitiveVariables.stream().map(v -> v == null ? null : v.trim()).toList();
        // Null kept apart from empty, as the layout: only null is omitted on export.
        updates = updates == null ? null : List.copyOf(updates);
        groups = groups == null ? null : List.copyOf(groups);
        namespace = io.mateu.workflow.security.NamespacePolicy.normalise(namespace);
    }

    /** The canonical shape before namespaces: the definition has none. */
    public WorkflowDefinition(String id, String name, int version, String description,
                              boolean limitConcurrentExecutions, int maxConcurrentExecutions,
                              boolean enqueueOnLimit, String cronExpression, int defaultMaxStepExecutions,
                              List<Step> steps, boolean paused, WorkflowStatus declaredStatus,
                              WorkflowStatus runtimeStatus, List<String> requiredScopes,
                              List<String> requiredRoles, int maxSteps, Map<String, NodePosition> layout,
                              ProcessLock processLock, SyncInvocation syncInvocation, List<CronSchedule> schedules,
                              List<EventTrigger> triggers, List<String> tags, ProcessRetention retention,
                              Map<String, Object> searchAttributes, List<String> sensitiveVariables,
                              List<UpdateDefinition> updates, StartPolicy startPolicy, String businessKeyPolicy,
                              List<StepGroup> groups) {
        this(id, name, version, description, limitConcurrentExecutions, maxConcurrentExecutions,
                enqueueOnLimit, cronExpression, defaultMaxStepExecutions, steps, paused, declaredStatus,
                runtimeStatus, requiredScopes, requiredRoles, maxSteps, layout, processLock, syncInvocation,
                schedules, triggers, tags, retention, searchAttributes, sensitiveVariables, updates, startPolicy,
                businessKeyPolicy, groups, null);
    }

    /**
     * The canonical shape before step groups, so every caller of the full constructor keeps compiling and
     * the definition declares none.
     */
    public WorkflowDefinition(String id, String name, int version, String description,
                              boolean limitConcurrentExecutions, int maxConcurrentExecutions,
                              boolean enqueueOnLimit, String cronExpression, int defaultMaxStepExecutions,
                              List<Step> steps, boolean paused, WorkflowStatus declaredStatus,
                              WorkflowStatus runtimeStatus, List<String> requiredScopes,
                              List<String> requiredRoles, int maxSteps, Map<String, NodePosition> layout,
                              ProcessLock processLock, SyncInvocation syncInvocation, List<CronSchedule> schedules,
                              List<EventTrigger> triggers, List<String> tags, ProcessRetention retention,
                              Map<String, Object> searchAttributes, List<String> sensitiveVariables,
                              List<UpdateDefinition> updates, StartPolicy startPolicy, String businessKeyPolicy) {
        this(id, name, version, description, limitConcurrentExecutions, maxConcurrentExecutions,
                enqueueOnLimit, cronExpression, defaultMaxStepExecutions, steps, paused, declaredStatus,
                runtimeStatus, requiredScopes, requiredRoles, maxSteps, layout, processLock, syncInvocation,
                schedules, triggers, tags, retention, searchAttributes, sensitiveVariables, updates, startPolicy,
                businessKeyPolicy, null);
    }

    /** The group {@code id}, or null when this definition declares none by that id. */
    public StepGroup group(String id) {
        if (id == null || groups == null) {
            return null;
        }
        return groups.stream().filter(g -> g != null && id.equals(g.id())).findFirst().orElse(null);
    }

    /**
     * {@code step} as a running process carries it: a step in a group gets the group's definition copied on
     * (see {@link Step#groupSpec()}), so its execution knows the group's timeout and routes without the
     * definition at hand. Every other step is returned as it is.
     */
    public Step runtimeStep(Step step) {
        if (step == null) {
            return null;
        }
        var runtime = namespace == null ? step : step.withNamespace(namespace);
        return runtime.inGroup() ? runtime.withGroupSpec(group(runtime.group())) : runtime;
    }

    /**
     * The canonical shape before flow control (2.33), so every caller of the full constructor keeps compiling and
     * the definition declares no {@code startPolicy} and the default {@code businessKeyPolicy}.
     */
    public WorkflowDefinition(String id, String name, int version, String description,
                              boolean limitConcurrentExecutions, int maxConcurrentExecutions,
                              boolean enqueueOnLimit, String cronExpression, int defaultMaxStepExecutions,
                              List<Step> steps, boolean paused, WorkflowStatus declaredStatus,
                              WorkflowStatus runtimeStatus, List<String> requiredScopes,
                              List<String> requiredRoles, int maxSteps, Map<String, NodePosition> layout,
                              ProcessLock processLock, SyncInvocation syncInvocation, List<CronSchedule> schedules,
                              List<EventTrigger> triggers, List<String> tags, ProcessRetention retention,
                              Map<String, Object> searchAttributes, List<String> sensitiveVariables,
                              List<UpdateDefinition> updates) {
        this(id, name, version, description, limitConcurrentExecutions, maxConcurrentExecutions,
                enqueueOnLimit, cronExpression, defaultMaxStepExecutions, steps, paused, declaredStatus,
                runtimeStatus, requiredScopes, requiredRoles, maxSteps, layout, processLock, syncInvocation,
                schedules, triggers, tags, retention, searchAttributes, sensitiveVariables, updates, null, null);
    }

    /**
     * The canonical shape before updates existed, so every caller of the full constructor keeps
     * compiling and the definition declares none.
     */
    public WorkflowDefinition(String id, String name, int version, String description,
                              boolean limitConcurrentExecutions, int maxConcurrentExecutions,
                              boolean enqueueOnLimit, String cronExpression, int defaultMaxStepExecutions,
                              List<Step> steps, boolean paused, WorkflowStatus declaredStatus,
                              WorkflowStatus runtimeStatus, List<String> requiredScopes,
                              List<String> requiredRoles, int maxSteps, Map<String, NodePosition> layout,
                              ProcessLock processLock, SyncInvocation syncInvocation, List<CronSchedule> schedules,
                              List<EventTrigger> triggers, List<String> tags, ProcessRetention retention,
                              Map<String, Object> searchAttributes, List<String> sensitiveVariables) {
        this(id, name, version, description, limitConcurrentExecutions, maxConcurrentExecutions,
                enqueueOnLimit, cronExpression, defaultMaxStepExecutions, steps, paused, declaredStatus,
                runtimeStatus, requiredScopes, requiredRoles, maxSteps, layout, processLock, syncInvocation,
                schedules, triggers, tags, retention, searchAttributes, sensitiveVariables, null);
    }

    /**
     * The canonical shape before sensitive variables existed, so every caller of the full constructor
     * keeps compiling and the definition declares none.
     */
    public WorkflowDefinition(String id, String name, int version, String description,
                              boolean limitConcurrentExecutions, int maxConcurrentExecutions,
                              boolean enqueueOnLimit, String cronExpression, int defaultMaxStepExecutions,
                              List<Step> steps, boolean paused, WorkflowStatus declaredStatus,
                              WorkflowStatus runtimeStatus, List<String> requiredScopes,
                              List<String> requiredRoles, int maxSteps, Map<String, NodePosition> layout,
                              ProcessLock processLock, SyncInvocation syncInvocation, List<CronSchedule> schedules,
                              List<EventTrigger> triggers, List<String> tags, ProcessRetention retention,
                              Map<String, Object> searchAttributes) {
        this(id, name, version, description, limitConcurrentExecutions, maxConcurrentExecutions,
                enqueueOnLimit, cronExpression, defaultMaxStepExecutions, steps, paused, declaredStatus,
                runtimeStatus, requiredScopes, requiredRoles, maxSteps, layout, processLock, syncInvocation,
                schedules, triggers, tags, retention, searchAttributes, null);
    }

    /**
     * The canonical shape before search attributes existed, so every caller of the full constructor
     * keeps compiling and the definition declares none.
     */
    public WorkflowDefinition(String id, String name, int version, String description,
                              boolean limitConcurrentExecutions, int maxConcurrentExecutions,
                              boolean enqueueOnLimit, String cronExpression, int defaultMaxStepExecutions,
                              List<Step> steps, boolean paused, WorkflowStatus declaredStatus,
                              WorkflowStatus runtimeStatus, List<String> requiredScopes,
                              List<String> requiredRoles, int maxSteps, Map<String, NodePosition> layout,
                              ProcessLock processLock, SyncInvocation syncInvocation, List<CronSchedule> schedules,
                              List<EventTrigger> triggers, List<String> tags, ProcessRetention retention) {
        this(id, name, version, description, limitConcurrentExecutions, maxConcurrentExecutions,
                enqueueOnLimit, cronExpression, defaultMaxStepExecutions, steps, paused, declaredStatus,
                runtimeStatus, requiredScopes, requiredRoles, maxSteps, layout, processLock, syncInvocation,
                schedules, triggers, tags, retention, null);
    }

    /**
     * The canonical shape before retention existed, so every caller of the full constructor keeps
     * compiling and the definition declares no {@code retention}.
     */
    public WorkflowDefinition(String id, String name, int version, String description,
                              boolean limitConcurrentExecutions, int maxConcurrentExecutions,
                              boolean enqueueOnLimit, String cronExpression, int defaultMaxStepExecutions,
                              List<Step> steps, boolean paused, WorkflowStatus declaredStatus,
                              WorkflowStatus runtimeStatus, List<String> requiredScopes,
                              List<String> requiredRoles, int maxSteps, Map<String, NodePosition> layout,
                              ProcessLock processLock, SyncInvocation syncInvocation, List<CronSchedule> schedules,
                              List<EventTrigger> triggers, List<String> tags) {
        this(id, name, version, description, limitConcurrentExecutions, maxConcurrentExecutions,
                enqueueOnLimit, cronExpression, defaultMaxStepExecutions, steps, paused, declaredStatus,
                runtimeStatus, requiredScopes, requiredRoles, maxSteps, layout, processLock, syncInvocation,
                schedules, triggers, tags, null);
    }

    /**
     * The canonical shape before tags existed, so every caller of the full constructor keeps
     * compiling and the definition declares no {@code tags}.
     */
    public WorkflowDefinition(String id, String name, int version, String description,
                              boolean limitConcurrentExecutions, int maxConcurrentExecutions,
                              boolean enqueueOnLimit, String cronExpression, int defaultMaxStepExecutions,
                              List<Step> steps, boolean paused, WorkflowStatus declaredStatus,
                              WorkflowStatus runtimeStatus, List<String> requiredScopes,
                              List<String> requiredRoles, int maxSteps, Map<String, NodePosition> layout,
                              ProcessLock processLock, SyncInvocation syncInvocation, List<CronSchedule> schedules,
                              List<EventTrigger> triggers) {
        this(id, name, version, description, limitConcurrentExecutions, maxConcurrentExecutions,
                enqueueOnLimit, cronExpression, defaultMaxStepExecutions, steps, paused, declaredStatus,
                runtimeStatus, requiredScopes, requiredRoles, maxSteps, layout, processLock, syncInvocation,
                schedules, triggers, null);
    }

    /**
     * The canonical shape before event triggers existed, so every caller of the full constructor
     * keeps compiling and the definition declares no {@code triggers}.
     */
    public WorkflowDefinition(String id, String name, int version, String description,
                              boolean limitConcurrentExecutions, int maxConcurrentExecutions,
                              boolean enqueueOnLimit, String cronExpression, int defaultMaxStepExecutions,
                              List<Step> steps, boolean paused, WorkflowStatus declaredStatus,
                              WorkflowStatus runtimeStatus, List<String> requiredScopes,
                              List<String> requiredRoles, int maxSteps, Map<String, NodePosition> layout,
                              ProcessLock processLock, SyncInvocation syncInvocation, List<CronSchedule> schedules) {
        this(id, name, version, description, limitConcurrentExecutions, maxConcurrentExecutions,
                enqueueOnLimit, cronExpression, defaultMaxStepExecutions, steps, paused, declaredStatus,
                runtimeStatus, requiredScopes, requiredRoles, maxSteps, layout, processLock, syncInvocation,
                schedules, null);
    }

    /**
     * The canonical shape before per-schedule starts existed, so every caller of the full constructor
     * keeps compiling and the definition declares no {@code schedules}.
     */
    public WorkflowDefinition(String id, String name, int version, String description,
                              boolean limitConcurrentExecutions, int maxConcurrentExecutions,
                              boolean enqueueOnLimit, String cronExpression, int defaultMaxStepExecutions,
                              List<Step> steps, boolean paused, WorkflowStatus declaredStatus,
                              WorkflowStatus runtimeStatus, List<String> requiredScopes,
                              List<String> requiredRoles, int maxSteps, Map<String, NodePosition> layout,
                              ProcessLock processLock, SyncInvocation syncInvocation) {
        this(id, name, version, description, limitConcurrentExecutions, maxConcurrentExecutions,
                enqueueOnLimit, cronExpression, defaultMaxStepExecutions, steps, paused, declaredStatus,
                runtimeStatus, requiredScopes, requiredRoles, maxSteps, layout, processLock, syncInvocation, null);
    }

    /**
     * The canonical shape before the process-level lock existed, so every caller of the full
     * constructor — the DB mapping, the exporter/importer, the tests — keeps compiling and the lock
     * defaults to absent.
     */
    public WorkflowDefinition(String id, String name, int version, String description,
                              boolean limitConcurrentExecutions, int maxConcurrentExecutions,
                              boolean enqueueOnLimit, String cronExpression, int defaultMaxStepExecutions,
                              List<Step> steps, boolean paused, WorkflowStatus declaredStatus,
                              WorkflowStatus runtimeStatus, List<String> requiredScopes,
                              List<String> requiredRoles, int maxSteps, Map<String, NodePosition> layout) {
        this(id, name, version, description, limitConcurrentExecutions, maxConcurrentExecutions,
                enqueueOnLimit, cronExpression, defaultMaxStepExecutions, steps, paused, declaredStatus,
                runtimeStatus, requiredScopes, requiredRoles, maxSteps, layout, null, null);
    }

    /**
     * The canonical shape before synchronous invocation existed, so callers that build a
     * definition with a process-level lock keep compiling and the definition is not sync-invocable.
     */
    public WorkflowDefinition(String id, String name, int version, String description,
                              boolean limitConcurrentExecutions, int maxConcurrentExecutions,
                              boolean enqueueOnLimit, String cronExpression, int defaultMaxStepExecutions,
                              List<Step> steps, boolean paused, WorkflowStatus declaredStatus,
                              WorkflowStatus runtimeStatus, List<String> requiredScopes,
                              List<String> requiredRoles, int maxSteps, Map<String, NodePosition> layout,
                              ProcessLock processLock) {
        this(id, name, version, description, limitConcurrentExecutions, maxConcurrentExecutions,
                enqueueOnLimit, cronExpression, defaultMaxStepExecutions, steps, paused, declaredStatus,
                runtimeStatus, requiredScopes, requiredRoles, maxSteps, layout, processLock, null);
    }

    /** Creation without any lifecycle state: definitions start unpaused and active. */
    public WorkflowDefinition(String id, String name, int version, String description,
                              boolean limitConcurrentExecutions, int maxConcurrentExecutions,
                              boolean enqueueOnLimit, String cronExpression,
                              int defaultMaxStepExecutions, List<Step> steps) {
        this(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, false, WorkflowStatus.ACTIVE, WorkflowStatus.ACTIVE, List.of(), List.of(), 0, null);
    }

    /**
     * The shape this record had while the state was two booleans, so callers written against it
     * keep compiling and keep meaning what they meant.
     */
    public WorkflowDefinition(String id, String name, int version, String description,
                              boolean limitConcurrentExecutions, int maxConcurrentExecutions,
                              boolean enqueueOnLimit, String cronExpression,
                              int defaultMaxStepExecutions, List<Step> steps,
                              boolean paused, boolean disabled, boolean archived) {
        this(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, WorkflowStatus.ACTIVE,
                WorkflowStatus.of(null, disabled, archived), List.of(), List.of(), 0, null);
    }

    /** The canonical shape before flow-authorization requirements existed — callers that build a
     *  definition with explicit statuses keep compiling and get no requirements by default. */
    public WorkflowDefinition(String id, String name, int version, String description,
                              boolean limitConcurrentExecutions, int maxConcurrentExecutions,
                              boolean enqueueOnLimit, String cronExpression,
                              int defaultMaxStepExecutions, List<Step> steps,
                              boolean paused, WorkflowStatus declaredStatus, WorkflowStatus runtimeStatus) {
        this(id, name, version, description, limitConcurrentExecutions, maxConcurrentExecutions,
                enqueueOnLimit, cronExpression, defaultMaxStepExecutions, steps, paused,
                declaredStatus, runtimeStatus, List.of(), List.of(), 0, null);
    }

    /**
     * Annotated here as well as on the components: writing an accessor by hand replaces the
     * one a record generates, and the component's annotations do not follow it — which is how
     * `runtimeStatus`, engine state that has no business in a definition file, ended up being
     * serialised into one.
     */
    @com.fasterxml.jackson.annotation.JsonProperty("status")
    public WorkflowStatus declaredStatus() {
        return declaredStatus;
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public WorkflowStatus runtimeStatus() {
        return runtimeStatus;
    }

    /**
     * The answer the cron scheduler and process creation ask: the stricter of what the file
     * declares and what the runtime has decided.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public WorkflowStatus status() {
        return declaredStatus().and(runtimeStatus());
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean disabled() {
        return status() != WorkflowStatus.ACTIVE;
    }

    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean archived() {
        return status() == WorkflowStatus.ARCHIVED;
    }

    /** Returns a copy with a different runtime pause flag. */
    public WorkflowDefinition withPaused(boolean newPaused) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, newPaused, declaredStatus, runtimeStatus, requiredScopes, requiredRoles, maxSteps, layout, processLock, syncInvocation, schedules, triggers, tags, retention, searchAttributes, sensitiveVariables, updates, startPolicy, businessKeyPolicy, groups, namespace);
    }

    /** Returns a copy with a different runtime status — what an operator decided. */
    public WorkflowDefinition withRuntimeStatus(WorkflowStatus newStatus) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, declaredStatus, newStatus, requiredScopes, requiredRoles, maxSteps, layout, processLock, syncInvocation, schedules, triggers, tags, retention, searchAttributes, sensitiveVariables, updates, startPolicy, businessKeyPolicy, groups, namespace);
    }

    /** Returns a copy with a different declared status — what the definition file says. */
    public WorkflowDefinition withDeclaredStatus(WorkflowStatus newStatus) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, newStatus, runtimeStatus, requiredScopes, requiredRoles, maxSteps, layout, processLock, syncInvocation, schedules, triggers, tags, retention, searchAttributes, sensitiveVariables, updates, startPolicy, businessKeyPolicy, groups, namespace);
    }

    /** Kept for callers written against the boolean API. */
    public WorkflowDefinition withDisabled(boolean newDisabled) {
        return withRuntimeStatus(newDisabled ? WorkflowStatus.DISABLED : WorkflowStatus.ACTIVE);
    }

    public WorkflowDefinition withArchived(boolean newArchived) {
        return withRuntimeStatus(newArchived ? WorkflowStatus.ARCHIVED
                : (runtimeStatus() == WorkflowStatus.ARCHIVED ? WorkflowStatus.ACTIVE : runtimeStatus()));
    }

    /** Returns a copy carrying the runtime state of {@code existing}, keeping this one's declaration. */
    public WorkflowDefinition withRuntimeStateOf(WorkflowDefinition existing) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, existing.paused(), declaredStatus, existing.runtimeStatus(), requiredScopes, requiredRoles, maxSteps, layout, processLock, syncInvocation, schedules, triggers, tags, retention, searchAttributes, sensitiveVariables, updates, startPolicy, businessKeyPolicy, groups, namespace);
    }

    /** Returns a copy carrying a different step list, every other field unchanged. */
    public WorkflowDefinition withSteps(List<Step> newSteps) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                newSteps, paused, declaredStatus, runtimeStatus, requiredScopes, requiredRoles, maxSteps, layout, processLock, syncInvocation, schedules, triggers, tags, retention, searchAttributes, sensitiveVariables, updates, startPolicy, businessKeyPolicy, groups, namespace);
    }

    /**
     * Returns a copy whose steps each name this definition ({@code workflowDefinitionId}) — how every store
     * keeps them. A dispatched task takes its definition, and so its default topic, from its step: a step
     * stored without it reaches the worker as a task of no workflow.
     */
    public WorkflowDefinition withStepsStamped() {
        return steps == null ? this
                : withSteps(steps.stream().map(step -> step == null ? null : step.withWorkflowDefinitionId(id)).toList());
    }

    /** Returns a copy carrying the given per-process step cap ({@code maxSteps}). */
    public WorkflowDefinition withMaxSteps(int newMaxSteps) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, declaredStatus, runtimeStatus, requiredScopes, requiredRoles, newMaxSteps, layout, processLock, syncInvocation, schedules, triggers, tags, retention, searchAttributes, sensitiveVariables, updates, startPolicy, businessKeyPolicy, groups, namespace);
    }

    /**
     * Returns a copy carrying a different hand-made diagram arrangement.
     *
     * <p>Chained at every place that rebuilds a definition through one of the narrower constructors
     * above, the way {@link #withMaxSteps(int)} is — those constructors default the field, so a copy
     * made through one silently drops whatever the file said.
     */
    public WorkflowDefinition withLayout(Map<String, NodePosition> newLayout) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, declaredStatus, runtimeStatus, requiredScopes, requiredRoles, maxSteps,
                newLayout, processLock, syncInvocation, schedules, triggers, tags, retention, searchAttributes, sensitiveVariables, updates, startPolicy, businessKeyPolicy, groups, namespace);
    }

    /**
     * Returns a copy carrying a different process-level lock.
     *
     * <p>Chained wherever a definition is rebuilt through one of the narrower constructors above,
     * the way {@link #withMaxSteps(int)} and {@link #withLayout(Map)} are — those constructors
     * default the lock to null, so a copy made through one would otherwise drop what the file said.
     */
    public WorkflowDefinition withProcessLock(ProcessLock newProcessLock) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, declaredStatus, runtimeStatus, requiredScopes, requiredRoles, maxSteps,
                layout, newProcessLock, syncInvocation, schedules, triggers, tags, retention, searchAttributes, sensitiveVariables, updates, startPolicy, businessKeyPolicy, groups, namespace);
    }

    /**
     * Returns a copy carrying a different synchronous-invocation configuration — chained wherever a
     * definition is rebuilt through a narrower constructor, exactly like {@link #withProcessLock}.
     */
    public WorkflowDefinition withSyncInvocation(SyncInvocation newSyncInvocation) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, declaredStatus, runtimeStatus, requiredScopes, requiredRoles, maxSteps,
                layout, processLock, newSyncInvocation, schedules, triggers, tags, retention, searchAttributes, sensitiveVariables, updates, startPolicy, businessKeyPolicy, groups, namespace);
    }

    /**
     * Returns a copy carrying different scheduled starts — chained wherever a definition is rebuilt
     * through a narrower constructor, exactly like {@link #withSyncInvocation}.
     */
    public WorkflowDefinition withSchedules(List<CronSchedule> newSchedules) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, declaredStatus, runtimeStatus, requiredScopes, requiredRoles, maxSteps,
                layout, processLock, syncInvocation, newSchedules, triggers, tags, retention, searchAttributes, sensitiveVariables, updates, startPolicy, businessKeyPolicy, groups, namespace);
    }

    /**
     * Returns a copy carrying different event triggers — chained wherever a definition is rebuilt
     * through a narrower constructor, exactly like {@link #withSchedules}.
     */
    public WorkflowDefinition withTriggers(List<EventTrigger> newTriggers) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, declaredStatus, runtimeStatus, requiredScopes, requiredRoles, maxSteps,
                layout, processLock, syncInvocation, schedules, newTriggers, tags, retention, searchAttributes, sensitiveVariables, updates, startPolicy, businessKeyPolicy, groups, namespace);
    }

    /** Returns a copy carrying different tags — chained wherever a definition is rebuilt, like {@link #withTriggers}. */
    public WorkflowDefinition withTags(List<String> newTags) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, declaredStatus, runtimeStatus, requiredScopes, requiredRoles, maxSteps,
                layout, processLock, syncInvocation, schedules, triggers, newTags, retention, searchAttributes, sensitiveVariables, updates, startPolicy, businessKeyPolicy, groups, namespace);
    }

    /**
     * Returns a copy carrying a different retention — chained wherever a definition is rebuilt, like
     * {@link #withTags}: a copy that forgot it would let the purge fall back to the engine defaults.
     */
    public WorkflowDefinition withRetention(ProcessRetention newRetention) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, declaredStatus, runtimeStatus, requiredScopes, requiredRoles, maxSteps,
                layout, processLock, syncInvocation, schedules, triggers, tags, newRetention, searchAttributes, sensitiveVariables, updates, startPolicy, businessKeyPolicy, groups, namespace);
    }

    /**
     * Returns a copy carrying different search attributes — chained wherever a definition is rebuilt, like
     * {@link #withRetention}: a copy that forgot them would index nothing.
     */
    public WorkflowDefinition withSearchAttributes(Map<String, Object> newSearchAttributes) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, declaredStatus, runtimeStatus, requiredScopes, requiredRoles, maxSteps,
                layout, processLock, syncInvocation, schedules, triggers, tags, retention, newSearchAttributes, sensitiveVariables, updates, startPolicy, businessKeyPolicy, groups, namespace);
    }

    /**
     * Returns a copy carrying different sensitive variables — chained wherever a definition is rebuilt, like
     * {@link #withSearchAttributes}: a copy that forgot them would store its processes' values in clear.
     */
    public WorkflowDefinition withSensitiveVariables(List<String> newSensitiveVariables) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, declaredStatus, runtimeStatus, requiredScopes, requiredRoles, maxSteps,
                layout, processLock, syncInvocation, schedules, triggers, tags, retention, searchAttributes,
                newSensitiveVariables, updates, startPolicy, businessKeyPolicy, groups, namespace);
    }

    /**
     * Returns a copy carrying different updates — chained wherever a definition is rebuilt, like
     * {@link #withSearchAttributes}: a copy that forgot them would accept none.
     */
    public WorkflowDefinition withUpdates(List<UpdateDefinition> newUpdates) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, declaredStatus, runtimeStatus, requiredScopes, requiredRoles, maxSteps,
                layout, processLock, syncInvocation, schedules, triggers, tags, retention, searchAttributes,
                sensitiveVariables, newUpdates, startPolicy, businessKeyPolicy, groups, namespace);
    }

    /** The update declared under {@code updateName}, if any. */
    public java.util.Optional<UpdateDefinition> update(String updateName) {
        if (updates == null || updateName == null) {
            return java.util.Optional.empty();
        }
        return updates.stream().filter(u -> u != null && updateName.equals(u.name())).findFirst();
    }

    /** The updates, never null. */
    public List<UpdateDefinition> updatesOrEmpty() {
        return updates == null ? List.of() : updates;
    }

    /**
     * Every pattern this definition protects: {@code sensitiveVariables} plus the {@code outputVariables}
     * of each step marked {@code sensitiveOutputs}. Empty when it protects nothing.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public List<String> sensitiveVariablePatterns() {
        var stepOutputs = steps == null ? List.<List<String>>of() : steps.stream()
                .filter(step -> step != null && Boolean.TRUE.equals(step.sensitiveOutputs()))
                .map(step -> io.mateu.workflow.analysis.SensitiveVariableRules.stepOutputNames(step.outputVariables(), step.output()))
                .toList();
        var forEaches = steps == null ? List.<String[]>of() : steps.stream()
                .filter(step -> step != null && step.forEach() != null && step.forEach().items() != null)
                .map(step -> new String[] {step.forEach().items(), step.forEach().as()})
                .toList();
        // …and the item variable of each forEach over one of them: the list's elements, one per iteration.
        return io.mateu.workflow.analysis.SensitiveVariableRules.withForEachItems(
                io.mateu.workflow.analysis.SensitiveVariableRules.effectivePatterns(sensitiveVariables, stepOutputs), forEaches);
    }

    /** Whether this definition declares any sensitive variable. */
    public boolean declaresSensitiveVariables() {
        return !sensitiveVariablePatterns().isEmpty();
    }

    /** Returns a copy carrying a different start policy — chained wherever a definition is rebuilt, like {@link #withSearchAttributes}. */
    public WorkflowDefinition withStartPolicy(StartPolicy newStartPolicy) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, declaredStatus, runtimeStatus, requiredScopes, requiredRoles, maxSteps,
                layout, processLock, syncInvocation, schedules, triggers, tags, retention, searchAttributes,
                sensitiveVariables, updates, newStartPolicy, businessKeyPolicy, groups, namespace);
    }

    /** Returns a copy carrying a different business-key policy — chained wherever a definition is rebuilt. */
    public WorkflowDefinition withBusinessKeyPolicy(String newBusinessKeyPolicy) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, declaredStatus, runtimeStatus, requiredScopes, requiredRoles, maxSteps,
                layout, processLock, syncInvocation, schedules, triggers, tags, retention, searchAttributes,
                sensitiveVariables, updates, startPolicy, newBusinessKeyPolicy, groups, namespace);
    }

    /** Returns a copy carrying different step groups — chained wherever a definition is rebuilt. */
    public WorkflowDefinition withGroups(List<StepGroup> newGroups) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, declaredStatus, runtimeStatus, requiredScopes, requiredRoles, maxSteps,
                layout, processLock, syncInvocation, schedules, triggers, tags, retention, searchAttributes,
                sensitiveVariables, updates, startPolicy, businessKeyPolicy, newGroups, namespace);
    }

    /** The same definition with these {@code requiredScopes}/{@code requiredRoles} (null for none). */
    public WorkflowDefinition withRequirements(List<String> newRequiredScopes, List<String> newRequiredRoles) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, declaredStatus, runtimeStatus, newRequiredScopes, newRequiredRoles, maxSteps,
                layout, processLock, syncInvocation, schedules, triggers, tags, retention, searchAttributes,
                sensitiveVariables, updates, startPolicy, businessKeyPolicy, groups, namespace);
    }

    public WorkflowDefinition withNamespace(String newNamespace) {
        return new WorkflowDefinition(id, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, declaredStatus, runtimeStatus, requiredScopes, requiredRoles, maxSteps,
                layout, processLock, syncInvocation, schedules, triggers, tags, retention, searchAttributes,
                sensitiveVariables, updates, startPolicy, businessKeyPolicy, groups, newNamespace);
    }

        /** The business-key policy in force: the declared one, or {@code unique}. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public BusinessKeyPolicy keyPolicy() {
        return BusinessKeyPolicy.of(businessKeyPolicy);
    }

    /** The start policy a trigger's starts follow: its own, else this definition's; null for none. */
    public StartPolicy startPolicyFor(EventTrigger trigger) {
        return trigger != null && trigger.startPolicy() != null ? trigger.startPolicy() : startPolicy;
    }

    /** The declared search attributes, parsed (name, value template, type); empty when none. */
    public List<io.mateu.workflow.analysis.SearchAttributeRules.Declaration> searchAttributeDeclarations() {
        return io.mateu.workflow.analysis.SearchAttributeRules.declarations(searchAttributes);
    }

    /** The tags, never null. */
    public List<String> tagsOrEmpty() {
        return tags == null ? List.of() : tags;
    }

    /** Whether this definition carries {@code tag} (case-insensitively). */
    public boolean hasTag(String tag) {
        return tag != null && tagsOrEmpty().stream().anyMatch(t -> t != null && t.equalsIgnoreCase(tag.trim()));
    }

    /**
     * Each trigger with its effective id — its own, or the one derived from its type
     * ({@code EventTriggerRules.effectiveIds}) — in declaration order; empty when there are none.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public List<EventTrigger> identifiedTriggers() {
        if (triggers == null || triggers.isEmpty()) {
            return List.of();
        }
        var ids = io.mateu.workflow.analysis.EventTriggerRules.effectiveIds(
                triggers.stream().map(EventTrigger::id).toList(),
                triggers.stream().map(EventTrigger::type).toList());
        var identified = new java.util.ArrayList<EventTrigger>();
        for (int i = 0; i < triggers.size(); i++) {
            identified.add(triggers.get(i).withId(ids.get(i)));
        }
        return identified;
    }

    /** Returns a copy under another id, its steps included — a test run's private id, for one. */
    public WorkflowDefinition withId(String newId) {
        return new WorkflowDefinition(newId, name, version, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps == null ? null : steps.stream().map(step -> step.withWorkflowDefinitionId(newId)).toList(),
                paused, declaredStatus(), runtimeStatus(), requiredScopes, requiredRoles, maxSteps, layout, processLock, syncInvocation, schedules, triggers, tags, retention, searchAttributes, sensitiveVariables, updates, startPolicy, businessKeyPolicy, groups, namespace);
    }

    /** Returns a copy carrying the given (engine-assigned) version number. */
    public WorkflowDefinition withVersion(int newVersion) {
        return new WorkflowDefinition(id, name, newVersion, description, limitConcurrentExecutions,
                maxConcurrentExecutions, enqueueOnLimit, cronExpression, defaultMaxStepExecutions,
                steps, paused, declaredStatus(), runtimeStatus(), requiredScopes, requiredRoles, maxSteps, layout, processLock, syncInvocation, schedules, triggers, tags, retention, searchAttributes, sensitiveVariables, updates, startPolicy, businessKeyPolicy, groups, namespace);
    }

    // ── Detail-view lifecycle buttons (conditional on state via VisibilitySupplier) ──

    /**
     * Definitions are authored as {@code .ec} files (edited with the IDE plugins), not in the UI:
     * the built-in {@code edit} action is always hidden. Only the runtime toggles remain —
     * {@code disable} when enabled, {@code enable} when disabled.
     */
    @Override
    public boolean isHidden(String memberName, HttpRequest httpRequest) {
        return switch (memberName) {
            case "edit" -> true;
            case "disable" -> disabled();
            case "enable" -> !disabled();
            default -> false;
        };
    }

    @Toolbar(order = 10)
    public UICommand disable(HttpRequest httpRequest) {
        MateuBeanProvider.getBean(DisableWorkflowDefinitionUseCase.class).handle(id);
        return navigateToDefinition(id, httpRequest);
    }

    @Toolbar(order = 20)
    public UICommand enable(HttpRequest httpRequest) {
        MateuBeanProvider.getBean(EnableWorkflowDefinitionUseCase.class).handle(id);
        return navigateToDefinition(id, httpRequest);
    }

    private static UICommand navigateToDefinition(String definitionId, HttpRequest httpRequest) {
        return UICommand.builder()
                .type(UICommandType.DispatchEvent)
                .data(new DispatchEventData(
                        "navigation-requested",
                        NavigationRequestedPayload.builder()
                                .route("/workflow/definitions/" + definitionId)
                                .consumedRoute("")
                                .baseUrl(httpRequest.getBaseUrl())
                                .uriPrefix("")
                                .serverSideType(WorkflowHome.class.getName())
                                .build()))
                .build();
    }

    @Override
    public String toString() {
        return id != null?name:"New workflow definition";
    }

    @Override
    public String searchableText() {
        return name + " " + description + (tags == null || tags.isEmpty() ? "" : " " + String.join(" ", tags))
                + (namespace == null ? "" : " " + namespace);
    }

    /** A group's retry policy, the default of its steps, follows the rules of a step's. */
    private void checkGroupRetryPolicies() {
        if (groups == null) return;
        var problems = new java.util.ArrayList<String>();
        for (var group : groups) {
            if (group != null && group.retryPolicy() != null) {
                problems.addAll(group.retryPolicy().violations("Group '" + group.id() + "'"));
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException(String.join("; ", problems) + ".");
        }
    }

    /**
     * Each declared schedule must have a cron the engine can parse, when it names one a zone it can
     * read, and an id (optional) that is a valid one and not repeated in the list — the rules the
     * Maven plugin applies too ({@code ScheduleRules}).
     */
    private void checkSchedules() {
        if (schedules == null) return;
        var violations = new java.util.ArrayList<String>();
        for (int i = 0; i < schedules.size(); i++) {
            var schedule = schedules.get(i);
            violations.addAll(io.mateu.workflow.analysis.ScheduleRules.violations(
                    schedule.id(), schedule.cron(), schedule.zone(), "schedules[" + i + "]"));
            violations.addAll(io.mateu.workflow.analysis.ScheduleRules.policyViolations(
                    schedule.misfire(), schedule.misfireGrace(), schedule.overlap(), "schedules[" + i + "]"));
        }
        violations.addAll(io.mateu.workflow.analysis.ScheduleRules.duplicateIdViolations(
                schedules.stream().map(CronSchedule::id).toList(), "schedules"));
        if (!violations.isEmpty()) {
            throw new IllegalStateException(String.join("; ", violations) + ".");
        }
    }

    /**
     * Each event trigger must name a destination and a type, an id (optional) that is a valid one and
     * not repeated, and templates and a filter that parse — the rules the Maven plugin applies too
     * ({@code EventTriggerRules}). Whether the destination is configured is not judged here: the
     * engine can be configured after a definition is imported.
     */
    /** Each tag must be one ({@code TagRules}), and declared once. */
    private void checkTags() {
        var violations = io.mateu.workflow.analysis.TagRules.violations(tags, "tags");
        if (!violations.isEmpty()) {
            throw new IllegalStateException(String.join("; ", violations) + ".");
        }
    }

    /** The retention must be one ({@code RetentionRules}): positive ISO-8601 durations, or {@code forever}. */
    private void checkRetention() {
        if (retention == null) return;
        var violations = retention.violations("retention");
        if (!violations.isEmpty()) {
            throw new IllegalStateException(String.join("; ", violations) + ".");
        }
    }

    /**
     * The search attributes must be well formed ({@code SearchAttributeRules}) and every expression must
     * parse in the sandbox the engine evaluates them in.
     */
    private void checkSearchAttributes() {
        if (searchAttributes == null) return;
        var violations = new java.util.ArrayList<>(
                io.mateu.workflow.analysis.SearchAttributeRules.violations(searchAttributes, "searchAttributes"));
        if (violations.isEmpty()) {
            for (var declaration : searchAttributeDeclarations()) {
                violations.addAll(io.mateu.workflow.template.Templates.problems(declaration.value(),
                        "searchAttributes." + declaration.name()));
            }
        }
        if (!violations.isEmpty()) {
            throw new IllegalStateException(String.join("; ", violations) + ".");
        }
    }

    /**
     * The sensitive variables must be names or globs ({@code SensitiveVariableRules}); a step's
     * {@code sensitiveOutputs} needs outputs; no search attribute may read one, no LLM_CALL may put one
     * in its prompt without {@code llm.allowSensitiveVariables: true}, and no AGENT may put one in its
     * taskPrompt or input without {@code agent.allowSensitiveVariables: true}.
     */
    /** {@code compensateLosers} only on an XOR join, {@code compensateAbandoned} and {@code compensate} only on an END. */
    private void checkBranchCleanup() {
        if (steps == null) return;
        var violations = new java.util.ArrayList<String>();
        for (var step : steps) {
            if (step == null) continue;
            violations.addAll(io.mateu.workflow.analysis.BranchCleanupRules.stepViolations(
                    step.type() == null ? null : step.type().name(),
                    step.joinType() == null ? null : step.joinType().name(),
                    step.compensateLosers(), step.compensateAbandoned(), step.compensate(), "step '" + step.id() + "'"));
        }
        if (!violations.isEmpty()) {
            throw new IllegalStateException(String.join(" ", violations));
        }
    }

    private void checkSensitiveVariables() {
        var violations = new java.util.ArrayList<>(
                io.mateu.workflow.analysis.SensitiveVariableRules.violations(sensitiveVariables, "sensitiveVariables"));
        if (steps != null) {
            for (var step : steps) {
                if (step == null) continue;
                violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.stepViolations(
                        step.sensitiveOutputs(), step.outputVariables(),
                        step.output() == null ? null : step.output().keySet(), "step '" + step.id() + "'"));
            }
        }
        var patterns = sensitiveVariablePatterns();
        if (violations.isEmpty() && !patterns.isEmpty()) {
            var sensitive = io.mateu.workflow.analysis.SensitiveVariableRules.matcher(patterns);
            violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.searchAttributeViolations(searchAttributes, sensitive));
            if (processLock != null) {
                violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.keyViolations(
                        processLock.key(), sensitive, "processLock.key"));
            }
            violations.addAll(sensitiveStartKeyViolations(sensitive));
            if (steps != null) {
                for (var step : steps) {
                    if (step == null) continue;
                    var where = "step '" + step.id() + "'";
                    violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.keyViolations(
                            step.correlationExpression(), sensitive, where + " correlationExpression"));
                    violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.keyViolations(
                            step.lockKey(), sensitive, where + " lockKey"));
                    if (step.onEvent() != null) {
                        violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.keyViolations(
                                step.onEvent().correlationKey(), sensitive, where + " onEvent.correlationKey"));
                    }
                    if (step.awaitReply() != null) {
                        violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.keyViolations(
                                step.awaitReply().correlationExpression(), sensitive, where + " awaitReply.correlationExpression"));
                        if (step.awaitReply().onEvent() != null) {
                            violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.keyViolations(
                                    step.awaitReply().onEvent().correlationKey(), sensitive, where + " awaitReply.onEvent.correlationKey"));
                        }
                    }
                }
                for (var step : steps) {
                    if (step == null || step.input() == null) continue;
                    violations.addAll(io.mateu.workflow.analysis.IoMappingRules.sensitiveViolations(
                            step.id(), step.input(), sensitive));
                }
                for (var step : steps) {
                    if (step == null || step.llm() == null || !StepType.LLM_CALL.equals(step.type())) continue;
                    var llm = new java.util.HashMap<String, Object>();
                    llm.put("system", step.llm().system());
                    llm.put("prompt", step.llm().prompt());
                    llm.put("allowSensitiveVariables", step.llm().allowSensitiveVariables());
                    violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.llmViolations(
                            llm, sensitive, "step '" + step.id() + "'"));
                }
                for (var step : steps) {
                    if (step == null || step.agent() == null || !StepType.AGENT.equals(step.type())) continue;
                    var agent = new java.util.HashMap<String, Object>();
                    agent.put("taskPrompt", step.agent().taskPrompt());
                    agent.put("input", step.agent().input());
                    agent.put("allowSensitiveVariables", step.agent().allowSensitiveVariables());
                    violations.addAll(io.mateu.workflow.analysis.SensitiveVariableRules.agentViolations(
                            agent, sensitive, "step '" + step.id() + "'"));
                }
            }
        }
        if (!violations.isEmpty()) {
            throw new IllegalStateException(String.join("; ", violations) + ".");
        }
    }

    /**
     * No step may use a removed type (read back as {@link StepType#REMOVED}): the definition fails to load
     * with what to use instead ({@code RemovedStepTypes}).
     */
    private void checkRemovedStepTypes() {
        if (steps == null) return;
        for (var step : steps) {
            if (step != null && StepType.REMOVED.equals(step.type())) {
                throw new IllegalStateException(io.mateu.workflow.analysis.RemovedStepTypes
                        .violation(step.id(), "AGENT_CALL").orElseThrow());
            }
        }
    }

    /** The updates must be well formed ({@code UpdateDefinitionRules}). */
    private void checkUpdates() {
        if (updates == null) return;
        var violations = io.mateu.workflow.domain.services.UpdateDefinitionRules.violations(this);
        if (!violations.isEmpty()) {
            throw new IllegalStateException(String.join("; ", violations) + ".");
        }
    }

    /**
     * The start policies (the definition's and each trigger's), the business-key policy, every step's
     * priority and every CONTINUE_AS_NEW — the rules the Maven plugin applies too ({@code FlowControlRules}).
     */
    private void checkFlowControl() {
        var violations = new java.util.ArrayList<String>();
        if (startPolicy != null) {
            violations.addAll(startPolicy.violations("startPolicy"));
            violations.addAll(io.mateu.workflow.analysis.FlowControlRules.syncInvocationViolations(
                    startPolicy.asMap(), syncInvocation != null, "startPolicy"));
        }
        if (triggers != null) {
            for (int i = 0; i < triggers.size(); i++) {
                if (triggers.get(i).startPolicy() != null) {
                    violations.addAll(triggers.get(i).startPolicy().violations("triggers[" + i + "].startPolicy"));
                }
            }
        }
        violations.addAll(io.mateu.workflow.analysis.FlowControlRules.businessKeyPolicyViolations(businessKeyPolicy, null));
        if (steps != null) {
            for (var step : steps) {
                violations.addAll(io.mateu.workflow.analysis.FlowControlRules.priorityViolations(
                        step.id(), step.type() == null ? null : step.type().name(), step.priority()));
                if (StepType.CONTINUE_AS_NEW.equals(step.type()) || step.continueAsNew() != null) {
                    var successors = steps.stream()
                            .filter(other -> other.preconditionIds().contains(step.id()))
                            .map(Step::id).toList();
                    violations.addAll(io.mateu.workflow.analysis.FlowControlRules.continueAsNewViolations(
                            step.id(), step.type() == null ? null : step.type().name(),
                            step.continueAsNew() == null ? null : step.continueAsNew().asMap(), successors,
                            step.forEach() != null || step.repeat() != null || step.loopBack() != null));
                }
            }
        }
        if (!violations.isEmpty()) {
            throw new IllegalStateException(String.join("; ", violations) + ".");
        }
    }

    /**
     * Flow-control and business keys are stored in clear: the definition's {@code startPolicy.key} may not read a
     * sensitive variable, nor may a trigger's {@code businessKey} or {@code startPolicy.key} read the event field it
     * maps into one (FlowControlRules). Shared with the UI/API triggers (EventTriggerService) and events.yaml.
     */
    public List<String> sensitiveStartKeyViolations(java.util.function.Predicate<String> sensitive) {
        var violations = new java.util.ArrayList<String>();
        if (startPolicy != null) {
            violations.addAll(io.mateu.workflow.analysis.FlowControlRules.sensitiveKeyViolations(
                    startPolicy.key(), sensitive, "startPolicy.key"));
        }
        if (triggers != null) {
            for (int i = 0; i < triggers.size(); i++) {
                violations.addAll(sensitiveTriggerKeyViolations(triggers.get(i), sensitive, "triggers[" + i + "]"));
            }
        }
        return violations;
    }

    /** A trigger's keys against this definition's sensitive variables; {@code where} prefixes each message. */
    public static List<String> sensitiveTriggerKeyViolations(EventTrigger trigger,
                                                            java.util.function.Predicate<String> sensitive, String where) {
        var violations = new java.util.ArrayList<String>();
        violations.addAll(io.mateu.workflow.analysis.FlowControlRules.triggerKeyViolations(
                trigger.businessKey(), trigger.variables(), sensitive, where + ".businessKey"));
        if (trigger.startPolicy() != null) {
            violations.addAll(io.mateu.workflow.analysis.FlowControlRules.triggerKeyViolations(
                    trigger.startPolicy().key(), trigger.variables(), sensitive, where + ".startPolicy.key"));
        }
        return violations;
    }

    /** This definition's sensitive-variable matcher, or null when it declares none. */
    public java.util.function.Predicate<String> sensitiveMatcher() {
        var patterns = sensitiveVariablePatterns();
        return patterns.isEmpty() ? null : io.mateu.workflow.analysis.SensitiveVariableRules.matcher(patterns);
    }

    private void checkTriggers() {
        if (triggers == null) return;
        var violations = new java.util.ArrayList<String>();
        for (int i = 0; i < triggers.size(); i++) {
            var trigger = triggers.get(i);
            var where = "triggers[" + i + "]";
            if (trigger.polls()) {
                violations.addAll(pollProblems(trigger, where));
            } else {
                violations.addAll(io.mateu.workflow.analysis.EventTriggerRules.triggerViolations(
                        trigger.id(), trigger.destination(), trigger.type(), where));
            }
            violations.addAll(eventTemplateProblems(trigger.filter(), trigger.businessKey(), trigger.variables(), where));
        }
        violations.addAll(io.mateu.workflow.analysis.EventTriggerRules.duplicateIdViolations(
                triggers.stream().map(EventTrigger::id).toList(), "triggers"));
        if (!violations.isEmpty()) {
            throw new IllegalStateException(String.join("; ", violations) + ".");
        }
    }

    /**
     * A polling trigger's problems: the shared structural rules ({@code PollTriggerRules}), then every template
     * and expression in its poll — the request's templates, {@code items}, {@code itemId} and {@code cursor}.
     */
    public static List<String> pollProblems(EventTrigger trigger, String where) {
        var poll = trigger.poll();
        @SuppressWarnings("unchecked")
        var asMap = (Map<String, Object>) POLL_JSON.convertValue(poll, Map.class);
        var problems = new java.util.ArrayList<>(io.mateu.workflow.analysis.PollTriggerRules.violations(
                trigger.id(), trigger.destination(), trigger.type(), asMap, where));
        var http = poll.http();
        if (http != null) {
            var prefix = where + " poll.http";
            for (var template : new Object[]{http.url(), http.path(), http.query(), http.headers(), http.body(), http.bodyTemplate(), http.input()}) {
                if (template != null && !String.valueOf(template).contains("${secret:")) {
                    problems.addAll(io.mateu.workflow.template.Templates.problems(template, prefix));
                }
            }
            // A connector operation's response rules (expanded on import) fail a poll like they fail a call.
            problems.addAll(io.mateu.workflow.template.Templates.expressionProblems(http.errorWhen(), prefix + ".errorWhen"));
            if (http.errors() != null) {
                http.errors().forEach((name, error) -> {
                    if (error != null) {
                        problems.addAll(io.mateu.workflow.template.Templates.expressionProblems(error.when(),
                                prefix + ".errors." + name + ".when"));
                    }
                });
            }
        }
        problems.addAll(io.mateu.workflow.template.Templates.expressionProblems(poll.items(), where + " poll.items"));
        if (poll.itemId() != null) {
            problems.addAll(io.mateu.workflow.template.Templates.problems(poll.itemId(), where + " poll.itemId"));
        }
        if (poll.cursor() != null) {
            problems.addAll(io.mateu.workflow.template.Templates.problems(poll.cursor(), where + " poll.cursor"));
        }
        return problems;
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper POLL_JSON = new com.fasterxml.jackson.databind.ObjectMapper()
            .setSerializationInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL);

    /**
     * The filter, a text template and the variable templates of a trigger or an onEvent, parsed. The one
     * check every trigger goes through — declared in a definition, an {@code events.yaml} or created
     * through the engine — so none can be stored that would fail on every event.
     */
    public static List<String> eventTemplateProblems(String filter, String textTemplate, Map<String, Object> variables, String where) {
        var problems = new java.util.ArrayList<String>();
        if (filter != null) {
            problems.addAll(io.mateu.workflow.template.Templates.problems("${" + filter + "}", where + " filter"));
        }
        if (textTemplate != null) {
            problems.addAll(io.mateu.workflow.template.Templates.problems(textTemplate, where));
        }
        if (variables != null) {
            problems.addAll(io.mateu.workflow.template.Templates.problems(variables, where + " variables"));
        }
        return problems;
    }

    /**
     * Checks domain invariants that cannot be expressed as field-level annotations.
     *
     * @throws IllegalStateException if any invariant is violated.
     */
    public void checkInvariants() {
        checkRemovedStepTypes();
        checkGroupRetryPolicies();
        checkFlowControl();
        checkSchedules();
        checkTriggers();
        checkTags();
        checkRetention();
        checkSearchAttributes();
        checkUpdates();
        checkSensitiveVariables();
        checkBranchCleanup();
        if (steps == null) return;
        // Reachability below is judged against these: a compensation is declared on the step it
        // undoes and started by the rollback pipeline, so it needs no way in of its own.
        var engineStarted = engineStartedSteps();
        // At most one START: a flow has a single entry point (or enters via WAIT_FOR_MESSAGE).
        // Multiple END steps are fine — a flow may finish through several distinct outcomes.
        long startCount = steps.stream().filter(s -> StepType.START.equals(s.type())).count();
        if (startCount > 1) {
            throw new IllegalStateException(
                    "A workflow can have at most one START step, but found " + startCount + ".");
        }
        var stepIds = new java.util.HashSet<String>();
        for (var step : steps) {
            if (step.id() == null) continue;
            if (!stepIds.add(step.id())) {
                throw new IllegalStateException(
                        "Duplicate step id '" + step.id() + "'.");
            }
            if (step.preconditionIds().contains(step.id())) {
                throw new IllegalStateException(
                        "Step '" + step.id() + "' cannot have itself as a precondition.");
            }
            if (step.id().equals(step.compensationStepId())) {
                throw new IllegalStateException(
                        "Step '" + step.id() + "' cannot have itself as a compensation step.");
            }
            if (StepType.START.equals(step.type()) && !step.preconditionIds().isEmpty()) {
                throw new IllegalStateException(
                        "START step '" + step.id() + "' cannot have preconditions.");
            }
            if (!StepType.START.equals(step.type()) && !StepType.WAIT_FOR_MESSAGE.equals(step.type())
                    && step.preconditionIds().isEmpty() && !engineStarted.contains(step.id())) {
                throw new IllegalStateException(
                        "Step '" + step.id() + "' has no preconditions and is not a START, a"
                                + " WAIT_FOR_MESSAGE, another step's compensation, a compensation's fallback,"
                                + " a step group's route or another step's on-timeout branch — nothing would"
                                + " ever start it.");
            }
            if (StepType.PROCESS.equals(step.type())) {
                boolean named = step.childWorkflowDefinitionId() != null && !step.childWorkflowDefinitionId().isBlank();
                boolean inline = io.mateu.workflow.domain.services.EmbeddedProcessDefinitions.hasInlineBody(step);
                if (named && inline) {
                    throw new IllegalStateException(
                            "Process step '" + step.id() + "' declares both a childWorkflowDefinitionId and inline"
                                    + " steps; it must declare one.");
                }
                if (!named && !inline) {
                    throw new IllegalStateException(
                            "Process step '" + step.id() + "' must define a childWorkflowDefinitionId or inline steps.");
                }
                if (named && step.childWorkflowDefinitionId().equals(id)) {
                    throw new IllegalStateException(
                            "Process step '" + step.id() + "' cannot start this workflow itself as its child.");
                }
                if (inline) {
                    checkInlineBody(step);
                }
            } else if (io.mateu.workflow.domain.services.EmbeddedProcessDefinitions.hasInlineBody(step)) {
                throw new IllegalStateException("Step '" + step.id() + "' declares inline steps, which only a"
                        + " PROCESS step has.");
            }
            if (StepType.TIMER.equals(step.type())) {
                int sources = (step.duration() > 0 ? 1 : 0)
                        + (step.untilVariable() != null && !step.untilVariable().isBlank() ? 1 : 0)
                        + (step.until() != null ? 1 : 0);
                if (sources == 0) {
                    throw new IllegalStateException(
                            "Timer step '" + step.id() + "' must define a duration, an untilVariable or an until.");
                }
                if (step.until() != null && sources > 1) {
                    throw new IllegalStateException(
                            "Timer step '" + step.id() + "' declares until together with duration or untilVariable;"
                                    + " it must declare one.");
                }
            } else if (step.until() != null) {
                throw new IllegalStateException("Step '" + step.id() + "' declares until, which only a TIMER has"
                        + " (a deadline is what bounds any other step).");
            }
            if (step.until() != null) {
                requireValidMoment(step.until(), "TIMER step '" + step.id() + "' until", true);
            }
            if (step.deadline() != null) {
                if (StepType.TIMER.equals(step.type()) || !(canTimeOut(step.type()) || step.awaitsReply())) {
                    throw new IllegalStateException("Step '" + step.id() + "' declares a deadline, but a "
                            + step.type() + " step does not wait for anything that could miss it.");
                }
                requireValidMoment(step.deadline(), "Step '" + step.id() + "' deadline", false);
            }
            if (StepType.WAIT_FOR_MESSAGE.equals(step.type()) || StepType.SEND_MESSAGE.equals(step.type())) {
                if (step.messageName() == null || step.messageName().isBlank()) {
                    throw new IllegalStateException(
                            "Message step '" + step.id() + "' must define a messageName.");
                }
                if (step.correlationExpression() == null || step.correlationExpression().isBlank()) {
                    throw new IllegalStateException(
                            "Message step '" + step.id() + "' must define a correlationExpression.");
                }
            }
            if (step.buffer() != null) {
                if (!StepType.WAIT_FOR_MESSAGE.equals(step.type())) {
                    throw new IllegalStateException("Step '" + step.id() + "' declares a buffer, which only a"
                            + " WAIT_FOR_MESSAGE has (an awaitReply is armed before its request is sent, so its reply"
                            + " never arrives early).");
                }
                if (step.bufferTtl() == null) {
                    throw new IllegalStateException("Step '" + step.id() + "' buffer '" + step.buffer()
                            + "' is not a positive ISO-8601 duration (PT24H, P2D).");
                }
            }
            if (step.onEvent() != null) {
                var problems = new java.util.ArrayList<>(io.mateu.workflow.analysis.EventTriggerRules
                        .onEventPlacementViolations(step.id(), step.type() == null ? null : step.type().name(), true));
                var where = "Step '" + step.id() + "' onEvent";
                problems.addAll(io.mateu.workflow.analysis.EventTriggerRules.sourceViolations(
                        step.onEvent().destination(), step.onEvent().type(), where));
                problems.addAll(eventTemplateProblems(step.onEvent().filter(), step.onEvent().correlationKey(),
                        step.onEvent().variables(), where));
                if (!problems.isEmpty()) {
                    throw new IllegalStateException(String.join(" ", problems));
                }
            }
            {
                var typeName = step.type() == null ? null : step.type().name();
                var reply = step.awaitReply();
                var problems = new java.util.ArrayList<>(io.mateu.workflow.analysis.AwaitReplyRules.violations(
                        step.id(), typeName, reply != null,
                        reply == null ? null : reply.messageName(),
                        reply == null ? null : reply.correlationExpression(),
                        reply != null && reply.onEvent() != null,
                        reply == null || reply.onEvent() == null ? null : reply.onEvent().destination(),
                        reply == null || reply.onEvent() == null ? null : reply.onEvent().type()));
                if (problems.isEmpty() && reply != null && reply.onEvent() != null) {
                    problems.addAll(eventTemplateProblems(reply.onEvent().filter(), reply.onEvent().correlationKey(),
                            reply.onEvent().variables(), "Step '" + step.id() + "' awaitReply.onEvent"));
                }
                if (!problems.isEmpty()) {
                    throw new IllegalStateException(String.join(" ", problems));
                }
            }
            if (StepType.LOCK.equals(step.type()) || StepType.UNLOCK.equals(step.type())) {
                if (step.lockKey() == null || step.lockKey().isBlank()) {
                    throw new IllegalStateException(
                            "Lock step '" + step.id() + "' must define a lockKey.");
                }
            }
            if (StepType.REPLY.equals(step.type())) {
                int sources = (step.replyVariables() != null && !step.replyVariables().isEmpty() ? 1 : 0)
                        + (step.replyExpression() != null && !step.replyExpression().isBlank() ? 1 : 0)
                        + (step.replyTemplate() != null ? 1 : 0);
                if (sources > 1) {
                    throw new IllegalStateException(
                            "REPLY step '" + step.id() + "' declares more than one of replyVariables,"
                                    + " replyExpression and replyTemplate; it must declare one.");
                }
                requireValidTemplate(step.replyTemplate(), "REPLY step '" + step.id() + "' replyTemplate");
            }
            if (StepType.TRANSFORM.equals(step.type()) || step.set() != null || step.unset() != null) {
                var problems = new java.util.ArrayList<>(io.mateu.workflow.analysis.TransformRules.violations(
                        step.id(), step.type() == null ? null : step.type().name(), step.set(), step.unset(),
                        step.forEach() != null));
                if (problems.isEmpty() && step.set() != null) {
                    problems.addAll(io.mateu.workflow.template.Templates.problems(step.set(),
                            "TRANSFORM step '" + step.id() + "' set"));
                }
                if (!problems.isEmpty()) {
                    throw new IllegalStateException(String.join("; ", problems) + ".");
                }
            }
            if (step.input() != null || step.output() != null) {
                var problems = new java.util.ArrayList<>(io.mateu.workflow.analysis.IoMappingRules.violations(
                        step.id(), step.type() == null ? null : step.type().name(), step.input(), step.output(),
                        step.outputVariables()));
                if (problems.isEmpty()) {
                    if (step.input() != null) {
                        problems.addAll(io.mateu.workflow.template.Templates.problems(step.input(),
                                "step '" + step.id() + "' input"));
                    }
                    problems.addAll(io.mateu.workflow.domain.services.StepIoMapping.outputProblems(step,
                            "step '" + step.id() + "'"));
                }
                if (!problems.isEmpty()) {
                    throw new IllegalStateException(String.join("; ", problems) + ".");
                }
            }
            if (step.retryPolicy() != null) {
                var problems = step.retryPolicy().violations("Step '" + step.id() + "'");
                if (!problems.isEmpty()) {
                    throw new IllegalStateException(String.join("; ", problems) + ".");
                }
            }
            if (StepType.AGENT.equals(step.type())) {
                if (step.retries() != 0 || step.retryPolicy() != null) throw new IllegalStateException("AGENT step '"
                        + step.id() + "' must use retries: 0 and no retryPolicy; restart the process explicitly to"
                        + " create a new invocation");
                var call = step.agent();
                if (call == null || call.ref() == null || call.ref().isBlank()
                        || call.outputVariable() == null || call.outputVariable().isBlank()) {
                    throw new IllegalStateException("AGENT step '" + step.id() + "' requires agent.ref and agent.outputVariable");
                }
                requireValidTemplate(call.taskPrompt(), "AGENT taskPrompt");
                requireValidTemplate(call.input(), "AGENT input");
            }
            if (StepType.HTTP_CALL.equals(step.type())) {
                var problems = io.mateu.workflow.domain.services.HttpRequestRenderer.problems(step);
                if (!problems.isEmpty()) {
                    throw new IllegalStateException(String.join(" ", problems));
                }
            }
            if (StepType.LLM_CALL.equals(step.type())) {
                var problems = io.mateu.workflow.domain.services.LlmRequestRenderer.problems(step);
                if (!problems.isEmpty()) {
                    throw new IllegalStateException(String.join(" ", problems));
                }
            }
            if (StepType.PUBLISH_EVENT.equals(step.type())) {
                var event = step.event();
                if (event == null || event.destination() == null || event.destination().isBlank()
                        || event.type() == null || event.type().isBlank()) {
                    throw new IllegalStateException("PUBLISH_EVENT step '" + step.id()
                            + "' must define an event with a destination and a type.");
                }
                if (event.payloadSources() > 1) {
                    throw new IllegalStateException("PUBLISH_EVENT step '" + step.id() + "' declares more than one"
                            + " of payload, payloadTemplate and payloadVariables; it must declare one.");
                }
                if (event.format() != null && !java.util.Set.of("binary", "structured", "plain").contains(event.format())) {
                    throw new IllegalStateException("PUBLISH_EVENT step '" + step.id() + "' format must be binary,"
                            + " structured or plain.");
                }
                requireValidTemplate(event.payload(), "PUBLISH_EVENT step '" + step.id() + "' event.payload");
                requireValidTemplate(event.payloadTemplate(), "PUBLISH_EVENT step '" + step.id() + "' event.payloadTemplate");
                requireValidTemplate(event.key(), "PUBLISH_EVENT step '" + step.id() + "' event.key");
            }
        }
        for (var step : steps) {
            if (step.id() == null) continue;
            for (var preconditionStepId : step.preconditionIds()) {
                if (!stepIds.contains(preconditionStepId)) {
                    throw new IllegalStateException(
                            "Step '" + step.id() + "' references unknown precondition step '"
                                    + preconditionStepId + "'.");
                }
            }
            if (step.compensationStepId() != null && !step.compensationStepId().isBlank()
                    && !stepIds.contains(step.compensationStepId())) {
                throw new IllegalStateException(
                        "Step '" + step.id() + "' references unknown compensation step '"
                                + step.compensationStepId() + "'.");
            }
            var userTaskProblems = userTaskProblems(step, stepIds);
            if (!userTaskProblems.isEmpty()) {
                throw new IllegalStateException(String.join(" ", userTaskProblems));
            }
        }
        // Reject precondition cycles. A step waits for its preconditions to COMPLETE, so a
        // cycle (A waits for B waits for … waits for A) would deadlock: none of those steps
        // could ever start. Steps may have several preconditions, so run a DFS (white/grey/
        // black) over the multi-edge graph — revisiting a grey node means a cycle.
        var preconditions = new java.util.HashMap<String, List<String>>();
        for (var step : steps) {
            if (step.id() != null) {
                preconditions.put(step.id(), step.preconditionIds());
            }
        }
        var acyclic = new java.util.HashSet<String>();
        for (var start : preconditions.keySet()) {
            checkNoPreconditionCycle(start, preconditions, new java.util.LinkedHashSet<>(), acyclic);
        }
        // Loops and multi-instance: their shape (shared with the Maven plugin), then their expressions.
        // After the cycle check too: a loop's section is computed over the acyclic graph.
        var loops = loopAnalysis();
        if (!loops.isValid()) {
            throw new IllegalStateException(String.join(" ", loops.errors()));
        }
        var loopExpressionProblems = loopExpressionProblems();
        if (!loopExpressionProblems.isEmpty()) {
            throw new IllegalStateException(String.join(" ", loopExpressionProblems));
        }
        // Step groups and compensation fallbacks (shared with the Maven plugin).
        var groupProblems = groupProblems();
        if (!groupProblems.isEmpty()) {
            throw new IllegalStateException(String.join(" ", groupProblems));
        }
        // On-timeout branches and compensation targets (shared with the Maven plugin).
        var routeProblems = routeProblems();
        if (!routeProblems.isEmpty()) {
            throw new IllegalStateException(String.join(" ", routeProblems));
        }
        if (namespace != null && !io.mateu.workflow.security.NamespacePolicy.isValidName(namespace)) {
            throw new IllegalStateException("Namespace '" + namespace + "' is not a valid name: lower case letters,"
                    + " digits, '.', '_' and '-', starting with a letter or a digit, at most 63 characters.");
        }
        // At most one REPLY per run, and a sync-invocable definition must be able to reply at all.
        // Checked after the cycle check: the analysis assumes the graph is acyclic.
        var replyAnalysis = replyAnalysis();
        if (!replyAnalysis.isValid()) {
            throw new IllegalStateException(String.join(" ", replyAnalysis.errors()));
        }
    }

    /**
     * A USER_TASK's assignment and escalations: their shape — the rules shared with the Maven plugin
     * ({@code UserTaskRules}) — then every template in them, which must parse.
     */
    static List<String> userTaskProblems(Step step, java.util.Set<String> stepIds) {
        var escalations = step.escalation() == null ? List.<Escalation>of()
                : step.escalation().stream().filter(java.util.Objects::nonNull).toList();
        var problems = new java.util.ArrayList<>(io.mateu.workflow.analysis.UserTaskRules.violations(
                step.id(), step.type() == null ? null : step.type().name(),
                step.assignment() == null ? null : step.assignment().asMap(),
                escalations.stream().map(Escalation::asMap).toList(),
                step.forEach() != null, step.deadline() != null, stepIds));
        if (!problems.isEmpty()) {
            return problems;
        }
        var where = "USER_TASK step '" + step.id() + "'";
        if (step.assignment() != null) {
            problems.addAll(io.mateu.workflow.template.Templates.problems(step.assignment().asMap(), where + " assignment"));
        }
        for (var i = 0; i < escalations.size(); i++) {
            var escalation = escalations.get(i);
            var at = where + " escalation[" + i + "]";
            if (escalation.to() != null) {
                problems.addAll(io.mateu.workflow.template.Templates.problems(escalation.to().asMap(), at + ".to"));
            }
            var event = escalation.publishEvent();
            if (event == null) {
                continue;
            }
            if (event.payloadSources() > 1) {
                problems.add(at + ".publishEvent declares more than one of payload, payloadTemplate and payloadVariables.");
            }
            if (event.format() != null && !java.util.Set.of("binary", "structured", "plain").contains(event.format())) {
                problems.add(at + ".publishEvent format must be binary, structured or plain.");
            }
            if (event.payload() != null) {
                problems.addAll(io.mateu.workflow.template.Templates.problems(event.payload(), at + ".publishEvent.payload"));
            }
            if (event.payloadTemplate() != null) {
                problems.addAll(io.mateu.workflow.template.Templates.problems(event.payloadTemplate(), at + ".publishEvent.payloadTemplate"));
            }
            if (event.key() != null) {
                problems.addAll(io.mateu.workflow.template.Templates.problems(event.key(), at + ".publishEvent.key"));
            }
        }
        return problems;
    }

    /** The steps that wait for something and so can miss a deadline. */
    private static boolean canTimeOut(StepType type) {
        return type != null && switch (type) {
            case ACTION, USER_TASK, RULE, WAIT_FOR_MESSAGE, PROCESS, HTTP_CALL, LLM_CALL, AGENT -> true;
            default -> false;
        };
    }

    /**
     * A PROCESS step's inline body is a workflow of its own, held to every rule a definition is — its
     * problems reported with where they are, {@code <workflow>.<step>: …}, nested bodies compounding.
     */
    private void checkInlineBody(Step step) {
        var body = io.mateu.workflow.domain.services.EmbeddedProcessDefinitions.of(this, step);
        try {
            body.checkInvariants();
        } catch (IllegalStateException e) {
            var message = e.getMessage() == null ? "" : e.getMessage();
            // A nested body already says where it is; only the outermost location is added.
            throw new IllegalStateException(message.startsWith(body.id() + ".") || message.startsWith(body.id() + ":")
                    ? message : body.id() + ": " + message, e);
        }
    }

    /** A moment that breaks its rules — or whose templates do not parse — is a definition error. */
    static void requireValidMoment(Moment moment, String where, boolean allowIfPast) {
        var problems = new java.util.ArrayList<>(io.mateu.workflow.analysis.MomentRules.problems(moment.asMap(), where, allowIfPast));
        if (problems.isEmpty()) {
            problems.addAll(io.mateu.workflow.template.Templates.problems(moment.date(), where + " date"));
            if (moment.zone() != null) {
                problems.addAll(io.mateu.workflow.template.Templates.problems(moment.zone(), where + " zone"));
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException(String.join(" ", problems));
        }
    }

    /** A payload template whose expressions do not all parse is a definition error, caught on import. */
    static void requireValidTemplate(Object template, String where) {
        if (template == null) {
            return;
        }
        var problems = io.mateu.workflow.template.Templates.problems(template, where);
        if (!problems.isEmpty()) {
            throw new IllegalStateException(String.join(" ", problems));
        }
    }

    /** Whether this definition declares itself invocable synchronously. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isSyncInvocable() {
        return syncInvocation != null && syncInvocation.enabled();
    }

    /**
     * The REPLY path analysis — shared, as code, with the Maven plugin's build-time validation, so
     * the rule a definition is imported under and the rule it was built under cannot drift apart.
     */
    private io.mateu.workflow.analysis.ReplyPathAnalyzer.Report replyAnalysis() {
        var nodes = steps.stream()
                .filter(step -> step.id() != null)
                .map(step -> new io.mateu.workflow.analysis.ReplyPathAnalyzer.Node(
                        step.id(), step.type() == null ? null : step.type().name(), step.preconditionIds(),
                        step.onTimeoutStepId(), step.compensationStepId()))
                .toList();
        return io.mateu.workflow.analysis.ReplyPathAnalyzer.analyze(nodes, isSyncInvocable());
    }

    /** The on-timeout branch and compensation target rules — shared, as code, with the Maven plugin (RouteRules). */
    private List<String> routeProblems() {
        return io.mateu.workflow.analysis.RouteRules.check(steps.stream()
                .filter(step -> step.id() != null)
                .map(step -> new io.mateu.workflow.analysis.RouteRules.Node(step.id(),
                        step.type() == null ? null : step.type().name(), step.preconditionIds(),
                        step.onTimeoutStepId(),
                        step.escalation() == null ? List.of() : step.escalation().stream()
                                .filter(level -> level != null && level.escalateTo() != null)
                                .map(Escalation::escalateTo).toList(),
                        step.compensationStepId()))
                .toList());
    }

    /** The step-group and compensation-fallback rules — shared, as code, with the Maven plugin (GroupRules). */
    private List<String> groupProblems() {
        var nodes = steps.stream()
                .filter(step -> step.id() != null)
                .map(step -> new io.mateu.workflow.analysis.GroupRules.Node(step.id(),
                        step.type() == null ? null : step.type().name(), step.group(), step.preconditionIds(),
                        step.compensationStepId(), step.onErrorStepId(),
                        step.loopBack() == null ? null : step.loopBack().to()))
                .toList();
        var declared = groups == null ? List.<io.mateu.workflow.analysis.GroupRules.Group>of() : groups.stream()
                .map(g -> g == null ? null : new io.mateu.workflow.analysis.GroupRules.Group(g.id(), g.onError(), g.onTimeout()))
                .toList();
        var problems = new java.util.ArrayList<>(io.mateu.workflow.analysis.GroupRules.check(declared, nodes));
        // A group is a part of this flow: the steps of an inline PROCESS body cannot name one.
        for (var step : steps) {
            for (var inner : step.steps() == null ? List.<Step>of() : step.steps()) {
                if (inner != null && inner.inGroup()) {
                    problems.add("Step '" + inner.id() + "' of the inline body of '" + step.id()
                            + "' names group '" + inner.group() + "': groups are for the top-level steps.");
                }
            }
        }
        return problems;
    }

    /**
     * The loop and multi-instance rules — shared, as code, with the Maven plugin's build-time
     * validation (definition-analysis {@code LoopRules}).
     */
    private io.mateu.workflow.analysis.LoopRules.Report loopAnalysis() {
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var nodes = steps.stream()
                .filter(step -> step.id() != null)
                .map(step -> new io.mateu.workflow.analysis.LoopRules.Node(step.id(),
                        step.type() == null ? null : step.type().name(), step.preconditionIds(),
                        step.compensationStepId(),
                        step.forEach() == null ? null : mapper.convertValue(step.forEach(), Map.class),
                        step.repeat() == null ? null : mapper.convertValue(step.repeat(), Map.class),
                        step.loopBack() == null ? null : mapper.convertValue(step.loopBack(), Map.class),
                        step.awaitsReply()))
                .toList();
        return io.mateu.workflow.analysis.LoopRules.analyze(nodes);
    }

    /** Every JEXL expression in a forEach, repeat or loopBack must parse. */
    private List<String> loopExpressionProblems() {
        var problems = new java.util.ArrayList<String>();
        for (var step : steps) {
            var where = "Step '" + step.id() + "'";
            if (step.forEach() != null) {
                problems.addAll(io.mateu.workflow.template.Templates.expressionProblems(step.forEach().items(), where + " forEach.items"));
                problems.addAll(io.mateu.workflow.template.Templates.expressionProblems(step.forEach().label(), where + " forEach.label"));
                problems.addAll(io.mateu.workflow.template.Templates.expressionProblems(step.forEach().outputElement(), where + " forEach.outputElement"));
                problems.addAll(io.mateu.workflow.template.Templates.expressionProblems(step.forEach().completionCondition(), where + " forEach.completion"));
            }
            if (step.repeat() != null) {
                problems.addAll(io.mateu.workflow.template.Templates.expressionProblems(step.repeat().until(), where + " repeat.until"));
            }
            if (step.loopBack() != null) {
                problems.addAll(io.mateu.workflow.template.Templates.expressionProblems(step.loopBack().condition(), where + " loopBack.while"));
            }
        }
        return problems;
    }

    /** The steps some other step names as its {@code compensationStepId}. */
    private java.util.Set<String> compensationTargets() {
        var targets = new java.util.HashSet<String>();
        for (var step : steps) {
            if (step.compensationStepId() != null && !step.compensationStepId().isBlank()) {
                targets.add(step.compensationStepId());
            }
        }
        return targets;
    }

    /**
     * The steps the engine itself starts, besides compensations: a step group's onError/onTimeout routes
     * (started once the group is recovered), a compensation's fallback ({@code onErrorStepId}) and a step's
     * on-timeout branch ({@code onTimeoutStepId}, a USER_TASK's {@code escalateTo}), which runs when the step
     * times out whatever its own preconditions say. Like a compensation, they need no precondition of their
     * own — and one that had to be given a link with a permanently false guard, only to pass this check, still
     * works as it did.
     */
    private java.util.Set<String> engineStartedSteps() {
        var started = compensationTargets();
        if (groups != null) {
            for (var group : groups) {
                if (group != null) started.addAll(group.routes());
            }
        }
        for (var step : steps) {
            if (step.onErrorStepId() != null && !step.onErrorStepId().isBlank()) started.add(step.onErrorStepId());
        }
        timeoutRoutes().values().forEach(started::addAll);
        return started;
    }

    /**
     * Each step with an on-timeout branch, to that branch's step ids: its {@code onTimeoutStepId}, and a
     * USER_TASK's {@code escalateTo}, which routes the step there exactly the same way.
     */
    private java.util.Map<String, java.util.Set<String>> timeoutRoutes() {
        var routes = new java.util.HashMap<String, java.util.Set<String>>();
        for (var step : steps) {
            if (step.id() == null) continue;
            if (step.onTimeoutStepId() != null && !step.onTimeoutStepId().isBlank()) {
                routes.computeIfAbsent(step.id(), k -> new java.util.HashSet<>()).add(step.onTimeoutStepId());
            }
            if (step.escalation() != null) {
                for (var level : step.escalation()) {
                    if (level != null && level.escalateTo() != null && !level.escalateTo().isBlank()) {
                        routes.computeIfAbsent(step.id(), k -> new java.util.HashSet<>()).add(level.escalateTo());
                    }
                }
            }
        }
        return routes;
    }

    /**
     * Non-fatal style guidance toward the FORK/JOIN gateway model: a normal step should have a
     * single incoming and a single outgoing flow, using FORK to split and JOIN to merge. These are
     * WARNINGS, not errors — edges into a compensation step, and the edge from a step to its own
     * {@code onTimeoutStepId} (or {@code escalateTo}) branch, are excluded from the counts (a
     * compensation needs no incoming edge at all now, but definitions written before that anchored
     * it to some step with a permanently false guard, and that anchor was never real flow) — and
     * conditional splits (several guarded successors) stay allowed. Returns one message per node
     * that could be clearer.
     */
    public List<String> topologyWarnings() {
        if (steps == null || steps.isEmpty()) return List.of();
        var compensationTargets = compensationTargets();
        var timeoutRoutes = timeoutRoutes();
        // Real outgoing edges per node, excluding the anchor edges into compensation steps and the
        // edge from a step to its own on-timeout branch: that one is the route the engine takes when
        // the step runs out of time (onTimeoutStepId), not a second flow out of it.
        var realOut = new java.util.LinkedHashMap<String, Integer>();
        for (var step : steps) {
            for (var pre : step.preconditionIds()) {
                if (compensationTargets.contains(step.id())) continue; // anchor edge — not real flow
                if (step.id() != null && timeoutRoutes.getOrDefault(pre, java.util.Set.of()).contains(step.id())) continue; // timeout route
                realOut.merge(pre, 1, Integer::sum);
            }
        }
        var warnings = new java.util.ArrayList<String>();
        for (var step : steps) {
            if (step.id() == null) continue;
            int in = step.preconditionIds().size();
            if (in > 1 && step.type() != StepType.JOIN) {
                warnings.add("Step '" + step.id() + "' has " + in + " incoming flows but is not a JOIN"
                        + " — merge branches through a JOIN so its semantics (all vs any) are explicit.");
            }
            int out = realOut.getOrDefault(step.id(), 0);
            if (out > 1 && step.type() != StepType.FORK && step.type() != StepType.CHOICE) {
                warnings.add("Step '" + step.id() + "' has " + out + " outgoing flows but is not a FORK"
                        + " — split through a FORK to keep the graph unambiguous.");
            }
        }
        warnings.addAll(choiceWithoutDefaultWarnings());
        warnings.addAll(loopAnalysis().warnings());
        warnings.addAll(replyAnalysis().warnings());
        // Wait fields written on a request step instead of inside its awaitReply: ignored, as they always
        // were — a warning, so a definition that carries them keeps loading.
        for (var step : steps) {
            if (step.id() == null) continue;
            warnings.addAll(io.mateu.workflow.analysis.AwaitReplyRules.misplacedWaitFieldWarnings(step.id(),
                    step.type() == null ? null : step.type().name(),
                    step.messageName() != null && !step.messageName().isBlank(),
                    step.correlationExpression() != null && !step.correlationExpression().isBlank()));
        }
        return warnings;
    }

    /**
     * A CHOICE takes the single successor whose guard is the first to hold, evaluating them from the
     * longest guard expression to the shortest. A successor with no guard is the default: it always
     * holds, and being the shortest it is tried last, so it is the else branch. Without one, a CHOICE
     * whose guards are all false at runtime takes no branch at all — a valid but easily-unintended
     * dead end — so warn the author, matching the "no match, no output" runtime behaviour.
     */
    private List<String> choiceWithoutDefaultWarnings() {
        if (steps == null || steps.isEmpty()) return List.of();
        var warnings = new java.util.ArrayList<String>();
        for (var choice : steps) {
            if (choice.id() == null || choice.type() != StepType.CHOICE) continue;
            var successors = steps.stream()
                    .filter(s -> s.resolvedPreconditions().stream()
                            .anyMatch(p -> choice.id().equals(p.stepId())))
                    .toList();
            boolean hasDefault = successors.stream()
                    .flatMap(s -> s.resolvedPreconditions().stream())
                    .filter(p -> choice.id().equals(p.stepId()))
                    .anyMatch(p -> !p.hasGuard());
            if (!successors.isEmpty() && !hasDefault) {
                warnings.add("CHOICE '" + choice.id() + "' has no default branch (a successor whose"
                        + " link carries no guard). If no guard holds at runtime it takes no branch.");
            }
        }
        return warnings;
    }

    /** DFS step for cycle detection: {@code path} is the grey set (current walk), {@code acyclic} the black set. */
    private void checkNoPreconditionCycle(String stepId, java.util.Map<String, List<String>> preconditions,
                                          java.util.LinkedHashSet<String> path, java.util.Set<String> acyclic) {
        if (acyclic.contains(stepId)) return;
        if (!path.add(stepId)) {
            throw new IllegalStateException(
                    "Steps form a precondition cycle (" + String.join(" → ", path)
                            + " → " + stepId + "), so none of them could ever run.");
        }
        for (var preconditionStepId : preconditions.getOrDefault(stepId, List.of())) {
            checkNoPreconditionCycle(preconditionStepId, preconditions, path, acyclic);
        }
        path.remove(stepId);
        acyclic.add(stepId);
    }

    @Override
    public int maxConcurrentExecutions() {
        return (limitConcurrentExecutions)?maxConcurrentExecutions:1;
    }

    @Override
    public List<Step> steps() {
        return steps != null?steps:List.of();
    }

    @Override
    public ListingData<io.mateu.uidl.data.Option> search(String fieldName, String searchText, Pageable pageable, HttpRequest httpRequest) {
        // A step cannot be its own precondition (nor its own compensation), so exclude the step
        // currently being edited from the options. Its state bubbles up with the lookup action
        // (see @Lookup(bubble = true) on preconditionStepId/compensationStepId).
        var currentStep = httpRequest == null ? null : httpRequest.getInitiatorState(Step.class);
        var currentStepId = currentStep == null ? null : currentStep.id();
        return ListingData.of(steps.stream()
                .filter(step -> currentStepId == null || !currentStepId.equals(step.id()))
                .map(step -> new io.mateu.uidl.data.Option(
                        step.id(),
                        step.name()
                ))
                .toList());
    }
}
