package io.mateu.workflow.integration.polling;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.detached.DetachedTaskHandler;
import io.mateu.workflow.application.detached.DetachedTaskReply;
import io.mateu.workflow.application.detached.DetachedTasks;
import io.mateu.workflow.application.out.DownstreamEventPublisher;
import io.mateu.workflow.application.out.TriggerPauseRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.services.PollTaskRenderer;
import io.mateu.workflow.application.services.InboundEventService;
import io.mateu.workflow.domain.aggregates.EventTrigger;
import io.mateu.workflow.domain.aggregates.InboundEvent;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.domain.aggregates.TriggerPause;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import io.mateu.workflow.infra.in.scheduler.SchedulerPass;
import io.mateu.workflow.time.EngineClock;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Runs the polling triggers: finds the polls that are due, dispatches each to the HTTP worker as a detached
 * {@code http-poll@1} task, and turns its reply into starts — the {@link SchedulerPass} that schedules and the
 * {@link DetachedTaskHandler} ({@value #OWNER}) that receives, in one place because they share the state.
 *
 * <p><b>Scheduling.</b> Every tick, for each trigger with a {@code poll} of a definition that accepts new
 * instances and is not paused ({@code event_trigger_pause}): a run is claimed only when it is due and none is in
 * flight — a conditional write, so on a cluster one node runs it — and its request is rendered (over the last
 * cursor) and dispatched. A run that gets no answer within {@code workflow.poll.reply-timeout} counts as failed.
 *
 * <p><b>Ingest.</b> Each item of the reply whose id this trigger has not seen becomes an {@link InboundEvent}
 * (source {@code poll://<workflow>/<trigger>}, id = the item's id, {@code data} = the item) handed to that
 * trigger only ({@link InboundEventService#receiveForTrigger}): its filter, business key, variables and start
 * policy apply, and its receipts make a redelivered reply start nothing twice. Then the items it used (or its
 * filter left out) are recorded as seen, and the cursor and the next run are stored. On the first successful poll, {@code initial: skip} (the
 * default) records what is there without starting anything.
 *
 * <p><b>What the trigger does not take.</b> A trigger paused (or a workflow disabled) while its poll was on its way
 * takes nothing: neither those items nor the cursor are recorded, and they are read again once it is back. An item
 * the trigger <em>refuses</em> — its template fails, its key is over the engine's limits — is an ERROR receipt and
 * holds nobody back: the others start and the cursor moves on. It is remembered as refused by that trigger as it is
 * ({@link #triggerHash}), so it is not tried again on every poll; once the trigger changes, the poll goes back to the
 * cursor the first refused item was read with ({@link PollState#refused()}), and the items seen keep the rest from
 * starting twice.
 *
 * <p><b>Failures</b> back off exponentially — {@code every} × 1, 2, 4… up to × {@code max-backoff-factor} — and
 * from {@code failure-threshold} consecutive ones the trigger is an incident: Failing on the Events page, an
 * ERROR log line, the {@code eventconductor.poll.incidents} gauge.
 */
public class PollTriggers implements SchedulerPass, DetachedTaskHandler, AutoCloseable {

    /** The owner of the detached tasks this dispatches. */
    public static final String OWNER = "poll";
    /** The type of the events a poll's items become. */
    public static final String EVENT_TYPE = "eventconductor.poll.item";
    /** The destination they are recorded under (the Received events page). */
    public static final String DESTINATION = "poll";

    private static final Logger log = LoggerFactory.getLogger(PollTriggers.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectMapper TRIGGER_JSON = new ObjectMapper().findAndRegisterModules()
            .configure(com.fasterxml.jackson.databind.SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    private final WorkflowDefinitionRepository definitions;
    private final TriggerPauseRepository pauses;
    private final InboundEventService inbound;
    private final DownstreamEventPublisher publisher;
    private final PollStateRepository states;
    private final PollingProperties properties;
    private final ObjectProvider<MeterRegistry> meters;
    private java.util.concurrent.ScheduledExecutorService loop;

    public PollTriggers(WorkflowDefinitionRepository definitions, TriggerPauseRepository pauses, InboundEventService inbound,
                        DownstreamEventPublisher publisher, PollStateRepository states, PollingProperties properties,
                        ObjectProvider<MeterRegistry> meters) {
        this.definitions = definitions;
        this.pauses = pauses;
        this.inbound = inbound;
        this.publisher = publisher;
        this.states = states;
        this.properties = properties;
        this.meters = meters;
    }

    /** Starts the background loop. */
    public void start() {
        if (loop != null) {
            return;
        }
        loop = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(runnable -> {
            var thread = new Thread(runnable, "poll-triggers");
            thread.setDaemon(true);
            return thread;
        });
        var tick = Math.max(100, properties.getTick().toMillis());
        loop.scheduleWithFixedDelay(this::runQuietly, tick, tick, java.util.concurrent.TimeUnit.MILLISECONDS);
        var purge = Duration.ofHours(1).toMillis();
        loop.scheduleWithFixedDelay(this::purgeQuietly, purge, purge, java.util.concurrent.TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
        if (loop != null) {
            loop.shutdownNow();
        }
    }

    private void runQuietly() {
        try {
            runOnce();
        } catch (RuntimeException e) {
            log.warn("Polling triggers: a pass failed; trying again on the next tick", e);
        }
    }

    private void purgeQuietly() {
        try {
            var purged = states.purgeSeenBefore(EngineClock.instant().minus(properties.getSeenRetention()));
            if (purged > 0) {
                log.info("Polling triggers: forgot {} item(s) not seen for {}", purged, properties.getSeenRetention());
            }
        } catch (RuntimeException e) {
            log.warn("Polling triggers: could not forget old items; trying again later", e);
        }
    }

    // ---------------------------------------------------------------------------------------------------------
    // Scheduling
    // ---------------------------------------------------------------------------------------------------------

    /** One pass: dispatches every poll that is due. Returns how many it dispatched. */
    @Override
    public int runOnce() {
        if (!properties.isEnabled()) {
            return 0;
        }
        var now = EngineClock.instant();
        var paused = pauses.findAll().keySet();
        var dispatched = 0;
        for (var target : pollTargets()) {
            var definition = target.definition();
            var trigger = target.trigger();
            if (paused.contains(TriggerPause.keyOf(definition.id(), trigger.id()))) {
                continue;
            }
            states.createIfAbsent(definition.id(), trigger.id(), now);
            var state = states.find(definition.id(), trigger.id()).orElse(null);
            if (state == null) {
                continue;
            }
            if (state.inFlight()) {
                if (state.leaseUntil() != null && state.leaseUntil().isBefore(now)) {
                    failed(state.runId(), state, trigger, "no answer from an HTTP worker within "
                            + properties.getReplyTimeout() + " (workflow.poll.reply-timeout): is a worker serving "
                            + PollTaskRenderer.TASK_ID + " on topic '" + properties.getTopic() + "'?", now);
                }
                continue;
            }
            if (state.nextRunAt().isAfter(now)) {
                continue;
            }
            var runId = UUID.randomUUID().toString();
            if (!states.claim(definition.id(), trigger.id(), runId, now, now.plus(properties.getReplyTimeout()))) {
                continue; // another node has it
            }
            dispatched++;
            var refused = state.refused();
            if (refused != null && !refused.by().equals(triggerHash(definition, trigger))) {
                // The trigger has changed since it refused something: read it again. Not from further back than the
                // items seen are remembered, or what started then would start again.
                var remembered = refused.since().isAfter(now.minus(properties.getSeenRetention()));
                state = state.readAgainFrom(remembered ? refused.cursor() : state.cursor());
                states.readAgainFrom(runId, state.cursor());
                log.info("Poll '{}' of workflow '{}': the trigger has changed since it refused an item: {}", trigger.id(),
                        definition.id(), remembered ? "reading again from there"
                                : "too long ago to read it again (workflow.poll.seen-retention)");
            }
            dispatch(definition, trigger, state, runId, now);
        }
        return dispatched;
    }

    @Override
    public Optional<Instant> nextDueAt() {
        return states.findAll().stream()
                .map(s -> s.inFlight() ? s.leaseUntil() : s.nextRunAt())
                .filter(java.util.Objects::nonNull)
                .min(Instant::compareTo);
    }

    private void dispatch(WorkflowDefinition definition, EventTrigger trigger, PollState state, String runId, Instant now) {
        String rendered;
        try {
            rendered = PollTaskRenderer.render(trigger.poll(), PollTaskRenderer.context(state.cursor(), state.lastRunAt(), now), state.cursor(), Math.max(1, properties.getMaxItems()));
        } catch (RuntimeException e) {
            failed(runId, state, trigger, "the request could not be rendered: " + e.getMessage(), now);
            return;
        }
        log.debug("Poll '{}' of workflow '{}': run {} dispatched", trigger.id(), definition.id(), runId);
        var task = new TaskExecutionRequested(DetachedTasks.id(OWNER, runId), null, definition.id(), trigger.id(),
                PollTaskRenderer.TASK_ID, List.of(new Variable(PollTaskRenderer.VARIABLE, rendered)), 1);
        try {
            publisher.publish(task, properties.getTopic());
        } catch (RuntimeException e) {
            // The broker refused it (kafka), or the embedded worker threw: this run failed, the next is backed off.
            var current = states.findByRun(runId).filter(s -> runId.equals(s.runId())).orElse(null);
            if (current != null) {
                failed(runId, current, trigger, "could not dispatch the poll: " + e, EngineClock.instant());
            }
        }
    }

    private record Target(WorkflowDefinition definition, EventTrigger trigger) {
    }

    private List<Target> pollTargets() {
        var targets = new ArrayList<Target>();
        for (var definition : definitions.findAll()) {
            if (definition.id() == null || !definition.status().accceptsNewInstances()) {
                continue;
            }
            for (var trigger : definition.identifiedTriggers()) {
                if (trigger.polls() && trigger.poll().interval() != null) {
                    targets.add(new Target(definition, trigger));
                }
            }
        }
        return targets;
    }

    /** Makes a trigger due now (run-now). False when it has no state yet (it is due anyway) or is unknown. */
    public boolean runNow(String workflowId, String triggerId) {
        return states.dueNow(workflowId, triggerId, EngineClock.instant());
    }

    /** Every trigger's state, for the REST listing. */
    public List<PollState> states() {
        return states.findAll();
    }

    public Optional<PollState> state(String workflowId, String triggerId) {
        return states.find(workflowId, triggerId);
    }

    /** Whether a state counts as an incident. */
    public boolean failing(PollState state) {
        return state.consecutiveFailures() >= Math.max(1, properties.getFailureThreshold());
    }

    // ---------------------------------------------------------------------------------------------------------
    // Replies
    // ---------------------------------------------------------------------------------------------------------

    @Override
    public String owner() {
        return OWNER;
    }

    @Override
    public void onReply(DetachedTaskReply reply) {
        var runId = reply.key();
        if (reply.status() == StepExecutionStatus.RUNNING) {
            return;
        }
        var state = states.findByRun(runId).filter(s -> runId.equals(s.runId())).orElse(null);
        if (state == null) {
            log.info("Poll run {}: a reply arrived for a run that is no longer in flight (late or duplicate): ignored", runId);
            return;
        }
        var trigger = triggerOf(state);
        var now = EngineClock.instant();
        if (reply.status() == StepExecutionStatus.COMPLETED) {
            ingest(runId, state, trigger.orElse(null), reply.variable("__pollResult"), now);
        } else {
            var reason = reply.reason() != null ? reply.reason()
                    : state.lastError() != null && runId.equals(state.runId()) ? state.lastError()
                    : "the HTTP worker reported " + reply.status();
            failed(runId, state, trigger.orElse(null), reason, now);
        }
    }

    @Override
    public void onLog(String taskExecutionId, io.mateu.workflow.dtos.MessageType type, String message) {
        if (type != null && io.mateu.workflow.dtos.MessageType.isError(type.name()) && message != null) {
            states.recordError(DetachedTasks.keyOf(taskExecutionId), message);
        }
    }

    private Optional<EventTrigger> triggerOf(PollState state) {
        return definitions.findById(state.workflowId())
                .flatMap(d -> d.identifiedTriggers().stream()
                        .filter(t -> t.polls() && t.id().equals(state.triggerId())).findFirst());
    }

    private void ingest(String runId, PollState state, EventTrigger trigger, String resultJson, Instant now) {
        if (trigger == null) {
            // The trigger was removed (or is no longer a poll) while its run was in flight: nothing to start.
            states.finish(runId, ok(state, state.cursor(), 0, 0, now, now.plus(Duration.ofHours(1))));
            return;
        }
        JsonNode result;
        try {
            result = resultJson == null ? null : JSON.readTree(resultJson);
        } catch (java.io.IOException e) {
            result = null;
        }
        if (result == null || !result.path("items").isArray()) {
            failed(runId, state, trigger, "the HTTP worker answered without a poll result (is it serving "
                    + PollTaskRenderer.TASK_ID + "?)", now);
            return;
        }
        var source = "poll://" + state.workflowId() + "/" + state.triggerId();
        var items = new ArrayList<JsonNode>();
        var keys = new ArrayList<String>();
        result.path("items").forEach(item -> {
            items.add(item);
            keys.add(itemKey(item.path("id").asText()));
        });
        var seen = states.seen(state.workflowId(), state.triggerId(), keys);
        var by = definitions.findById(state.workflowId()).map(d -> triggerHash(d, trigger)).orElse("");
        // Under a key of their own, so that they are new again to a trigger that has changed.
        var refusedBefore = state.refused() == null ? java.util.Set.<String>of() : states.seen(state.workflowId(),
                state.triggerId(), keys.stream().map(key -> itemKey(key + "\n" + by)).toList());
        var refused = 0;
        var held = false;
        var skipBacklog = !state.initialized() && !trigger.poll().startsBacklog();
        var started = 0;
        var handled = new ArrayList<String>();
        try {
            for (int i = 0; i < items.size(); i++) {
                var key = keys.get(i);
                if (!skipBacklog && !seen.contains(key)) {
                    var item = items.get(i);
                    var id = item.path("id").asText();
                    var event = new InboundEvent(DESTINATION, id, source, EVENT_TYPE, null, now.toString(), id,
                            "application/json", item.path("data").toString(), Map.of("polltrigger", state.triggerId()));
                    var refusedKey = itemKey(key + "\n" + by);
                    if (refusedBefore.contains(refusedKey)) {
                        handled.add(refusedKey);
                        continue;
                    }
                    var outcome = handOver(state, event);
                    if (outcome == null || outcome.refused()) {
                        refused++;
                        handled.add(refusedKey);
                        continue;
                    }
                    if (outcome.held() && !outcome.taken()) {
                        held = true;
                        break;
                    }
                    started += (int) outcome.started();
                }
                handled.add(key);
            }
        } catch (RuntimeException e) {
            // Handing over failed (the broker is down…): what was handed is recorded; the rest is tried next run,
            // and the receipts keep what already started from starting twice.
            states.markSeen(state.workflowId(), state.triggerId(), handled, now);
            failed(runId, state, trigger, "could not hand item " + handled.size() + " over to the engine: " + e, now);
            return;
        }
        states.markSeen(state.workflowId(), state.triggerId(), handled, now);
        if (held) {
            // Paused (or disabled) while its poll was on its way: the rest is read again, from the same cursor.
            log.info("Poll '{}' of workflow '{}': the trigger takes nothing for now; {} item(s) left for when it does",
                    state.triggerId(), state.workflowId(), items.size() - handled.size());
        }
        var cursor = held || result.path("cursor").isNull() || result.path("cursor").isMissingNode() ? state.cursor()
                : result.path("cursor").asText();
        var next = now.plus(trigger.poll().interval());
        var outcome = ok(state, cursor, result.path("found").asInt(items.size()), started, now, next);
        if (refused > 0) {
            log.warn("Poll '{}' of workflow '{}': the trigger refused {} item(s) (see its ERROR receipts in Received"
                    + " events); they are tried again once the trigger changes", state.triggerId(), state.workflowId(), refused);
            if (state.refused() == null) {
                outcome = outcome.withRefused(new PollState.Refused(state.cursor(), now, by));
            }
        }
        states.finish(runId, outcome);
        count("ok");
        if (skipBacklog) {
            log.info("Poll '{}' of workflow '{}': first run recorded {} existing item(s) as seen without starting them"
                    + " (initial: skip)", state.triggerId(), state.workflowId(), items.size());
        } else if (started > 0) {
            log.info("Poll '{}' of workflow '{}': {} new item(s), {} process(es) started", state.triggerId(),
                    state.workflowId(), items.size() - seen.size(), started);
        }
        if (result.path("truncated").asBoolean(false)) {
            log.warn("Poll '{}' of workflow '{}' found more items than it may hand over at once ({}): the rest come on"
                    + " the next runs if the source still returns them", state.triggerId(), state.workflowId(), items.size());
        }
    }

    private static PollState ok(PollState state, String cursor, int found, int started, Instant now, Instant next) {
        return new PollState(state.workflowId(), state.triggerId(), cursor, true, next, now, PollState.Outcome.OK,
                null, found, started, 0, state.runId(), null, state.lastRunId(), state.refused());
    }

    /** What the trigger did with an item; null when what it starts does not fit where it has to be sent. */
    private InboundEventService.Result handOver(PollState state, InboundEvent event) {
        try {
            return inbound.receiveForTrigger(state.workflowId(), state.triggerId(), event);
        } catch (RuntimeException e) {
            if (!io.mateu.workflow.kafka.PermanentSendFailures.isPermanent(e)) {
                throw e;
            }
            log.warn("Poll '{}' of workflow '{}': item {} cannot be handed over, however often it is tried: {}",
                    state.triggerId(), state.workflowId(), event.id(), e.getMessage());
            return null;
        }
    }

    /**
     * What decides whether an item is accepted: the trigger, and its workflow's version and start policy. The same
     * on every node and after a restart.
     */
    static String triggerHash(WorkflowDefinition definition, EventTrigger trigger) {
        try {
            return itemKey(TRIGGER_JSON.writeValueAsString(java.util.Arrays.asList(trigger, definition.version(),
                    definition.startPolicy())));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private void failed(String runId, PollState state, EventTrigger trigger, String reason, Instant now) {
        var failures = state.consecutiveFailures() + 1;
        var every = trigger == null || trigger.poll().interval() == null ? Duration.ofMinutes(1) : trigger.poll().interval();
        var factor = Math.min(Math.max(1, properties.getMaxBackoffFactor()), 1L << Math.min(20, failures - 1));
        var next = now.plus(every.multipliedBy(factor));
        var outcome = new PollState(state.workflowId(), state.triggerId(), state.cursor(), state.initialized(), next, now,
                PollState.Outcome.FAILED, reason, state.lastFound(), state.lastStarted(), failures, runId, null,
                state.lastRunId(), state.refused());
        if (!states.finish(runId, outcome)) {
            return;
        }
        count("failed");
        var threshold = Math.max(1, properties.getFailureThreshold());
        if (failures == threshold) {
            log.error("INCIDENT: poll '{}' of workflow '{}' has failed {} times in a row; last: {}. Backing off to every {}.",
                    state.triggerId(), state.workflowId(), failures, reason, every.multipliedBy(factor));
        } else {
            log.warn("Poll '{}' of workflow '{}' failed ({} in a row): {}. Next run at {}", state.triggerId(),
                    state.workflowId(), failures, reason, next);
        }
    }

    /** SHA-256 of an item's id: the key it is remembered by. */
    static String itemKey(String itemId) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(itemId.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void count(String outcome) {
        var registry = meters == null ? null : meters.getIfAvailable();
        if (registry != null) {
            registry.counter("eventconductor.poll.runs", "outcome", outcome).increment();
        }
    }
}
