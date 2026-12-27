package io.mateu.workflow.application.flowcontrol;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.application.services.DeferredEvents;
import io.mateu.workflow.application.services.IngressRouter;
import io.mateu.workflow.application.services.VariableProtection;
import io.mateu.workflow.application.usecases.process.cancel.CancelProcessCommand;
import io.mateu.workflow.application.usecases.process.cancel.CancelProcessUseCase;
import io.mateu.workflow.domain.aggregates.BusinessKeyPolicy;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.StartPolicy;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.time.EngineClock;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

/**
 * Per-key flow control of process starts — a {@code startPolicy}'s debounce, throttle and singleton
 * (FLOW-CONTROL-PLAN.md §2). Every door that starts a process under a policy asks {@link #admit}; the
 * {@code FlowControlPass} calls {@link #releaseDue} to start what waited.
 *
 * <p>Order: debounce → singleton → throttle → start. A start released from a wait re-enters at the next
 * stage, so it honours the singleton and the throttle at the moment it actually starts. Every decision for
 * a key is made holding the key ({@link FlowControlStore#withKey}).
 */
@Service
@Slf4j
public class FlowControlService {

    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    /** What a policy decided about one start. */
    public enum Outcome {
        STARTED, DEBOUNCED, THROTTLED, DROPPED, SKIPPED, REPLACED;

        /** Lower case, as metrics and the REST answer say it. */
        public String text() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        /** Whether a process was started now. */
        public boolean started() {
            return this == STARTED || this == REPLACED;
        }
    }

    /**
     * @param processId   the process started (STARTED/REPLACED, when the door knows it) or the running one (SKIPPED)
     * @param businessKey the business key of that process, or of the start that waits
     * @param dueAt       when a waiting start (DEBOUNCED/THROTTLED) is due, or when a DROPPED one could pass
     * @param detail      a sentence for receipts and logs
     */
    public record Decision(Outcome outcome, String processId, String businessKey, LocalDateTime dueAt, String detail) {
    }

    /** What a door's start produced. */
    public record Started(String processId, String businessKey) {
    }

    /** How a door starts a process now. */
    @FunctionalInterface
    public interface Starter {
        Started start(FlowStart start);
    }

    /** A synchronous caller cannot wait for a later start: nothing is debounced or queued for it. */
    public enum Mode { DEFAULT, IMMEDIATE_ONLY }

    /** How long a release pass that has seen a failure may go on. */
    static final Duration FAILING_PASS_BUDGET = Duration.ofSeconds(5);

    private final FlowControlStore store;
    private final ProcessRepository processes;
    private final ObjectProvider<CancelProcessUseCase> cancelProcessUseCase;
    private final ObjectProvider<IngressRouter> ingressRouter;
    private final WorkflowMetrics metrics;

    /**
     * How long a start whose process is not visible yet still counts as running for a singleton: a start
     * routed to the engine's ingress (an event trigger) is created asynchronously, and a second event
     * arriving before it must not start a second one.
     */
    @Value("${workflow.flow-control.creation-grace:PT5M}")
    Duration creationGrace = Duration.ofMinutes(5);

    /**
     * Optional, so the narrower wirings need not have it: with it, a singleton's last process that failed
     * and is still rolling back counts as running (see {@link #runningOf}).
     */
    private io.mateu.workflow.application.out.StepExecutionRepository stepExecutions;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setStepExecutions(io.mateu.workflow.application.out.StepExecutionRepository stepExecutions) {
        this.stepExecutions = stepExecutions;
    }

    /** Optional, as above. */
    private VariableProtection protection = VariableProtection.none();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setProtection(VariableProtection protection) {
        this.protection = protection;
    }

    public FlowControlService(FlowControlStore store, ProcessRepository processes,
                              ObjectProvider<CancelProcessUseCase> cancelProcessUseCase,
                              ObjectProvider<IngressRouter> ingressRouter, WorkflowMetrics metrics) {
        this.store = store;
        this.processes = processes;
        this.cancelProcessUseCase = cancelProcessUseCase;
        this.ingressRouter = ingressRouter;
        this.metrics = metrics;
    }

    /** The id a key's state is kept under: a SHA-256 of its scope and key. */
    public static String keyId(String scope, String flowKey) {
        try {
            var digest = MessageDigest.getInstance("SHA-256")
                    .digest((scope + "\n" + (flowKey == null ? "" : flowKey)).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Decides one start under its policy, starting it now through {@code starter} when it may run. */
    public Decision admit(FlowStart start, Starter starter, Mode mode) {
        // Before anything waits: what no process can be created with is told to whoever asks for it.
        protection.refuseUnreadable(start.variables().entrySet().stream()
                .map(e -> new io.mateu.workflow.domain.aggregates.Variable(e.getKey(), e.getValue())).toList());
        var policy = start.policy();
        var decided = new Decision[1];
        // A store that acts on its events on the saving thread (memory, MongoDB) runs the first steps of the process
        // once the key is free and says that it started: under the key, a worker that took its time held up every
        // other start of it, and a step that failed took the record of the start back with it.
        DeferredEvents.after(() -> decided[0] = store.withKey(keyId(start.scope(), start.flowKey()), start.scope(), start.flowKey(), tx -> {
            var now = EngineClock.now();
            if (policy.debounce() != null && !start.debounced() && mode == Mode.DEFAULT) {
                return debounce(tx, start, now);
            }
            return admitNow(tx, start, starter, now, false, mode == Mode.DEFAULT);
        }));
        var decision = decided[0];
        metrics.flowControlDecision(start.workflowId(), start.scope(), decision.outcome().text());
        log.info("startPolicy of '{}' (key '{}'): {} — {}", start.scope(), start.flowKey(), decision.outcome(),
                decision.detail());
        return decision;
    }

    private Decision debounce(FlowControlStore.KeyTx tx, FlowStart start, LocalDateTime now) {
        var existing = tx.debounce();
        var firstAt = existing.map(FlowControlStore.Pending::enqueuedAt).orElse(now);
        var due = EngineClock.zoned(now).plus(start.policy().debounceDuration());
        var maxWait = start.policy().maxWaitDuration();
        if (maxWait != null && due.isAfter(EngineClock.zoned(firstAt).plus(maxWait))) {
            due = EngineClock.zoned(firstAt).plus(maxWait);
        }
        var dueAt = EngineClock.stored(due);
        var id = tx.state().keyId();
        // Named now, not when it is released: the singleton knows the last start by this name, and a release
        // repeated after a crash is recognised by it.
        start = named(start);
        var pending = new FlowControlStore.Pending(id, id, FlowControlStore.Kind.DEBOUNCE, start.workflowId(),
                write(start), dueAt, firstAt, existing.map(p -> p.absorbed() + 1).orElse(1));
        tx.savePending(pending);
        return new Decision(Outcome.DEBOUNCED, null, start.businessKey(), dueAt,
                "debounced until " + dueAt + " (" + pending.absorbed() + " start(s) folded into one; the last one's data wins)");
    }

    /**
     * Singleton, then throttle, then start.
     *
     * @param fromQueue the start comes from the head of the throttle queue (it is not queued behind itself)
     * @param mayQueue  whether a throttled start may wait (a synchronous caller cannot)
     */
    private Decision admitNow(FlowControlStore.KeyTx tx, FlowStart start, Starter starter, LocalDateTime now,
                              boolean fromQueue, boolean mayQueue) {
        var policy = start.policy();
        var state = tx.state();
        Process running = null;
        var singleton = policy.singletonMode();
        if (singleton != null) {
            var holder = runningOf(state, now);
            if (holder.isPresent()) {
                if (singleton == StartPolicy.Singleton.SKIP) {
                    var p = holder.get();
                    return new Decision(Outcome.SKIPPED, p.processId(), p.businessKey(), null,
                            "skipped: a start of this key is still running ("
                                    + (p.processId() == null ? "business key " + p.businessKey() : "process " + p.processId()) + ")");
                }
                // Replaced, unless it is already ending: a failed run that is rolling back is not cancelled
                // — the cancel would stop its rollback half way — and the new one starts beside it.
                running = holder.get().rollingBack() ? null : holder.get().process();
            }
        }
        var throttle = policy.throttle();
        if (throttle != null) {
            var period = throttle.periodDuration();
            if (state.windowStart() == null || EngineClock.elapsed(state.windowStart(), period, now)) {
                state = state.withWindow(now, 0);
            }
            var windowEnd = EngineClock.plus(state.windowStart(), period);
            boolean full = state.windowCount() >= throttle.limit();
            boolean behindOthers = !fromQueue && !tx.queued().isEmpty();
            if (full || behindOthers) {
                tx.saveState(state);
                if (throttle.drops() || !mayQueue) {
                    return new Decision(Outcome.DROPPED, null, start.businessKey(), windowEnd,
                            "dropped: " + throttle.limit() + " start(s) per " + throttle.period() + " already admitted");
                }
                var queued = named(start);
                tx.savePending(new FlowControlStore.Pending(nextQueueId(tx), state.keyId(),
                        FlowControlStore.Kind.THROTTLE, start.workflowId(), write(queued), windowEnd, now, 1));
                return new Decision(Outcome.THROTTLED, null, queued.businessKey(), windowEnd,
                        "throttled: queued until a window of " + throttle.period() + " has room (at the earliest " + windowEnd + ")");
            }
            state = state.withWindow(state.windowStart(), state.windowCount() + 1);
        }
        if (running != null) {
            log.info("startPolicy of '{}' (key '{}'): replacing running process {}", start.scope(), start.flowKey(),
                    running.getId());
            cancelProcessUseCase.getObject().handle(new CancelProcessCommand(running.getId()));
        }
        var started = starter.start(start);
        tx.saveState(state.withLastStart(started.processId(), started.businessKey(), now));
        return new Decision(running != null ? Outcome.REPLACED : Outcome.STARTED, started.processId(),
                started.businessKey(), null, running != null ? "started; replaced process " + running.getId() : "started");
    }

    /** The start with a business key: its own, or one made for it. */
    private static FlowStart named(FlowStart start) {
        return start.businessKey() == null
                ? start.withBusinessKey(start.workflowId() + "-flow-" + UUID.randomUUID()) : start;
    }

    /**
     * The id of a start joining the key's throttle queue: the key and a sequence number one past the last one
     * queued, so ids order the queue (FIFO) whatever the clocks of the pods that queued them say. Taken under
     * the key's lock, so it never repeats while the queue holds the previous one.
     */
    private static String nextQueueId(FlowControlStore.KeyTx tx) {
        // The ones set aside keep their number: they come back to their place.
        long next = java.util.stream.LongStream.concat(
                tx.queued().stream().mapToLong(queued -> sequenceOf(queued.id())),
                tx.setAside().stream().filter(aside -> aside.kind() == FlowControlStore.Kind.THROTTLE_ASIDE)
                        .mapToLong(aside -> placeOf(aside.id()))).map(sequence -> sequence + 1).max().orElse(0);
        return queueId(tx.state().keyId(), next);
    }

    private static String queueId(String keyId, long sequence) {
        return keyId.substring(0, 40) + "-" + String.format("%019d", sequence);
    }

    /**
     * The id of a queued start set aside: one of its own, because a node of an earlier version does not count it when
     * it numbers the next one, with its place in the queue inside.
     */
    private static String asideId(FlowControlStore.Pending queued) {
        return queued.keyId().substring(0, 20) + ASIDE_PLACE + String.format("%019d", sequenceOf(queued.id())) + "-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
    }

    private static final String ASIDE_PLACE = "-t";

    private static long placeOf(String asideId) {
        return sequenceOf(asideId.substring(0, asideId.lastIndexOf('-')).replace(ASIDE_PLACE, "-"));
    }

    /** The queue id of a start that comes back: its place, or the free one before it if somebody took it, or the last. */
    private static String placeAgain(FlowControlStore.KeyTx tx, FlowControlStore.Pending aside) {
        var taken = tx.queued().stream().map(queued -> sequenceOf(queued.id())).collect(java.util.stream.Collectors.toSet());
        for (long place = placeOf(aside.id()); place >= 0; place--) {
            if (!taken.contains(place)) {
                return queueId(aside.keyId(), place);
            }
        }
        return nextQueueId(tx);
    }

    private static long sequenceOf(String queueId) {
        var dash = queueId.lastIndexOf('-');
        try {
            return Long.parseLong(queueId.substring(dash + 1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** The last start of the key, when it is still running (or not created yet, within the grace). */
    private Optional<Holder> runningOf(FlowControlStore.KeyState state, LocalDateTime now) {
        if (state.lastProcessId() == null && state.lastBusinessKey() == null) {
            return Optional.empty();
        }
        Process process = null;
        if (state.lastProcessId() != null) {
            process = processes.findById(state.lastProcessId()).orElse(null);
        }
        if (process == null && state.lastBusinessKey() != null) {
            process = processes.findByBusinessKey(state.lastBusinessKey()).orElse(null);
        }
        // A run that continued as new goes on in the next one: that is the one still running.
        for (var hops = 0; process != null && process.getContinuedAsProcessId() != null && hops < 10_000; hops++) {
            var next = processes.findById(process.getContinuedAsProcessId()).orElse(null);
            if (next == null) break;
            process = next;
        }
        if (process != null) {
            // Failed and still undoing its work: not ended yet, so a `skip` singleton does not start the
            // next run beside the compensations of this one.
            boolean rollingBack = stepExecutions != null && io.mateu.workflow.application.usecases.process.operate
                    .ProcessOperationRules.rollingBack(process, stepExecutions.findByProcess(process));
            return BusinessKeyPolicy.ended(process.getStatus(), rollingBack) ? Optional.empty()
                    : Optional.of(new Holder(process.getId(), process.getBusinessKey(), process, rollingBack));
        }
        // Not visible yet: routed for creation and not created (or refused). Running, for a while.
        var startedAt = state.lastStartedAt();
        return startedAt != null && !EngineClock.elapsed(startedAt, creationGrace, now)
                ? Optional.of(new Holder(state.lastProcessId(), state.lastBusinessKey(), null, false)) : Optional.empty();
    }

    private record Holder(String processId, String businessKey, Process process, boolean rollingBack) {
    }

    // ── releasing ────────────────────────────────────────────────────────────────────────────────

    /**
     * Starts what is due: debounces whose quiet period ended, queued starts whose window has room.
     *
     * <p>A key that cannot be released stays waiting ({@link FlowControlStore#withKey} undoes it) and does not
     * hold the others back: {@code dueKeys} answers oldest first, so a key failing every time would otherwise
     * stop every release for good. Sends block on the broker's answer, so a pass that has seen a failure stops
     * once it has run for {@link #FAILING_PASS_BUDGET}: during an outage every key would wait out its timeout.
     */
    public int releaseDue() {
        var released = new int[1];
        var startedAt = System.nanoTime();
        var failed = false;
        for (var keyId : store.dueKeys(EngineClock.now(), 500)) {
            if (failed && System.nanoTime() - startedAt > FAILING_PASS_BUDGET.toNanos()) {
                log.warn("Stopping this release pass early: starts are failing to go out; the rest stay waiting");
                break;
            }
            int before = released[0];
            try {
                releaseKey(keyId, released);
            } catch (RuntimeException e) {
                failed = true;
                if (released[0] > before) {
                    log.warn("A start released from flow-control key {} was started, and its first steps failed", keyId, e);
                    continue;
                }
                log.warn("Could not release the waiting start(s) of flow-control key {}; they stay waiting", keyId, e);
            }
        }
        return released[0];
    }

    /**
     * Releases what is due of a key. A start that is refused, now and every time (its workflow is gone, its caller may
     * no longer start it), does not keep its place: it is set aside like one that cannot be read, and the rest go.
     *
     * <p>Each refusal undoes the release and begins it again, on the one thread that releases every key: after
     * {@link #REFUSALS_PER_PASS} the rest of this key wait for the next pass, and the other keys have their turn.
     */
    private void releaseKey(String keyId, int[] released) {
        for (int refusals = 0; refusals < REFUSALS_PER_PASS; refusals++) {
            try {
                DeferredEvents.after(() -> released[0] += store.withKey(keyId, null, null, tx -> release(tx, EngineClock.now())));
                return;
            } catch (RefusedStart refused) {
                // The release was undone with it. Each time round one more is out of the way, for minutes.
                boolean outOfTheWay = store.withKey(keyId, null, null, tx -> {
                    var start = java.util.stream.Stream.of(tx.debounce().stream(), tx.queued().stream(), tx.setAside().stream())
                            .flatMap(waiting -> waiting).filter(waiting -> waiting.id().equals(refused.pendingId)).findFirst();
                    start.ifPresent(waiting -> setAside(tx, waiting, EngineClock.now(), "is refused", "refused", refused.getCause()));
                    return start.isPresent();
                });
                if (!outOfTheWay) {
                    return; // another node dealt with it in between
                }
            }
        }
    }

    private static final int REFUSALS_PER_PASS = 20;

    /** How many of a key's starts set aside go back to its queue at once: each time the release begins, they do. */
    private static final int BACK_AT_ONCE = 20;

    /** A waiting start that no later try will create as things are. */
    private static final class RefusedStart extends RuntimeException {
        final String pendingId;

        RefusedStart(String pendingId, RuntimeException why) {
            super(why.getMessage(), why);
            this.pendingId = pendingId;
        }
    }

    /** {@link #admitNow} for a waiting start, telling a refusal for good from a failure to try again. */
    private Decision admitWaiting(FlowControlStore.KeyTx tx, FlowStart start, FlowControlStore.Pending waiting, String storedAs,
                                  LocalDateTime now, boolean fromQueue) {
        try {
            return admitNow(tx, start, routeThenForget(tx, waiting.id()), now, fromQueue, true);
        } catch (RuntimeException e) {
            if (io.mateu.workflow.application.services.EventFailures.isRetryable(e)
                    || io.mateu.workflow.application.services.EventFailures.lostARace(e)) {
                throw e;
            }
            throw new RefusedStart(storedAs, e);
        }
    }

    /** The earliest moment something waiting falls due. */
    public Optional<LocalDateTime> nextDueAt() {
        return store.nextDueAt();
    }

    private int release(FlowControlStore.KeyTx tx, LocalDateTime now) {
        int released = 0;
        var storedAs = new java.util.HashMap<String, String>();
        int back = 0;
        for (var aside : tx.setAside().stream().sorted(java.util.Comparator.comparing(FlowControlStore.Pending::enqueuedAt)).toList()) {
            boolean queues = aside.kind() == FlowControlStore.Kind.THROTTLE_ASIDE;
            if (aside.dueAt().isAfter(now) || (queues && back == BACK_AT_ONCE) || !readable(tx, aside, now)) {
                continue;
            }
            if (queues) {
                back++;
                var id = placeAgain(tx, aside);
                storedAs.put(id, aside.id());
                tx.savePending(new FlowControlStore.Pending(id, aside.keyId(), FlowControlStore.Kind.THROTTLE,
                        aside.workflowId(), aside.requestJson(), aside.dueAt(), aside.enqueuedAt(), aside.absorbed()));
                tx.deletePending(aside.id());
            } else {
                releaseDebounced(tx, aside, now);
                released++;
            }
        }
        var debounce = tx.debounce();
        if (debounce.isPresent() && !debounce.get().dueAt().isAfter(now) && readable(tx, debounce.get(), now)) {
            releaseDebounced(tx, debounce.get(), now);
            released++;
        }
        for (var queued : tx.queued()) {
            if (!readable(tx, queued, now)) {
                continue;
            }
            var start = read(queued.requestJson());
            var throttle = start.policy().throttle();
            var state = tx.state();
            if (throttle != null && state.windowStart() != null
                    && !EngineClock.elapsed(state.windowStart(), throttle.periodDuration(), now)
                    && state.windowCount() >= throttle.limit()) {
                // No room yet: everything behind it is due when this window closes.
                var windowEnd = EngineClock.plus(state.windowStart(), throttle.periodDuration());
                tx.queued().forEach(waiting -> tx.savePending(waiting.withDueAt(windowEnd)));
                break;
            }
            var decision = admitWaiting(tx, start, queued, storedAs.getOrDefault(queued.id(), queued.id()), now, true);
            tx.deletePending(queued.id());
            record(start, decision, 1);
            released++;
        }
        return released;
    }

    private void releaseDebounced(FlowControlStore.KeyTx tx, FlowControlStore.Pending debounced, LocalDateTime now) {
        var start = read(debounced.requestJson()).asDebounced()
                .withFoldedStarts(debounced.absorbed(), debounced.enqueuedAt());
        var decision = admitWaiting(tx, start, debounced, debounced.id(), now, false);
        tx.deletePending(debounced.id());
        record(start, decision, debounced.absorbed());
    }

    private void record(FlowStart start, Decision decision, int absorbed) {
        metrics.flowControlDecision(start.workflowId(), start.scope(), "released");
        metrics.flowControlDecision(start.workflowId(), start.scope(), decision.outcome().text());
        log.info("startPolicy of '{}' (key '{}'): a waiting start ({} folded) was released — {}", start.scope(),
                start.flowKey(), absorbed, decision.detail());
    }

    /**
     * Routes a waiting start and only then stops it waiting. A store with no transaction over the key (MongoDB)
     * loses nothing to a crash in between: the start is still waiting, and is released again under the same
     * business key, which creates its process once. It is forgotten before the key's state says it started, so
     * that the repeated release does not take itself for the run that is still going on.
     */
    private Starter routeThenForget(FlowControlStore.KeyTx tx, String pendingId) {
        return start -> {
            var started = route(start);
            tx.deletePending(pendingId);
            return started;
        };
    }

    /** A released start goes through the ingress, as cron and the triggers start processes. */
    private Started route(FlowStart start) {
        var variables = asList(start.variables());
        ingressRouter.getObject().route(new ProcessCreationRequested(start.workflowId(), start.businessKey(), variables,
                null, start.caller()));
        return new Started(null, start.businessKey());
    }

    /** A start as it is stored while it waits. */
    private String write(FlowStart start) {
        try {
            var names = protection.policies().ofDefinitionId(start.workflowId());
            return JSON.writeValueAsString(start.withVariables(asMap(protection.sealDtos(asList(start.variables()), names))));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Could not write a waiting start", e);
        }
    }

    /**
     * Whether a waiting start can be read back. One that cannot is set aside, out of the queue and out of the
     * debounce: it is tried again every {@link #UNREADABLE_RETRY}, and goes when it can be read.
     */
    private boolean readable(FlowControlStore.KeyTx tx, FlowControlStore.Pending waiting, LocalDateTime now) {
        try {
            read(waiting.requestJson());
            return true;
        } catch (RuntimeException e) {
            setAside(tx, waiting, now, "cannot be read", "unreadable", e);
            return false;
        }
    }

    private void setAside(FlowControlStore.KeyTx tx, FlowControlStore.Pending waiting, LocalDateTime now, String what,
                          String outcome, Throwable why) {
        var state = tx.state();
        var dueAt = EngineClock.plus(now, UNREADABLE_RETRY);
        var id = switch (waiting.kind()) {
            case THROTTLE -> asideId(waiting);
            // The key's own id is for the starts that come now.
            case DEBOUNCE -> waiting.keyId().substring(0, 40) + "-d" + UUID.randomUUID().toString().replace("-", "").substring(0, 20);
            default -> waiting.id();
        };
        if (waiting.kind().aside()) {
            tx.savePending(waiting.withDueAt(dueAt));
        } else {
            tx.savePending(new FlowControlStore.Pending(id, waiting.keyId(), waiting.kind() == FlowControlStore.Kind.THROTTLE
                    ? FlowControlStore.Kind.THROTTLE_ASIDE : FlowControlStore.Kind.DEBOUNCE_ASIDE, waiting.workflowId(),
                    waiting.requestJson(), dueAt, waiting.enqueuedAt(), waiting.absorbed()));
            tx.deletePending(waiting.id());
        }
        log.error("A start of workflow '{}' (startPolicy of '{}', key '{}'), waiting since {}, {}. It is set aside as {} and"
                        + " tried again every {}; the other starts of the key go on",
                waiting.workflowId(), state.scope(), state.flowKey(), waiting.enqueuedAt(), what, id, UNREADABLE_RETRY, why);
        metrics.flowControlDecision(waiting.workflowId(), state.scope(), outcome);
    }

    private static final java.time.Duration UNREADABLE_RETRY = java.time.Duration.ofMinutes(5);

    /** A waiting start, as it was before {@link #write}. */
    private FlowStart read(String json) {
        try {
            var start = JSON.readValue(json, FlowStart.class);
            var opened = protection.openDtos(asList(start.variables()));
            protection.refuseUnreadable(opened.stream()
                    .map(v -> new io.mateu.workflow.domain.aggregates.Variable(v.name(), v.value())).toList());
            return start.withVariables(asMap(opened));
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Unreadable waiting start", e);
        }
    }

    private static java.util.List<Variable> asList(java.util.Map<String, String> variables) {
        return variables.entrySet().stream().map(e -> new Variable(e.getKey(), e.getValue())).toList();
    }

    private static java.util.Map<String, String> asMap(java.util.List<Variable> variables) {
        var map = new java.util.LinkedHashMap<String, String>();
        variables.forEach(v -> map.put(v.name(), v.value()));
        return map;
    }
}
