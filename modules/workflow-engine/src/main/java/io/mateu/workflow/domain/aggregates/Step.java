package io.mateu.workflow.domain.aggregates;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import io.mateu.uidl.annotations.*;
import io.mateu.uidl.data.FieldStereotype;
import io.mateu.uidl.interfaces.Identifiable;
import io.mateu.workflow.infra.in.ui.suppliers.WorkflowDefinitionIdLabelSupplier;
import io.mateu.workflow.infra.in.ui.suppliers.WorkflowDefinitionIdOptionsSupplier;
import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.time.Moments;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import lombok.With;

import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;

@With
@FoldedLayout
@Zones({
        @Zone(name = "main", width = "25%"),
        @Zone(name = "precondition", width = "25%"),
        @Zone(name = "execution", width = "25%"),
        @Zone(name = "reliability", width = "25%")
})
public record Step(
        @Section(value = "Main", zone = "main")
        @NotEmpty
        String id,
        @Hidden
        String workflowDefinitionId,
        @NotNull
        StepType type,
        @NotEmpty
        String name,
        @HiddenInList
        @Stereotype(FieldStereotype.textarea)
        String description,
        @Section(value = "Precondition", zone = "precondition")

        //@HiddenInList
        //StepPrecondition precondition,
        @Lookup(bubble = true)
        String preconditionStepId,
        /**
         * IDs of the steps that must ALL have completed before this one can start. Preferred
         * over the singular {@code preconditionStepId}, which remains a valid way to declare a
         * single precondition. See {@link #preconditions()}.
         */
        @HiddenInList
        List<String> preconditionStepIds,
        /**
         * The incoming links of this step, each with its own guard. The way to say "wait for this
         * step, and only by this route if that holds"; the two older fields say which steps to
         * wait for and nothing about the routes.
         *
         * <p>Takes precedence over {@code preconditionStepIds} and {@code preconditionStepId} when
         * declared. Both remain valid — every definition written before this field existed uses
         * them.
         */
        @HiddenInList
        List<Precondition> preconditions,
        /**
         * Deprecated: say it on the link instead ({@link Precondition#expression()}). A condition
         * is about a route into a step, and a step-level one is only the special case where every
         * route asks the same thing — which {@link #resolvedPreconditions()} now expresses by
         * folding this expression into each link, so a guard has exactly one home and one
         * evaluation path.
         *
         * <p>Still read, so every definition written before links could carry guards keeps
         * working. On a step with no links at all — an entry point — it is the only place a
         * condition can go, and it is evaluated as the step's own gate.
         */
        String preconditionExpression,

        /**
         * Deprecated and ignored: parallelism is expressed with FORK/JOIN and preconditions —
         * every step whose preconditions are met starts concurrently. Kept only so persisted
         * stepJson and old definition files keep deserializing.
         */
        @Section(value = "Execution", zone = "execution")
        boolean parallel,
        @HiddenInList
        @Hidden("state['type'] != 'ACTION'")
        String topic,
        @HiddenInList
        @Hidden("state['type'] != 'USER_TASK'")
        String formId,
        @HiddenInList
        @Hidden("state['type'] != 'RULE'")
        String ruleId,
        @HiddenInList
        @Hidden("state['type'] != 'PROCESS'")
        @Lookup(search = WorkflowDefinitionIdOptionsSupplier.class, label = WorkflowDefinitionIdLabelSupplier.class)
        String childWorkflowDefinitionId,
        /**
         * PROCESS only: names of the child process variables copied back into the parent when
         * the child completes. Empty or absent means none.
         */
        @HiddenInList
        @Hidden("state['type'] != 'PROCESS'")
        List<String> outputVariables,
        @HiddenInList
        @Hidden("state['type'] != 'TIMER'")
        @JsonDeserialize(using = TimeoutDeserializer.class)
        long duration,
        @HiddenInList
        @Hidden("state['type'] != 'TIMER'")
        String untilVariable,
        @HiddenInList
        @Hidden("state['type'] != 'WAIT_FOR_MESSAGE' && state['type'] != 'SEND_MESSAGE'")
        String messageName,
        @HiddenInList
        @Hidden("state['type'] != 'WAIT_FOR_MESSAGE' && state['type'] != 'SEND_MESSAGE'")
        String correlationExpression,
        /**
         * SEND_MESSAGE only: names of the process variables to carry in the message. Empty or
         * absent means the message carries no variables — process state is never sent implicitly.
         */
        @HiddenInList
        @Hidden("state['type'] != 'SEND_MESSAGE'")
        List<String> messageVariables,
        @Section(value = "Reliability", zone = "reliability")
        @JsonDeserialize(using = TimeoutDeserializer.class)
        long timeout,
        @HiddenInList
        int retries,
        // @JsonAlias keeps definitions and in-flight step JSON written before the rename (the field
        // was `rollbackable`) deserialising unchanged — the value lives in the persisted stepJson.
        @HiddenInList
        @com.fasterxml.jackson.annotation.JsonAlias("rollbackable")
        boolean compensable,
        @Hidden("!state['compensable']")
        @Lookup(bubble = true)
        String compensationStepId,
        /**
         * The step to run when THIS step times out — its {@code timeout} elapses with the step still
         * unfinished, after any retries are exhausted. A native alternative to racing the step against
         * a parallel TIMER: instead of the timeout failing the process, flow routes to this step (the
         * step's own on-timeout branch). The timed-out step ends {@code TIMEOUT} (terminal) and, while
         * it carries this, is not counted as a process failure. Compensation cannot express this —
         * compensation only undoes steps that <em>succeeded</em>, and a timed-out step never did, so it
         * has nothing to compensate; this routes forward instead of rolling back.
         */
        @HiddenInList
        @Hidden("state['timeout'] == 0")
        @Lookup(bubble = true)
        String onTimeoutStepId,
        /**
         * Cap on how many times this step may SUCCESSFULLY run within one process instance — a
         * runtime backstop against runaway loops. 0 inherits the workflow's
         * {@code defaultMaxStepExecutions}; both 0 = unbounded. (Design metadata today: the engine
         * runs each step once; enforced when step re-execution lands.)
         */
        @HiddenInList
        int maxSuccessfulExecutions,
        /**
         * JOIN only: whether the join waits for ALL incoming branches ({@link JoinType#AND}, the
         * default) or proceeds on ANY one ({@link JoinType#XOR}). Null is treated as AND.
         */
        @HiddenInList
        @Hidden("state['type'] != 'JOIN'")
        JoinType joinType,
        /**
         * Flow-authorization for this step: the scopes and roles the caller must ALL hold for this
         * step to run. A step-level gate on top of the definition-level one — e.g. an approval step
         * that needs a scope the rest of the flow does not.
         *
         * <p><b>Declared and not yet enforced.</b> The definition-level requirements are checked when
         * a process is created, where the caller is still on the request; these would be checked when
         * the step runs, which can be a week later on another pod, and that needs the caller's
         * snapshot to have been stored with the process. It has not been. Until then this parses,
         * round-trips and does nothing — stated here rather than left to be discovered.
         */
        @HiddenInList
        List<String> requiredScopes,
        @HiddenInList
        List<String> requiredRoles,
        /**
         * LOCK/UNLOCK only: the lock domain this step acts on (e.g. {@code "booking"}). Together
         * with {@link #lockKey} it names the lock — every step and process sharing the pair is
         * serialized against each other. Ignored on any other step type.
         */
        @HiddenInList
        @Hidden("state['type'] != 'LOCK' && state['type'] != 'UNLOCK'")
        String lockName,
        /**
         * LOCK/UNLOCK only: a JEXL expression evaluated against the process variables to the key
         * that is locked — e.g. {@code bookingId} to serialize by reservation. Ignored on any other
         * step type.
         */
        @HiddenInList
        @Hidden("state['type'] != 'LOCK' && state['type'] != 'UNLOCK'")
        String lockKey,
        /**
         * ACTION only: the task contract this step runs, referenced as {@code <id>} or
         * {@code <id>@<version>}. When a bare id is given, the engine pins the latest version at
         * import (see the task import), so the reference the step dispatches is always fully
         * qualified. The contract's topic is the step's default destination; an explicit
         * {@code topic} on the step overrides it. Ignored on any other step type.
         */
        @HiddenInList
        @Hidden("state['type'] != 'ACTION'")
        String task,
        /**
         * REPLY only: the process variables the reply is made of — the reply is a JSON object with
         * one member per listed variable (the counterpart of a PROCESS step's
         * {@code outputVariables}). Mutually exclusive with {@link #replyExpression}; neither means
         * an empty object, a plain acknowledgement. Ignored on any other step type.
         */
        @HiddenInList
        @Hidden("state['type'] != 'REPLY'")
        List<String> replyVariables,
        /**
         * REPLY only: a JEXL expression over the process variables whose value is the reply — e.g.
         * {@code {'bookingId': bookingId, 'status': 'CONFIRMED'}}. Mutually exclusive with
         * {@link #replyVariables}. Ignored on any other step type.
         */
        @HiddenInList
        @Hidden("state['type'] != 'REPLY'")
        String replyExpression,
        /**
         * REPLY only: a structured payload template — the reply written as JSON/YAML whose string
         * leaves may hold {@code ${…}} JEXL expressions (see {@code io.mateu.workflow.template.Templates}).
         * Exclusive with {@link #replyVariables} and {@link #replyExpression}.
         */
        @Hidden
        Object replyTemplate,
        /** PUBLISH_EVENT only: the event to publish (see {@link PublishEvent}). */
        @Hidden
        PublishEvent event,
        /** HTTP_CALL only: the request to make and how to read its response (see {@link HttpCall}). */
        @Hidden
        HttpCall http,
        /**
         * TIMER only: the moment to wait for, in business terms — "3 days before check-in, at 09:00
         * hotel time" (see {@link Moment}). Exclusive with {@code duration} and {@code untilVariable};
         * unlike them it follows the process's variables while the timer waits.
         */
        @Hidden
        Moment until,
        /**
         * Any step that can time out: a moment by which it must have finished, computed from the
         * process's data. Reaching it is a timeout — {@code onTimeoutStepId} or failure — and, unlike
         * {@code timeout}, it does not restart with a retry. With {@code timeout} too, the earlier wins.
         */
        @Hidden
        Moment deadline,
        /** LLM_CALL only: what to ask the model and where its answer goes (see {@link LlmCall}). */
        @Hidden
        LlmCall llm,
        /**
         * WAIT_FOR_MESSAGE only: a domain event that is this step's message (see {@link EventWait}) —
         * an event of its type arriving on its destination becomes {@code messageName} with the
         * correlation key and variables it renders. Left out of the JSON when absent, so a step that
         * declares none serialises — and hashes into a definition version — exactly as before.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        EventWait onEvent,
        /**
         * HTTP_CALL and PUBLISH_EVENT only: the reply the step waits for after sending its request
         * (see {@link AwaitReply}). The wait is armed in the same unit of work that sends the request,
         * so a fast reply is never lost. Left out of the JSON when absent, like {@code onEvent}.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        AwaitReply awaitReply,
        /**
         * Multi-instance: run this step once per element of a list (see {@link ForEach}). Left out of
         * the JSON when absent, so a step that declares none hashes into a definition version exactly
         * as before.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        ForEach forEach,
        /** Run this step again until a condition holds (see {@link Repeat}). Absent = runs once. */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Repeat repeat,
        /** An explicit back-edge re-running the section from {@code to} to this step (see {@link LoopBack}). */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        LoopBack loopBack,
        /**
         * USER_TASK only: who the task is for — assignee, candidate users and groups — and how urgent
         * it is (see {@link TaskAssignment}), rendered from the process when the task is created. Left
         * out of the JSON when absent, so a step without one hashes into a definition version as before.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        TaskAssignment assignment,
        /**
         * USER_TASK only: what happens while the task stays open — reassign, notify, or route the
         * process elsewhere — each {@code after} a duration from the task's creation (see
         * {@link Escalation}). Timer-driven by the deadline scan. Absent or empty: none.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
        List<Escalation> escalation,
        /**
         * True: this step's {@code outputVariables} are sensitive — added to the definition's
         * {@code sensitiveVariables} (encrypted at rest and in transit, masked, kept out of search
         * attributes and LLM prompts). Left out of the JSON when absent, so a step without it hashes into
         * a definition version as before.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Boolean sensitiveOutputs,
        /**
         * Worker steps only (ACTION, HTTP_CALL, LLM_CALL, RULE): 0–100, higher first; null means
         * the default, 50. Honoured by the HTTP worker queue, the embedded worker pool and the rate-limited
         * dispatch queue; carried on the task for Kafka workers (a topic keeps its own order). Left out of the
         * JSON when absent, so a step without one hashes into a definition version as before.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Integer priority,
        /**
         * CONTINUE_AS_NEW only: which definition version the next run starts from and which variables it
         * carries (see {@link ContinueAsNew}); null means the same version with every variable.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        ContinueAsNew continueAsNew,
        /** AGENT only: published catalogue reference and explicit task input. */
        @HiddenInList
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        AgentCall agent,
        /**
         * XOR JOIN only: true makes the join, once it goes on with the first branch, abandon the others —
         * their steps still waiting or running are cancelled, and the compensable steps of theirs that
         * completed are compensated, newest first, as a cleanup beside the flow (not a saga rollback:
         * the process carries on, and a cleanup that fails is an incident). Absent or false: the other
         * branches run on, as they always have. Left out of the JSON unless true, so a step without it
         * hashes into a definition version as before.
         */
        @HiddenInList
        @Hidden("state['type'] != 'JOIN' || state['joinType'] != 'XOR'")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Boolean compensateLosers,
        /**
         * END only: true makes reaching this END also compensate, as a cleanup, the compensable steps
         * that completed on the branches it cut short (a branch with a step the END cancelled). Absent or
         * false: only the steps whose work completed <em>after</em> the END cancelled them are
         * compensated. Left out of the JSON unless true, so a step without it hashes into a definition
         * version as before.
         */
        @HiddenInList
        @Hidden("state['type'] != 'END'")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Boolean compensateAbandoned,
        /**
         * PROCESS only: the child workflow written in line — the same steps a definition has — as the
         * alternative to naming one with {@code childWorkflowDefinitionId} (a step declares exactly one
         * of the two). Each run of the step, each item under a {@code forEach}, starts a child process
         * of it, exactly as it would of a named child; see
         * {@link io.mateu.workflow.domain.services.EmbeddedProcessDefinitions}. Left out of the JSON when
         * absent, so a step without one hashes into a definition version as before.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
        List<Step> steps,
        /**
         * END only: true makes reaching this END roll the process back on purpose — what is still in
         * flight is cancelled and every compensable step that completed is compensated, newest first,
         * exactly as a failed process's saga rollback does; the process ends COMPENSATED
         * (COMPENSATION_FAILED if a compensation fails). For a business decision to undo ("the guest
         * cancelled"), where nothing failed. Absent or false: the END completes the process. Left out of
         * the JSON unless true, so a step without it hashes into a definition version as before.
         */
        @HiddenInList
        @Hidden("state['type'] != 'END'")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Boolean compensate,
        /**
         * TRANSFORM only: the variables to write, as a map of name → structured template (see
         * {@code io.mateu.workflow.template.Templates}): {@code total: "${sum(items, i -> i.price)}"}. A leaf
         * that is one expression keeps its type — a list or a map is stored as JSON text, as a worker's
         * would be. Every value is rendered first and the variables are written together; an expression
         * that fails, or a value that renders to null, fails the step. Left out of the JSON when absent,
         * so a step without it hashes into a definition version as before.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        Object set,
        /**
         * TRANSFORM only: the variables to remove from the process — large intermediates a later step no
         * longer needs. Applied after {@link #set}. Left out of the JSON when empty.
         */
        @HiddenInList
        @Hidden("state['type'] != 'TRANSFORM'")
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
        List<String> unset,
        /**
         * ACTION, USER_TASK, RULE and PROCESS: what the step receives, as a map of name → structured template
         * (the same templates as an HTTP body: a leaf that is exactly one {@code ${…}} keeps its type). When
         * present the worker, the form, the rule or the child process gets these variables and no other;
         * absent, it gets every variable of the process, as always. Rendered at each dispatch, a forEach
         * iteration's item included. Left out of the JSON when absent.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        java.util.Map<String, Object> input,
        /**
         * ACTION, USER_TASK, RULE and PROCESS: what reaches the process when the step completes, as a map of
         * variable name → JEXL expression over what it returned (each returned variable by name and all of
         * them as {@code result}; the process variables, {@code process}, {@code step}, {@code now} and
         * {@code businessKey} too). When present only these variables are written; absent, everything the
         * step returned is (for a PROCESS, its {@code outputVariables}). Not together with
         * {@code outputVariables}. Left out of the JSON when absent.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        java.util.Map<String, String> output,
        /**
         * The id of the group (the definition's {@code groups}) this step belongs to: the steps of a group
         * fail, are compensated and route on as one (see {@link StepGroup}). Null — the default — for none.
         * Left out of the JSON when absent.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String group,
        /**
         * A compensation step only: the step to run when THIS compensation fails for good (its retries
         * exhausted) — a person releasing by hand what the compensation could not, a notification. Once that
         * step completes the rollback goes on with the next compensation instead of stopping; if it fails
         * too, the rollback stops as it does for a compensation without one. Null — the default — for none.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String onErrorStepId,
        /**
         * Engine-filled, never written in a file: the definition of {@link #group}, copied onto the step when
         * its execution is created, so the running process carries the group's timeout and routes with it.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        StepGroup groupSpec,
        /**
         * Engine-filled, never written in a file: the namespace of the definition, copied onto the step when its
         * execution is created, so the tasks it sends (a USER_TASK's to the forms engine) carry it.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String namespace,
        /**
         * WAIT_FOR_MESSAGE only: how long a message that arrives <em>before</em> this step waits for it is kept
         * for it — an ISO-8601 duration ({@code PT24H}). A message nobody is waiting for is stored by message
         * name and correlation key when some deployed step waiting for that name declares a buffer (for the
         * longest one declared); when this step starts waiting, or its correlation key moves, it takes the
         * newest one kept for it that arrived within its own buffer. Null — the default — keeps the old
         * contract: a message that matches no waiting step is ignored. Left out of the JSON when absent.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String buffer,
        /**
         * How this step is tried again when it fails: {@code {retries, backoff, multiplier, max}}, each optional
         * (see {@link RetryPolicy}). What it leaves out comes from {@link #retries}, then the group's policy, then
         * the engine's backoff settings. Null — the default — keeps {@code retries} and the engine's backoff.
         */
        @Hidden
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        RetryPolicy retryPolicy
) implements Identifiable {

    /** The shape before per-step retry policies: the step has none. */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression, Object replyTemplate, PublishEvent event, HttpCall http,
                Moment until, Moment deadline, LlmCall llm, EventWait onEvent, AwaitReply awaitReply,
                ForEach forEach, Repeat repeat, LoopBack loopBack, TaskAssignment assignment,
                List<Escalation> escalation, Boolean sensitiveOutputs, Integer priority, ContinueAsNew continueAsNew,
                AgentCall agent, Boolean compensateLosers, Boolean compensateAbandoned, List<Step> steps,
                Boolean compensate, Object set, List<String> unset, java.util.Map<String, Object> input,
                java.util.Map<String, String> output, String group, String onErrorStepId, StepGroup groupSpec,
                String namespace, String buffer) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, replyTemplate, event, http, until, deadline,
                llm, onEvent, awaitReply, forEach, repeat, loopBack, assignment, escalation, sensitiveOutputs,
                priority, continueAsNew, agent, compensateLosers, compensateAbandoned, steps, compensate, set, unset,
                input, output, group, onErrorStepId, groupSpec, namespace, buffer, null);
    }

    /**
     * The retry policy in force for this step: its own {@code retryPolicy}, its {@code retries} when it has no
     * count of its own, then its group's policy. Never null (an empty policy means: no retries, the engine's
     * backoff). An AGENT step is never retried.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public RetryPolicy effectiveRetryPolicy() {
        if (StepType.AGENT.equals(type)) {
            return new RetryPolicy(0, null, null, null);
        }
        var own = retryPolicy == null ? new RetryPolicy(null, null, null, null) : retryPolicy;
        if (own.retries() == null && retries > 0) {
            own = new RetryPolicy(retries, own.backoff(), own.multiplier(), own.max());
        }
        var policy = own.over(groupSpec == null ? null : groupSpec.retryPolicy());
        return policy.retries() == null ? new RetryPolicy(0, policy.backoff(), policy.multiplier(), policy.max())
                : policy;
    }

    /** How many times this step is tried again after a failure ({@link #effectiveRetryPolicy()}). */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public int maxRetries() {
        return effectiveRetryPolicy().retries();
    }

    /** The shape before message buffers: the step keeps none. */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression, Object replyTemplate, PublishEvent event, HttpCall http,
                Moment until, Moment deadline, LlmCall llm, EventWait onEvent, AwaitReply awaitReply,
                ForEach forEach, Repeat repeat, LoopBack loopBack, TaskAssignment assignment,
                List<Escalation> escalation, Boolean sensitiveOutputs, Integer priority, ContinueAsNew continueAsNew,
                AgentCall agent, Boolean compensateLosers, Boolean compensateAbandoned, List<Step> steps,
                Boolean compensate, Object set, List<String> unset, java.util.Map<String, Object> input,
                java.util.Map<String, String> output, String group, String onErrorStepId, StepGroup groupSpec,
                String namespace) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, replyTemplate, event, http, until, deadline,
                llm, onEvent, awaitReply, forEach, repeat, loopBack, assignment, escalation, sensitiveOutputs,
                priority, continueAsNew, agent, compensateLosers, compensateAbandoned, steps, compensate, set, unset,
                input, output, group, onErrorStepId, groupSpec, namespace, null, null);
    }

    /**
     * How long a message that arrives before this step waits for it is kept for it ({@link #buffer}), or null
     * when the step keeps none (or the value is not a positive ISO-8601 duration — refused at import).
     */
    public java.time.Duration bufferTtl() {
        if (buffer == null || buffer.isBlank()) {
            return null;
        }
        try {
            var ttl = java.time.Duration.parse(buffer.trim());
            return ttl.isNegative() || ttl.isZero() ? null : ttl;
        } catch (java.time.format.DateTimeParseException e) {
            return null;
        }
    }

    /** The shape this record had before groups and compensation fallbacks, so every caller of the full constructor keeps compiling. */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression, Object replyTemplate, PublishEvent event, HttpCall http,
                Moment until, Moment deadline, LlmCall llm, EventWait onEvent, AwaitReply awaitReply,
                ForEach forEach, Repeat repeat, LoopBack loopBack, TaskAssignment assignment,
                List<Escalation> escalation, Boolean sensitiveOutputs, Integer priority, ContinueAsNew continueAsNew,
                AgentCall agent, Boolean compensateLosers, Boolean compensateAbandoned, List<Step> steps,
                Boolean compensate, Object set, List<String> unset, java.util.Map<String, Object> input,
                java.util.Map<String, String> output) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, replyTemplate, event, http, until, deadline,
                llm, onEvent, awaitReply, forEach, repeat, loopBack, assignment, escalation, sensitiveOutputs,
                priority, continueAsNew, agent, compensateLosers, compensateAbandoned, steps, compensate, set, unset,
                input, output, null, null, null, null, null);
    }

    /** The shape before namespaces: the step carries none. */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression, Object replyTemplate, PublishEvent event, HttpCall http,
                Moment until, Moment deadline, LlmCall llm, EventWait onEvent, AwaitReply awaitReply,
                ForEach forEach, Repeat repeat, LoopBack loopBack, TaskAssignment assignment,
                List<Escalation> escalation, Boolean sensitiveOutputs, Integer priority, ContinueAsNew continueAsNew,
                AgentCall agent, Boolean compensateLosers, Boolean compensateAbandoned, List<Step> steps,
                Boolean compensate, Object set, List<String> unset, java.util.Map<String, Object> input,
                java.util.Map<String, String> output, String group, String onErrorStepId, StepGroup groupSpec) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, replyTemplate, event, http, until, deadline,
                llm, onEvent, awaitReply, forEach, repeat, loopBack, assignment, escalation, sensitiveOutputs,
                priority, continueAsNew, agent, compensateLosers, compensateAbandoned, steps, compensate, set, unset,
                input, output, group, onErrorStepId, groupSpec, null, null);
    }

    /** Whether this step belongs to a group. */
    public boolean inGroup() {
        return group != null && !group.isBlank();
    }

    /** Whether this compensation has a step to run when it fails. */
    public boolean hasCompensationFallback() {
        return onErrorStepId != null && !onErrorStepId.isBlank();
    }

    /** The shape this record had before {@code input}/{@code output}, so every caller of the full constructor keeps compiling. */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression, Object replyTemplate, PublishEvent event, HttpCall http,
                Moment until, Moment deadline, LlmCall llm, EventWait onEvent, AwaitReply awaitReply,
                ForEach forEach, Repeat repeat, LoopBack loopBack, TaskAssignment assignment,
                List<Escalation> escalation, Boolean sensitiveOutputs, Integer priority, ContinueAsNew continueAsNew,
                AgentCall agent, Boolean compensateLosers, Boolean compensateAbandoned, List<Step> steps,
                Boolean compensate, Object set, List<String> unset) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, replyTemplate, event, http, until, deadline,
                llm, onEvent, awaitReply, forEach, repeat, loopBack, assignment, escalation, sensitiveOutputs,
                priority, continueAsNew, agent, compensateLosers, compensateAbandoned, steps, compensate, set, unset,
                null, null);
    }

    /** Whether this step maps what it receives ({@code input}) or what it returns ({@code output}). */
    public boolean mapsInput() {
        return input != null;
    }

    /** Whether this step maps what reaches the process with an {@code output} block. */
    public boolean mapsOutput() {
        return output != null;
    }

    /** The shape this record had before TRANSFORM's {@code set}/{@code unset}, so every caller of the full constructor keeps compiling. */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression, Object replyTemplate, PublishEvent event, HttpCall http,
                Moment until, Moment deadline, LlmCall llm, EventWait onEvent, AwaitReply awaitReply,
                ForEach forEach, Repeat repeat, LoopBack loopBack, TaskAssignment assignment,
                List<Escalation> escalation, Boolean sensitiveOutputs, Integer priority, ContinueAsNew continueAsNew,
                AgentCall agent, Boolean compensateLosers, Boolean compensateAbandoned, List<Step> steps,
                Boolean compensate) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, replyTemplate, event, http, until, deadline,
                llm, onEvent, awaitReply, forEach, repeat, loopBack, assignment, escalation, sensitiveOutputs,
                priority, continueAsNew, agent, compensateLosers, compensateAbandoned, steps, compensate, null, null);
    }

    /** The shape this record had before {@code compensate}, so every caller of the full constructor keeps compiling. */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression, Object replyTemplate, PublishEvent event, HttpCall http,
                Moment until, Moment deadline, LlmCall llm, EventWait onEvent, AwaitReply awaitReply,
                ForEach forEach, Repeat repeat, LoopBack loopBack, TaskAssignment assignment,
                List<Escalation> escalation, Boolean sensitiveOutputs, Integer priority, ContinueAsNew continueAsNew,
                AgentCall agent, Boolean compensateLosers, Boolean compensateAbandoned, List<Step> steps) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, replyTemplate, event, http, until, deadline,
                llm, onEvent, awaitReply, forEach, repeat, loopBack, assignment, escalation, sensitiveOutputs,
                priority, continueAsNew, agent, compensateLosers, compensateAbandoned, steps, null);
    }

    /** Whether this is an END that rolls the process back on purpose (see {@link #compensate}). */
    public boolean compensates() {
        return Boolean.TRUE.equals(compensate);
    }

    /** The shape this record had before {@code compensateLosers}/{@code compensateAbandoned} and inline PROCESS bodies, so every caller of the full constructor keeps compiling. */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression, Object replyTemplate, PublishEvent event, HttpCall http,
                Moment until, Moment deadline, LlmCall llm, EventWait onEvent, AwaitReply awaitReply,
                ForEach forEach, Repeat repeat, LoopBack loopBack, TaskAssignment assignment,
                List<Escalation> escalation, Boolean sensitiveOutputs, Integer priority, ContinueAsNew continueAsNew,
                AgentCall agent) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, replyTemplate, event, http, until, deadline,
                llm, onEvent, awaitReply, forEach, repeat, loopBack, assignment, escalation, sensitiveOutputs,
                priority, continueAsNew, agent, null, null, null, null);
    }

    /** Whether this is an XOR JOIN that abandons, and cleans up after, the branches it does not go on with. */
    public boolean compensatesLosers() {
        return Boolean.TRUE.equals(compensateLosers);
    }

    /** Whether this is an END that cleans up after the branches it cuts short. */
    public boolean compensatesAbandoned() {
        return Boolean.TRUE.equals(compensateAbandoned);
    }

    /** The shape this record had before {@code agent}, so every caller of the full constructor keeps compiling. */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression, Object replyTemplate, PublishEvent event, HttpCall http,
                Moment until, Moment deadline, LlmCall llm, EventWait onEvent, AwaitReply awaitReply,
                ForEach forEach, Repeat repeat, LoopBack loopBack, TaskAssignment assignment,
                List<Escalation> escalation, Boolean sensitiveOutputs, Integer priority, ContinueAsNew continueAsNew) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, replyTemplate, event, http, until, deadline,
                llm, onEvent, awaitReply, forEach, repeat, loopBack, assignment, escalation, sensitiveOutputs,
                priority, continueAsNew, null, null, null, null, null);
    }

    public Step {
        if (type == StepType.AGENT && timeout == 0) timeout = 300000;
        // false is the default: kept out of the JSON like absent, so it never changes a version hash.
        if (Boolean.FALSE.equals(compensateLosers)) compensateLosers = null;
        if (Boolean.FALSE.equals(compensateAbandoned)) compensateAbandoned = null;
        if (Boolean.FALSE.equals(compensate)) compensate = null;
        requiredScopes = requiredScopes == null ? List.of() : List.copyOf(requiredScopes);
        requiredRoles = requiredRoles == null ? List.of() : List.copyOf(requiredRoles);
        steps = steps == null || steps.isEmpty() ? null : java.util.Collections.unmodifiableList(new java.util.ArrayList<>(steps));
    }

    /** The shape this record had before {@code awaitReply}, so every caller of the full constructor keeps compiling. */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression, Object replyTemplate, PublishEvent event, HttpCall http,
                Moment until, Moment deadline, LlmCall llm, EventWait onEvent) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, replyTemplate, event, http, until, deadline,
                llm, onEvent, null);
    }

    /**
     * Whether this step, once started, waits for a message: a WAIT_FOR_MESSAGE, or an HTTP_CALL /
     * PUBLISH_EVENT with an {@code awaitReply}. Everything that finds, routes or completes a waiting step
     * asks this rather than the type, and reads the wait through {@link #messageWait()}.
     */
    public boolean awaitsMessage() {
        return StepType.WAIT_FOR_MESSAGE.equals(type) || awaitsReply();
    }

    /** Whether this is an HTTP_CALL or a PUBLISH_EVENT that waits for a reply to its request. */
    public boolean awaitsReply() {
        return awaitReply != null && (StepType.HTTP_CALL.equals(type) || StepType.PUBLISH_EVENT.equals(type));
    }

    /**
     * This step as a message wait: itself for a WAIT_FOR_MESSAGE (or any other step), and for a step that
     * {@link #awaitsReply()} a copy whose {@code messageName}, {@code correlationExpression} and
     * {@code onEvent} are its reply's — so correlation reads one shape whichever way the wait was written.
     */
    public Step messageWait() {
        if (!awaitsReply()) {
            return this;
        }
        return withMessageName(awaitReply.messageName())
                .withCorrelationExpression(awaitReply.correlationExpression())
                .withOnEvent(awaitReply.onEvent());
    }

    /** The shape this record had before loops and multi-instance, so every caller of the full constructor keeps compiling. */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression, Object replyTemplate, PublishEvent event, HttpCall http,
                Moment until, Moment deadline, LlmCall llm, EventWait onEvent, AwaitReply awaitReply) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, replyTemplate, event, http, until, deadline,
                llm, onEvent, awaitReply, null, null, null);
    }

    /** The shape this record had before USER_TASK assignment and escalation, so every caller of the full constructor keeps compiling. */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression, Object replyTemplate, PublishEvent event, HttpCall http,
                Moment until, Moment deadline, LlmCall llm, EventWait onEvent, AwaitReply awaitReply,
                ForEach forEach, Repeat repeat, LoopBack loopBack) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, replyTemplate, event, http, until, deadline,
                llm, onEvent, awaitReply, forEach, repeat, loopBack, null, null);
    }

    /** The shape this record had before task priority and CONTINUE_AS_NEW, so every caller of the full constructor keeps compiling. */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression, Object replyTemplate, PublishEvent event, HttpCall http,
                Moment until, Moment deadline, LlmCall llm, EventWait onEvent, AwaitReply awaitReply,
                ForEach forEach, Repeat repeat, LoopBack loopBack, TaskAssignment assignment,
                List<Escalation> escalation, Boolean sensitiveOutputs) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, replyTemplate, event, http, until, deadline,
                llm, onEvent, awaitReply, forEach, repeat, loopBack, assignment, escalation, sensitiveOutputs, null, null);
    }

    /** The priority its task is dispatched with: the declared one, or 50. */
    public int effectivePriority() {
        return priority == null ? io.mateu.workflow.analysis.FlowControlRules.DEFAULT_PRIORITY
                : Math.max(io.mateu.workflow.analysis.FlowControlRules.MIN_PRIORITY,
                        Math.min(io.mateu.workflow.analysis.FlowControlRules.MAX_PRIORITY, priority));
    }

    /** The shape this record had before {@code sensitiveOutputs}, so every caller of the full constructor keeps compiling. */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression, Object replyTemplate, PublishEvent event, HttpCall http,
                Moment until, Moment deadline, LlmCall llm, EventWait onEvent, AwaitReply awaitReply,
                ForEach forEach, Repeat repeat, LoopBack loopBack, TaskAssignment assignment,
                List<Escalation> escalation) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, replyTemplate, event, http, until, deadline,
                llm, onEvent, awaitReply, forEach, repeat, loopBack, assignment, escalation, (Boolean) null);
    }

    /** The escalations of this step, in the order they fire; empty when it declares none. */
    public List<Escalation> escalations() {
        if (escalation == null || escalation.isEmpty()) {
            return List.of();
        }
        return escalation.stream()
                .filter(Objects::nonNull)
                .sorted(java.util.Comparator.comparing(Escalation::afterDuration))
                .toList();
    }

    /** The steps this step's escalations may route the process to ({@code escalateTo}). */
    public List<String> escalationTargets() {
        return escalations().stream()
                .map(Escalation::escalateTo)
                .filter(target -> target != null && !target.isBlank())
                .toList();
    }

    /** Whether completing this step may send the flow round again (a {@code repeat} or a {@code loopBack}). */
    public boolean loops() {
        return repeat != null || loopBack != null;
    }

    /**
     * The shape this record had before links could carry their own guards, so that every caller
     * written against it — and there are a great many, in this repository and outside it — keeps
     * compiling and keeps meaning what it meant. Preconditions declared this way have no guards.
     */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, String preconditionExpression,
                boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, int maxSuccessfulExecutions, JoinType joinType) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                null, preconditionExpression, parallel, topic, formId, ruleId, childWorkflowDefinitionId,
                outputVariables, duration, untilVariable, messageName, correlationExpression,
                messageVariables, timeout, retries, compensable, compensationStepId, null,
                maxSuccessfulExecutions, joinType, java.util.List.of(), java.util.List.of(), null, null, null, null, null, null, null, null, null, null);
    }

    /**
     * The shape this record had before it carried lock fields, so every caller of the full
     * constructor — the parser, the copiers, the tests — keeps compiling and locks default to
     * absent. Only LOCK/UNLOCK steps set {@code lockName}/{@code lockKey}.
     */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles, null, null, null, null, null, null, null, null, null, null);
    }

    /**
     * The shape this record had before REPLY steps existed, so every caller of the full
     * constructor keeps compiling and the reply fields default to absent.
     */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, null, null, null, null, null, null, null);
    }

    /**
     * The shape this record had before REPLY could take a template, so every caller of the full
     * constructor keeps compiling.
     */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, null, null, null, null, null);
    }

    /** The shape this record had before PUBLISH_EVENT, so every caller of the full constructor keeps compiling. */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression, Object replyTemplate) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, replyTemplate, null, null, null, null);
    }

    /** The shape this record had before HTTP_CALL, so every caller of the full constructor keeps compiling. */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression, Object replyTemplate, PublishEvent event) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, replyTemplate, event, null, null, null);
    }

    /** The shape this record had before {@code onEvent}, so every caller of the full constructor keeps compiling. */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression, Object replyTemplate, PublishEvent event, HttpCall http,
                Moment until, Moment deadline, LlmCall llm) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, replyTemplate, event, http, until, deadline,
                llm, null);
    }

    /** The shape this record had before moments (until/deadline), so every caller of the full constructor keeps compiling. */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression, Object replyTemplate, PublishEvent event, HttpCall http) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, replyTemplate, event, http, null, null);
    }

    /** The shape this record had before LLM_CALL, so every caller of the full constructor keeps compiling. */
    public Step(String id, String workflowDefinitionId, StepType type, String name, String description,
                String preconditionStepId, List<String> preconditionStepIds, List<Precondition> preconditions,
                String preconditionExpression, boolean parallel, String topic, String formId, String ruleId,
                String childWorkflowDefinitionId, List<String> outputVariables, long duration,
                String untilVariable, String messageName, String correlationExpression,
                List<String> messageVariables, long timeout, int retries, boolean compensable,
                String compensationStepId, String onTimeoutStepId, int maxSuccessfulExecutions,
                JoinType joinType, List<String> requiredScopes, List<String> requiredRoles,
                String lockName, String lockKey, String task, List<String> replyVariables,
                String replyExpression, Object replyTemplate, PublishEvent event, HttpCall http,
                Moment until, Moment deadline) {
        this(id, workflowDefinitionId, type, name, description, preconditionStepId, preconditionStepIds,
                preconditions, preconditionExpression, parallel, topic, formId, ruleId,
                childWorkflowDefinitionId, outputVariables, duration, untilVariable, messageName,
                correlationExpression, messageVariables, timeout, retries, compensable, compensationStepId,
                onTimeoutStepId, maxSuccessfulExecutions, joinType, requiredScopes, requiredRoles,
                lockName, lockKey, task, replyVariables, replyExpression, replyTemplate, event, http, until, deadline, null);
    }

    /**
     * This step's incoming links, whichever way the definition declared them: {@code
     * preconditions} when present, else the plural {@code preconditionStepIds}, else the singular
     * {@code preconditionStepId}, else none. The older two carry no guard, so their links get
     * none — which is what they have always meant.
     *
     * <p>One accessor for three spellings, so everything downstream — eligibility, the topology
     * warnings, the graph — asks the same question and gets the same answer.
     *
     * <p>A step-level {@code preconditionExpression} is folded in here, ANDed onto every link:
     * "this step only runs if X" is the special case of "every route in requires X", and saying it
     * once, in the links, leaves one kind of guard and one place that evaluates it. The folding is
     * what makes a step-level condition visible to everything that reads the links — the CHOICE
     * branch picker above all, which chooses by the guard on the link and used to be blind to it.
     * A step with no links has nothing to fold into; there the expression stays the step's own
     * gate (see {@code isAnEntryPoint}).
     *
     * <p>The fold carries the meaning across too, not just the text. A step-level expression has
     * always <em>discarded</em> the step when false — the flow did not go this way, and the process
     * may finish around it — while a guard written on a link <em>holds</em> it. That difference is
     * real and is kept, as {@link GuardMode} on the folded link, so no definition changes behaviour
     * by being read through here.
     */
    public List<Precondition> resolvedPreconditions() {
        return foldStepGuardInto(declaredPreconditions());
    }

    /** The links exactly as the definition spells them, before the step-level guard is folded in. */
    private List<Precondition> declaredPreconditions() {
        if (preconditions != null && !preconditions.isEmpty()) {
            return preconditions.stream().filter(p -> p != null && p.stepId() != null).toList();
        }
        if (preconditionStepIds != null && !preconditionStepIds.isEmpty()) {
            return preconditionStepIds.stream().map(id -> new Precondition(id, null)).toList();
        }
        if (preconditionStepId != null && !preconditionStepId.isBlank()) {
            return List.of(new Precondition(preconditionStepId, null));
        }
        return List.of();
    }

    private List<Precondition> foldStepGuardInto(List<Precondition> links) {
        if (preconditionExpression == null || preconditionExpression.isBlank() || links.isEmpty()) {
            return links;
        }
        return links.stream()
                .map(link -> new Precondition(link.stepId(),
                        andGuards(preconditionExpression, link.expression()),
                        // A link that had a guard of its own keeps that guard's meaning: written
                        // without a mode it is something to wait for, and waiting is the
                        // conservative outcome when the two are combined; written onFalse: DISCARD
                        // it is a route not taken, as the step-level guard is, so the two together
                        // still discard. A link that had none takes the step-level meaning, which
                        // has always been "not this way, carry on".
                        link.hasGuard() ? link.onFalse() : GuardMode.DISCARD))
                .toList();
    }

    /**
     * The step guard ANDed onto a link's own. Both sides are parenthesised: an expression written
     * to stand alone can be anything JEXL parses, and {@code a || b} ANDed unbracketed would bind
     * the wrong way round. A link with no guard of its own simply takes the step's, unwrapped, so
     * the overwhelmingly common case evaluates the very expression the author wrote.
     */
    private static String andGuards(String stepGuard, String linkGuard) {
        if (linkGuard == null || linkGuard.isBlank()) {
            return stepGuard;
        }
        return "(" + stepGuard + ") && (" + linkGuard + ")";
    }

    /**
     * The step ids that must have completed before this step can start, without their guards —
     * the shape of the graph rather than its conditions. Used by the topology rules, which are
     * about what connects to what.
     */
    public List<String> preconditionIds() {
        return resolvedPreconditions().stream().map(Precondition::stepId).toList();
    }

    /**
     * Moment a TIMER step is due, derived only from persisted state (the step definition,
     * the start time and the variable snapshot) so it survives restarts. {@code untilVariable}
     * — the name of a process variable holding an ISO 8601 date or date-time — takes
     * precedence over {@code duration} (milliseconds counted from {@code startedAt}).
     *
     * @throws IllegalArgumentException if the timer is misconfigured, the referenced
     *         variable is absent or its value cannot be parsed.
     */
    /**
     * The moment this step needs the engine's attention once started, or null when it needs none:
     * for a TIMER, its due moment; for anything else, its timeout deadline when one is configured.
     * Materialised on the step execution at start so the scheduler can find due work with an
     * indexed range scan instead of evaluating every live step on every tick.
     *
     * @throws IllegalArgumentException for a TIMER that defines neither a duration nor a
     *                                  resolvable date variable — same contract as
     *                                  {@link #timerDueAt(LocalDateTime, List)}.
     */
    public LocalDateTime deadlineAt(LocalDateTime startedAt, List<Variable> variables) {
        return local(dueMoment(startedAt == null ? null : EngineClock.zoned(startedAt), variables));
    }

    /**
     * The same moment as an instant, for a start that is one: durations are elapsed time, also over the night the
     * clocks change (see {@link EngineClock}).
     */
    ZonedDateTime dueMoment(ZonedDateTime startedAt, List<Variable> variables) {
        return StepType.TIMER.equals(type) ? timerDue(startedAt, variables) : timeLimit(startedAt, variables);
    }

    private static LocalDateTime local(ZonedDateTime moment) {
        return moment == null ? null : moment.toLocalDateTime();
    }

    /**
     * Whether this step can time out at all: a {@code timeout}, a {@code deadline}, or both. A TIMER
     * cannot — its moment is when it completes.
     */
    public boolean hasTimeLimit() {
        return !StepType.TIMER.equals(type) && (timeout > 0 || deadline != null);
    }

    /**
     * When a started step times out: the earlier of {@code startedAt + timeout} and its
     * {@code deadline}, or null when it has neither. A deadline that cannot be resolved (its date
     * variable is missing) is left out rather than failing here — the step is told at start, and a
     * {@code timeout} still bounds it.
     */
    public LocalDateTime timeLimitAt(LocalDateTime startedAt, List<Variable> variables) {
        return local(timeLimit(startedAt == null ? null : EngineClock.zoned(startedAt), variables));
    }

    private ZonedDateTime timeLimit(ZonedDateTime startedAt, List<Variable> variables) {
        return timeLimit(startedAt, variables, () -> null);
    }

    /** Rearming keeps an already resolved business moment when its source disappears. */
    ZonedDateTime timeLimit(ZonedDateTime startedAt, List<Variable> variables,
                            java.util.function.Supplier<ZonedDateTime> armed) {
        if (startedAt == null) {
            return null;
        }
        ZonedDateTime byTimeout = timeout > 0 ? startedAt.plus(timeout, ChronoUnit.MILLIS) : null;
        if (byTimeout != null && !Moments.storable(byTimeout.toLocalDateTime())) {
            byTimeout = null;   // thousands of years: no limit, and no database could store it
        }
        ZonedDateTime byDeadline = null;
        if (deadline != null) {
            try {
                byDeadline = onTheEngineClock(deadline.resolveZoned(variables));
            } catch (IllegalArgumentException e) {
                byDeadline = armed.get();
            }
        }
        if (byTimeout == null) {
            return byDeadline;
        }
        if (byDeadline == null) {
            return byTimeout;
        }
        return byDeadline.isBefore(byTimeout) ? byDeadline : byTimeout;
    }

    public LocalDateTime timerDueAt(LocalDateTime startedAt, List<Variable> variables) {
        return local(timerDue(startedAt == null ? null : EngineClock.zoned(startedAt), variables));
    }

    private ZonedDateTime timerDue(ZonedDateTime startedAt, List<Variable> variables) {
        if (until != null) {
            try {
                return onTheEngineClock(until.resolveZoned(variables));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Timer step '" + id + "' cannot resolve its moment ("
                        + until.describe() + "): " + e.getMessage(), e);
            }
        }
        if (untilVariable != null && !untilVariable.isBlank()) {
            var value = variables == null ? null : variables.stream()
                    .filter(variable -> untilVariable.equals(variable.name()))
                    .map(Variable::value)
                    .filter(Objects::nonNull)
                    .findFirst().orElse(null);
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(
                        "Timer step '" + id + "' expects a date in variable '" + untilVariable
                                + "' but the process does not carry it.");
            }
            return parseDateOrDateTime(value.trim());
        }
        if (duration > 0) {
            var due = startedAt.plus(duration, ChronoUnit.MILLIS);
            if (!Moments.storable(due.toLocalDateTime())) {
                throw new IllegalArgumentException("Timer step '" + id + "' would be due in the year " + due.getYear()
                        + ", which cannot be stored.");
            }
            return due;
        }
        throw new IllegalArgumentException(
                "Timer step '" + id + "' defines neither a duration, an untilVariable nor an until.");
    }

    /**
     * An {@code untilVariable}'s value as a moment: read in {@code workflow.time.zone} when it carries
     * no offset — the JVM's zone unless configured, which is what it has always meant.
     */
    private static ZonedDateTime parseDateOrDateTime(String text) {
        return onTheEngineClock(Moments.resolve(text.replace("${", "$${"), null, null, null, java.util.Map.of()));
    }

    /** A resolved moment with the local time the engine stores it as. */
    private static ZonedDateTime onTheEngineClock(Moments.Resolved moment) {
        return moment.zoned().withZoneSameInstant(EngineClock.zone());
    }
}
