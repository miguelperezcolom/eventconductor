package io.mateu.workflow.autoconfigure;

import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.TestRunIds;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.ObjectProvider;

import java.time.Duration;

/**
 * Micrometer-backed {@link WorkflowMetrics}. Meters are created lazily per tag
 * combination; the registry caches them, so repeated calls are cheap.
 *
 * <p>The {@link MeterRegistry} is resolved on first use, not when this object is built. The bean is
 * wired early — the engine's outbox relay and process lifecycle depend on it — and asking for the
 * registry then can lose the race and get {@code null} (the composite is not primary yet), which is
 * exactly how the counters and timers silently fell back to no-ops. By the time the first process
 * starts or the relay turns, the registry is there; until it is (or if there is none at all, in an
 * app without Actuator), every method is a no-op.
 */
public class MicrometerWorkflowMetrics implements WorkflowMetrics {

    public static final String PROCESSES_STARTED = "eventconductor.process.started";
    public static final String PROCESSES_COMPLETED = "eventconductor.process.completed";
    public static final String PROCESSES_ERRORED = "eventconductor.process.errored";
    public static final String PROCESSES_CANCELLED = "eventconductor.process.cancelled";
    public static final String PROCESS_DURATION = "eventconductor.process.duration";
    public static final String STEP_EXECUTIONS = "eventconductor.step.executions";
    public static final String STEP_DURATION = "eventconductor.step.duration";
    public static final String STEP_RETRIES = "eventconductor.step.retries";
    public static final String STEP_COMPENSATIONS = "eventconductor.step.compensations";
    public static final String COMPENSATIONS_FAILED = "eventconductor.compensations.failed";
    public static final String CONCURRENT_WRITES_REJECTED = "eventconductor.process.concurrent.writes.rejected";
    public static final String EVENTS_DEAD_LETTERED = "eventconductor.events.dead.lettered";
    public static final String DATABASE_WRITES_REFUSED = "eventconductor.database.writes.refused";
    public static final String EVENTS_REDELIVERED = "eventconductor.events.redelivered";

    public static final String STALLED_STEPS = "eventconductor.steps.stalled";
    public static final String STALLED_PROCESSES = "eventconductor.processes.stalled";
    public static final String OPEN_INCIDENTS = "eventconductor.incidents.open";
    public static final String PROCESSES_RUNNING = "eventconductor.process.running";
    public static final String OUTBOX_PENDING = "eventconductor.outbox.pending";
    public static final String OUTBOX_WAITING_FOR_KEY = "eventconductor.outbox.waiting.for.key";
    public static final String OUTBOX_WAITING_FOR_KEY_AGE = "eventconductor.outbox.waiting.for.key.age";
    /** Event triggers that can fire, by {@code origin} (definition, events_file). */
    public static final String EVENT_TRIGGERS = "eventconductor.events.triggers";

    public static final String OUTBOX_PICKUP_LATENCY = "eventconductor.outbox.pickup.latency";
    public static final String OUTBOX_BATCH_DELIVER = "eventconductor.outbox.batch.deliver";
    public static final String OUTBOX_BATCH_SIZE = "eventconductor.outbox.batch.size";
    public static final String OUTBOX_RELAY_DRAINING = "eventconductor.outbox.relay.draining";
    public static final String OUTBOX_RELAY_WAITING = "eventconductor.outbox.relay.waiting";
    public static final String OUTBOX_RELAY_STALLED = "eventconductor.outbox.relay.stalled";

    public static final String SYNC_INVOCATIONS = "eventconductor.sync.invocations";
    public static final String SYNC_ANSWERS = "eventconductor.sync.answers";
    public static final String SYNC_RESPONSE_LATENCY = "eventconductor.sync.response.latency";
    public static final String SYNC_DEADLINE_EXPIRED = "eventconductor.sync.deadline.expired";
    public static final String SYNC_REJECTED = "eventconductor.sync.rejected";
    public static final String PROCESS_UPDATES = "eventconductor.process.updates";
    /** Model tokens spent by steps, by definition, step type, model and {@code type} (input / output). */
    public static final String AI_TOKENS = "eventconductor.ai.tokens";
    /** What those tokens cost, by definition, model and currency — only usage that could be priced. */
    public static final String AI_COST = "eventconductor.ai.cost";
    public static final String SYNC_WAITING = "eventconductor.sync.waiting";
    public static final String SYNC_WAKEUPS = "eventconductor.sync.wakeups";
    public static final String SYNC_INLINE_STEPS = "eventconductor.sync.inline.steps";
    public static final String SYNC_INLINE_FALLBACKS = "eventconductor.sync.inline.fallbacks";
    public static final String TAG_REASON = "reason";
    public static final String PROCESSES_PURGED = "eventconductor.processes.purged";
    public static final String PROCESS_OPERATIONS = "eventconductor.processes.operations";
    public static final String TAG_OPERATION = "operation";
    public static final String TASK_ESCALATIONS = "eventconductor.tasks.escalations";
    public static final String TAG_ACTION = "action";
    public static final String TAG_STATUS = "status";
    public static final String BATCH_OPERATIONS = "eventconductor.batch.operations";
    public static final String BATCH_OPERATION_ITEMS = "eventconductor.batch.operation.items";
    public static final String TAG_TYPE = "type";

    public static final String TAG_WORKFLOW_DEFINITION_ID = "workflowDefinitionId";
    public static final String TAG_OUTCOME = "outcome";
    public static final String TAG_TRIGGER = "trigger";

    private static final String UNKNOWN = "unknown";

    private final java.util.concurrent.atomic.AtomicLong stalledSteps = new java.util.concurrent.atomic.AtomicLong();
    private volatile boolean stalledGaugeRegistered;
    private final java.util.concurrent.atomic.AtomicLong stalledProcesses = new java.util.concurrent.atomic.AtomicLong();
    private volatile boolean stalledProcessGaugeRegistered;
    private volatile io.micrometer.core.instrument.MultiGauge openIncidents;
    /** Every definition tag ever reported, so one whose incidents were all resolved reads 0 instead of vanishing. */
    private final java.util.Set<String> openIncidentDefinitions = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private final java.util.function.Supplier<MeterRegistry> registrySupplier;
    private volatile MeterRegistry resolvedRegistry;

    /** Eager: the registry is already in hand (tests, and the case where wiring order happens to work). */
    public MicrometerWorkflowMetrics(MeterRegistry registry) {
        this.registrySupplier = () -> registry;
    }

    /** Lazy: the registry is resolved on first use, dodging the bean-creation-order race. */
    public MicrometerWorkflowMetrics(ObjectProvider<MeterRegistry> registryProvider) {
        this.registrySupplier = registryProvider::getIfAvailable;
    }

    /** The registry once it exists, else {@code null}. Resolves each call until one appears, then caches. */
    private MeterRegistry registry() {
        var r = resolvedRegistry;
        if (r == null) {
            r = registrySupplier.get();
            if (r != null) {
                resolvedRegistry = r;
            }
        }
        return r;
    }

    @Override
    public void processStarted(String workflowDefinitionId) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder(PROCESSES_STARTED)
                .description("Workflow processes started")
                .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                .register(registry)
                .increment();
    }

    @Override
    public void processCompleted(String workflowDefinitionId, Duration duration) {
        processFinished(PROCESSES_COMPLETED, "Workflow processes completed", "COMPLETED", workflowDefinitionId, duration);
    }

    @Override
    public void processErrored(String workflowDefinitionId, Duration duration) {
        processFinished(PROCESSES_ERRORED, "Workflow processes finished in error", "ERROR", workflowDefinitionId, duration);
    }

    @Override
    public void processCancelled(String workflowDefinitionId, Duration duration) {
        processFinished(PROCESSES_CANCELLED, "Workflow processes cancelled", "CANCELLED", workflowDefinitionId, duration);
    }

    @Override
    public void stepExecutionFinished(String workflowDefinitionId, StepExecutionStatus outcome, Duration duration) {
        var registry = registry();
        if (registry == null) return;
        var outcomeTag = outcome != null ? outcome.name() : UNKNOWN;
        Counter.builder(STEP_EXECUTIONS)
                .description("Step executions finished, by outcome")
                .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                .tag(TAG_OUTCOME, outcomeTag)
                .register(registry)
                .increment();
        if (duration != null && !duration.isNegative()) {
            Timer.builder(STEP_DURATION)
                    .description("Step execution duration, from dispatch to final status")
                    .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                    .tag(TAG_OUTCOME, outcomeTag)
                    .register(registry)
                    .record(duration);
        }
    }

    @Override
    public void aiUsageRecorded(String workflowDefinitionId, String stepType, String model, Long inputTokens,
                                Long outputTokens, java.math.BigDecimal cost, String currency) {
        var registry = registry();
        if (registry == null) return;
        var modelTag = model == null || model.isBlank() ? UNKNOWN : model;
        var stepTypeTag = stepType == null || stepType.isBlank() ? UNKNOWN : stepType;
        if (inputTokens != null && inputTokens > 0) {
            aiTokens(registry, workflowDefinitionId, stepTypeTag, modelTag, "input").increment(inputTokens);
        }
        if (outputTokens != null && outputTokens > 0) {
            aiTokens(registry, workflowDefinitionId, stepTypeTag, modelTag, "output").increment(outputTokens);
        }
        if (cost != null && cost.signum() > 0) {
            Counter.builder(AI_COST)
                    .description("What the model usage of steps cost, in the currency tagged")
                    .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                    .tag("model", modelTag)
                    .tag("currency", currency == null || currency.isBlank() ? UNKNOWN : currency)
                    .register(registry)
                    .increment(cost.doubleValue());
        }
    }

    private Counter aiTokens(MeterRegistry registry, String workflowDefinitionId, String stepType, String model,
                             String type) {
        return Counter.builder(AI_TOKENS)
                .description("Model tokens spent by steps (LLM_CALL, AGENT and any worker that reports usage)")
                .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                .tag("stepType", stepType)
                .tag("model", model)
                .tag(TAG_TYPE, type)
                .register(registry);
    }

    @Override
    public void retryPerformed(String workflowDefinitionId, RetryTrigger trigger) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder(STEP_RETRIES)
                .description("Step execution retries performed")
                .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                .tag(TAG_TRIGGER, trigger != null ? trigger.name().toLowerCase() : UNKNOWN)
                .register(registry)
                .increment();
    }

    @Override
    public void compensationTriggered(String workflowDefinitionId) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder(STEP_COMPENSATIONS)
                .description("Compensation steps triggered after retries were exhausted")
                .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                .register(registry)
                .increment();
    }

    @Override
    public void compensationFailed(String workflowDefinitionId) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder(COMPENSATIONS_FAILED)
                .description("Saga rollbacks that could not complete: a compensation step itself failed, "
                        + "leaving the process partially rolled back (COMPENSATION_FAILED)")
                .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                .register(registry)
                .increment();
    }

    @Override
    public void concurrentWriteRejected(String processId) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder(CONCURRENT_WRITES_REJECTED)
                .description("Writes rejected by optimistic locking because another writer had the process")
                .register(registry)
                .increment();
    }

    @Override
    public void processesPurged(String workflowDefinitionId, io.mateu.workflow.domain.aggregates.ProcessStatus status,
                                int count) {
        var registry = registry();
        if (registry == null || count <= 0) return;
        Counter.builder(PROCESSES_PURGED)
                .description("Finished processes deleted by the retention purge, with everything that belonged to them")
                .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                .tag(TAG_STATUS, status == null ? UNKNOWN : status.name())
                .register(registry)
                .increment(count);
    }

    @Override
    public void processOperation(String workflowDefinitionId, String operation) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder(PROCESS_OPERATIONS)
                .description("Manual operations an operator performed on live processes")
                .tag(TAG_OPERATION, tagValue(operation))
                .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                .register(registry)
                .increment();
    }

    @Override
    public void batchOperationFinished(String type, String outcome) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder(BATCH_OPERATIONS)
                .description("Batch operations that ended, by type and outcome (completed, failed, cancelled)")
                .tag(TAG_TYPE, tagValue(type))
                .tag(TAG_OUTCOME, tagValue(outcome))
                .register(registry)
                .increment();
    }

    @Override
    public void batchOperationItems(String type, String outcome, long count) {
        var registry = registry();
        if (registry == null || count <= 0) return;
        Counter.builder(BATCH_OPERATION_ITEMS)
                .description("Processes a batch operation acted on, by type and outcome (succeeded, failed, skipped)")
                .tag(TAG_TYPE, tagValue(type))
                .tag(TAG_OUTCOME, tagValue(outcome))
                .register(registry)
                .increment(count);
    }

    @Override
    public void taskEscalated(String workflowDefinitionId, String action) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder(TASK_ESCALATIONS)
                .description("Human task escalations that fired")
                .tag(TAG_ACTION, tagValue(action))
                .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                .register(registry)
                .increment();
    }

    @Override
    public void eventDeadLettered(String source) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder(EVENTS_DEAD_LETTERED)
                .description("Events parked on the dead-letter destination as unprocessable")
                .tag("source", tagValue(source))
                .register(registry)
                .increment();
    }

    @Override
    public void eventRedelivered(String topic, String cause, int attempt) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder(EVENTS_REDELIVERED)
                .description("Kafka records redelivered by the consumer error handler after a retryable failure")
                .tag("topic", tagValue(topic))
                .tag("cause", tagValue(cause))
                .register(registry)
                .increment();
    }

    @Override
    public void databaseWritesRefused(String reason) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder(DATABASE_WRITES_REFUSED)
                .description("Writes the database refused for being read-only or out of space; the work is tried again")
                .tag("reason", tagValue(reason))
                .register(registry)
                .increment();
    }

    @Override
    public void outboxMessageRelayed(Duration ageAtClaim) {
        var registry = registry();
        if (registry == null || ageAtClaim == null || ageAtClaim.isNegative()) {
            return;
        }
        Timer.builder(OUTBOX_PICKUP_LATENCY)
                .description("Time a message waited in the outbox between commit and being claimed by a relay. "
                        + "Expected to be bimodal across pods: rows this pod wrote are signalled, rows written "
                        + "elsewhere wait for the poll")
                .publishPercentileHistogram()
                .register(registry)
                .record(ageAtClaim);
    }

    @Override
    public void outboxBatchDelivered(int messages, Duration inDeliver) {
        var registry = registry();
        if (registry == null) return;
        io.micrometer.core.instrument.DistributionSummary.builder(OUTBOX_BATCH_SIZE)
                .description("Messages claimed in one relay batch")
                .register(registry)
                .record(messages);
        if (inDeliver != null && !inDeliver.isNegative()) {
            Timer.builder(OUTBOX_BATCH_DELIVER)
                    .description("Time spent inside the sends of one relay batch. With synchronous sends this is "
                            + "messages x broker ack latency, paid in series on the single relay thread")
                    .publishPercentileHistogram()
                    .register(registry)
                    .record(inDeliver);
        }
    }

    @Override
    public void outboxRelayCycle(Duration draining, Duration waiting) {
        record(OUTBOX_RELAY_DRAINING, "Time the relay spent draining in one cycle. Its ratio to the waiting "
                + "timer is the relay's duty cycle; near 1 means the single relay thread is the ceiling", draining);
        record(OUTBOX_RELAY_WAITING, "Time the relay spent waiting for work in one cycle, either signalled by "
                + "this pod's own commit or timed out on the poll interval", waiting);
    }

    @Override
    public void outboxRelayStalled() {
        var registry = registry();
        if (registry == null) {
            return;
        }
        Counter.builder(OUTBOX_RELAY_STALLED)
                .description("Relay passes that claimed outbox rows and settled none of them. Anything "
                        + "above zero means committed messages are not reaching the broker")
                .register(registry)
                .increment();
    }

    private void record(String name, String description, Duration duration) {
        var registry = registry();
        if (registry == null || duration == null || duration.isNegative()) {
            return;
        }
        Timer.builder(name).description(description).register(registry).record(duration);
    }

    /**
     * A gauge, not a counter: the question is how many steps are stuck right now, and a counter
     * of observations would answer a question nobody asked. Registered on the first observation
     * rather than at construction, so it lands on the real registry once it exists rather than
     * being lost to a not-yet-resolved one. The registry holds the reference and reads it when
     * scraped, so the scheduler's loop just writes the latest count.
     */
    @Override
    public void stalledStepsObserved(long count) {
        stalledSteps.set(count);
        if (!stalledGaugeRegistered) {
            var registry = registry();
            if (registry != null) {
                io.micrometer.core.instrument.Gauge
                        .builder(STALLED_STEPS, stalledSteps, java.util.concurrent.atomic.AtomicLong::doubleValue)
                        .description("Live step executions with no deadline that nothing will ever time out")
                        .register(registry);
                stalledGaugeRegistered = true;
            }
        }
    }

    /** Same shape as the step gauge above, and deliberately a separate series: see the port. */
    @Override
    public void stalledProcessesObserved(long count) {
        stalledProcesses.set(count);
        if (!stalledProcessGaugeRegistered) {
            var registry = registry();
            if (registry != null) {
                io.micrometer.core.instrument.Gauge
                        .builder(STALLED_PROCESSES, stalledProcesses, java.util.concurrent.atomic.AtomicLong::doubleValue)
                        .description("Running processes with no step left to run and no deadline anywhere")
                        .register(registry);
                stalledProcessGaugeRegistered = true;
            }
        }
    }

    /**
     * One series per definition, rewritten on every observation. Definitions seen before and absent now
     * are written as 0, so a resolved backlog shows as a drop to zero rather than a gap.
     */
    @Override
    public synchronized void openIncidentsObserved(java.util.Map<String, Long> processesByDefinition) {
        var registry = registry();
        if (registry == null) return;
        if (openIncidents == null) {
            openIncidents = io.micrometer.core.instrument.MultiGauge.builder(OPEN_INCIDENTS)
                    .description("Processes stopped on an incident (status ERROR), waiting for an operator")
                    .register(registry);
        }
        // Test runs fold into one series, as on every other meter here.
        var byTag = new java.util.HashMap<String, Long>();
        processesByDefinition.forEach((definition, count) -> byTag.merge(definitionTag(definition), count, Long::sum));
        openIncidentDefinitions.addAll(byTag.keySet());
        var rows = openIncidentDefinitions.stream()
                .map(tag -> io.micrometer.core.instrument.MultiGauge.Row.of(
                        io.micrometer.core.instrument.Tags.of(TAG_WORKFLOW_DEFINITION_ID, tag),
                        byTag.getOrDefault(tag, 0L)))
                .toList();
        openIncidents.register(new java.util.ArrayList<>(rows), true);
    }

    private void processFinished(String counterName, String description, String outcome,
                                 String workflowDefinitionId, Duration duration) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder(counterName)
                .description(description)
                .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                .register(registry)
                .increment();
        if (duration != null && !duration.isNegative()) {
            Timer.builder(PROCESS_DURATION)
                    .description("Workflow process duration, from start to final status")
                    .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                    .tag(TAG_OUTCOME, outcome)
                    .register(registry)
                    .record(duration);
        }
    }

    private static String tagValue(String value) {
        return value != null && !value.isBlank() ? value : UNKNOWN;
    }

    /** Each test run has its own definition id; one shared tag keeps them from opening series per run. */
    private static String definitionTag(String workflowDefinitionId) {
        return TestRunIds.isTestRun(workflowDefinitionId) ? TestRunIds.METRIC_TAG : tagValue(workflowDefinitionId);
    }

    // ── Synchronous invocation ─────────────────────────────────────────────────────────────────

    private volatile java.util.function.IntSupplier syncWaiting;
    private volatile boolean syncWaitingRegistered;

    @Override
    public void syncInvocationStarted(String workflowDefinitionId) {
        var registry = registry();
        if (registry == null) return;
        registerSyncWaiting(registry);
        Counter.builder(SYNC_INVOCATIONS)
                .description("Synchronous invocations that started a process")
                .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                .register(registry)
                .increment();
    }

    @Override
    public void syncInvocationAnswered(String workflowDefinitionId, String outcome, Duration latency) {
        var registry = registry();
        if (registry == null) return;
        registerSyncWaiting(registry);
        var outcomeTag = outcome == null ? UNKNOWN : outcome;
        Counter.builder(SYNC_ANSWERS)
                .description("Synchronous callers answered, by outcome (DEADLINE = answered 202)")
                .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                .tag(TAG_OUTCOME, outcomeTag)
                .register(registry)
                .increment();
        if ("DEADLINE".equals(outcomeTag)) {
            Counter.builder(SYNC_DEADLINE_EXPIRED)
                    .description("Synchronous callers whose deadline passed before the reply (answered 202)")
                    .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                    .register(registry)
                    .increment();
        }
        if (latency != null) {
            Timer.builder(SYNC_RESPONSE_LATENCY)
                    .description("From a synchronous request arriving to its answer being ready")
                    .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                    .tag(TAG_OUTCOME, outcomeTag)
                    .publishPercentileHistogram()
                    .register(registry)
                    .record(latency);
        }
    }

    @Override
    public void flowControlDecision(String workflowDefinitionId, String scope, String outcome) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder("eventconductor.flow.starts")
                .description("Starts that met a startPolicy, by what it decided (started, debounced, throttled,"
                        + " dropped, skipped, replaced, released)")
                .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                .tag("scope", scope == null ? UNKNOWN : scope.startsWith("trigger:") ? "trigger" : "start")
                .tag(TAG_OUTCOME, outcome == null ? UNKNOWN : outcome)
                .register(registry)
                .increment();
    }

    @Override
    public void rateLimited(String topic, String outcome) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder("eventconductor.dispatch.rate_limited")
                .description("Tasks that waited for a permit of their topic's rate limit (deferred) and got one (released)")
                .tag("topic", topic == null ? UNKNOWN : topic)
                .tag(TAG_OUTCOME, outcome == null ? UNKNOWN : outcome)
                .register(registry)
                .increment();
    }

    @Override
    public void processContinuedAsNew(String workflowDefinitionId) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder("eventconductor.process.continued_as_new")
                .description("Runs a CONTINUE_AS_NEW ended, each starting the next run of its chain")
                .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                .register(registry)
                .increment();
    }

    @Override
    public void businessKeyReused(String workflowDefinitionId, String policy) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder("eventconductor.process.business_key_reused")
                .description("Starts that took a business key over from an earlier run (businessKeyPolicy)")
                .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                .tag("policy", policy == null ? UNKNOWN : policy)
                .register(registry)
                .increment();
    }

    @Override
    public void syncInvocationRejected(String workflowDefinitionId, String reason) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder(SYNC_REJECTED)
                .description("Synchronous invocations refused before creating anything, by reason")
                .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                .tag(TAG_REASON, reason == null ? UNKNOWN : reason)
                .register(registry)
                .increment();
    }

    @Override
    public void processUpdateFinished(String workflowDefinitionId, String updateName, String status) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder(PROCESS_UPDATES)
                .description("Process updates by outcome (COMPLETED, REFUSED, NOT_ACCEPTED, FAILED)")
                .tag(TAG_WORKFLOW_DEFINITION_ID, definitionTag(workflowDefinitionId))
                .tag("update", updateName == null ? UNKNOWN : updateName)
                .tag("status", status == null ? UNKNOWN : status)
                .register(registry)
                .increment();
    }

    @Override
    public void syncWaitingGauge(java.util.function.IntSupplier waiting) {
        this.syncWaiting = waiting;
        var registry = registry();
        if (registry != null) {
            registerSyncWaiting(registry);
        }
    }

    /** Registered on first use for the same reason the registry is resolved lazily (see the class doc). */
    private void registerSyncWaiting(MeterRegistry registry) {
        var supplier = syncWaiting;
        if (syncWaitingRegistered || supplier == null) return;
        synchronized (this) {
            if (syncWaitingRegistered) return;
            io.micrometer.core.instrument.Gauge.builder(SYNC_WAITING, supplier, s -> s.getAsInt())
                    .description("Synchronous callers waiting for a reply on this node")
                    .register(registry);
            syncWaitingRegistered = true;
        }
    }

    @Override
    public void syncInlineSteps(int handled) {
        var registry = registry();
        if (registry == null) return;
        io.micrometer.core.instrument.DistributionSummary.builder(SYNC_INLINE_STEPS)
                .description("Outbox messages handled per inline drive (the synchronous fast path)")
                .register(registry)
                .record(handled);
    }

    @Override
    public void syncInlineFallback(String reason) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder(SYNC_INLINE_FALLBACKS)
                .description("Inline drives that stopped early or never started, by reason")
                .tag(TAG_REASON, reason == null ? UNKNOWN : reason)
                .register(registry)
                .increment();
    }

    @Override
    public void syncWakeup(String via) {
        var registry = registry();
        if (registry == null) return;
        Counter.builder(SYNC_WAKEUPS)
                .description("Waiting synchronous callers answered, by how the reply reached them")
                .tag("via", via == null ? UNKNOWN : via)
                .register(registry)
                .increment();
    }
}
