package io.mateu.workflow.application.sync;

import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.application.out.InvocationRepository;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.out.UnknownWorkflowDefinitionException;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.application.out.WorkflowTracing;
import io.mateu.workflow.application.usecases.process.create.CreateProcessCommand;
import io.mateu.workflow.application.usecases.process.create.CreateProcessUseCase;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.ProcessReply;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.security.AuthorizationContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Starts a process for a synchronous caller and waits — up to a deadline — for its reply.
 *
 * <p>Idempotent by {@code (definition, idempotency key)}: a retry with the same key lands on the
 * same process, and gets the reply it already gave if it gave one. The invocation record and the
 * process are created in one transaction (see {@link InvocationRepository#createWith}), so there is
 * never one without the other.
 *
 * <p>The process runs exactly as an asynchronously started one does — every transition persisted,
 * the reply recorded on the process. The wait is just a caller watching for that reply; when the
 * deadline passes first, the caller is answered "accepted, look here later" and nothing about the
 * process changes.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SyncInvocationService {

    final WorkflowDefinitionRepository workflowDefinitionRepository;
    final InvocationRepository invocationRepository;
    final ProcessRepository processRepository;
    final CreateProcessUseCase createProcessUseCase;
    final SyncReplyWaiters waiters;
    final WorkflowMetrics workflowMetrics;
    final WorkflowTracing workflowTracing;
    final io.mateu.workflow.application.out.StepExecutionRepository stepExecutionRepository;
    final io.mateu.workflow.application.out.LogMessageRepository logMessageRepository;
    final io.mateu.workflow.application.out.LockService lockService;
    final org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.out.InlineExecution> inlineExecution;

    /**
     * Keys the request fingerprint: with encryption configured it is an HMAC under a key derived from the
     * active key, never a plain digest a card number could be guessed back from (see {@code Fingerprints}).
     */
    private io.mateu.workflow.crypto.VariableEncryption encryption = io.mateu.workflow.crypto.VariableEncryption.DISABLED;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void encryption(io.mateu.workflow.crypto.VariableEncryption encryption) {
        this.encryption = encryption == null ? io.mateu.workflow.crypto.VariableEncryption.DISABLED : encryption;
    }
    final org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.out.ProcessPlacementRepository> placement;
    final org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.services.ProcessTrace> processTrace;
    /** Flow control of starts (startPolicy); optional, so hand-built instances (tests) work without it. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<io.mateu.workflow.application.flowcontrol.FlowControlService> flowControl;

    /** Which shard a business key is on; absent in hand-built instances (tests): the store says. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.services.BusinessKeyPlacement keys;

    @org.springframework.beans.factory.annotation.Value("${workflow.sharding.enabled:false}")
    boolean sharding;

    @org.springframework.beans.factory.annotation.Value("${workflow.sharding.shard-id:}")
    String shardId;

    /** Wait when neither the caller nor the definition says how long. */
    @org.springframework.beans.factory.annotation.Value("${workflow.sync.default-deadline-ms:5000}")
    long defaultDeadlineMs;

    /** The longest any caller may wait, whatever it asks for. */
    @org.springframework.beans.factory.annotation.Value("${workflow.sync.max-deadline-ms:30000}")
    long maxDeadlineMs;

    /** How long an invocation is remembered — and so how long a retry with its key finds it. */
    @org.springframework.beans.factory.annotation.Value("${workflow.sync.retention:PT24H}")
    Duration retention;

    /** What a caller asks for. {@code requestedWait} is null when it did not say. */
    public record StartRequest(String workflowDefinitionId, String idempotencyKey, String businessKey,
                               Map<String, String> variables, Duration requestedWait,
                               AuthorizationContext caller) {
    }

    /** The invocation a request resolved to, whether it created it, and how long to wait for it. */
    public record Started(Invocation invocation, boolean created, Duration timeToWait) {
    }

    /** What a caller is told: the reply if there is one, and where the process stands. */
    public record View(Invocation invocation, ProcessReply reply, ProcessStatus processStatus) {
        public boolean replied() {
            return reply != null;
        }
    }

    public Started start(StartRequest request) {
        var definition = workflowDefinitionRepository.findById(request.workflowDefinitionId())
                .orElseThrow(() -> new UnknownWorkflowDefinitionException(request.workflowDefinitionId()));
        // Before anything is looked up or created: a retry with a known key answers with the first call's reply,
        // so it is a read of that process as much as a start.
        access().authorizeStart(definition, request.caller(), "invoke workflow '" + definition.id() + "'");
        var wait = waitFor(definition, request.requestedWait());
        var hash = encryption.fingerprint(canonicalOf(request));

        // Before asking whether the definition takes new instances: a retry starts none, and its reply is there
        // whatever became of the definition since.
        var existing = invocationRepository.findByKey(definition.id(), request.idempotencyKey());
        if (existing.isPresent()) {
            return retried(existing.get(), request, wait);
        }
        if (!definition.isSyncInvocable()) {
            throw reject(definition.id(), SyncInvocationRejectedException.Reason.NOT_SYNC_INVOCABLE,
                    "Workflow '" + definition.id() + "' cannot be invoked synchronously"
                            + " (it does not declare syncInvocation.enabled).");
        }
        if (!definition.status().accceptsNewInstances()) {
            throw reject(definition.id(), SyncInvocationRejectedException.Reason.NOT_ACCEPTING,
                    "Workflow '" + definition.id() + "' is " + definition.status() + " and accepts no new instances.");
        }

        placeOnThisShardOrRefuse(definition.id(), request);

        var now = EngineClock.now();
        var invocation = new Invocation(UUID.randomUUID().toString(), definition.id(), request.idempotencyKey(),
                hash, UUID.randomUUID().toString(), now.plus(wait), now, now.plus(retention),
                workflowTracing.currentTraceParent());
        // The fast path: reserve a slot to drive the new process on this pod right after it commits.
        // None free (or memory mode, or switched off) → it takes the normal path, nothing else changes.
        var slot = inlineExecution.getIfAvailable(() -> io.mateu.workflow.application.out.InlineExecution.NONE)
                .reserve(invocation.processId());
        try {
            // In the caller's trace, linked to the process's own (anchored) trace — so each can be
            // reached from the other without making the process a child of any one request.
            var anchor = processTrace.getIfAvailable() == null ? null
                    : processTrace.getIfAvailable().anchorFor(invocation.processId());
            workflowTracing.spanLinkedTo("eventconductor.sync.invoke", anchor,
                    Map.of("eventconductor.process.id", invocation.processId(),
                            "eventconductor.workflow.definition.id", definition.id()), () -> {
                invocationRepository.createWith(invocation, () -> {
                    if (slot == null) {
                        create(definition, invocation, request);
                    } else {
                        slot.claimDuring(() -> create(definition, invocation, request));
                    }
                });
                return null;
            });
        } catch (InvocationRepository.DuplicateInvocationException e) {
            if (slot != null) slot.abandon();
            // Somebody else got the key between the lookup and the insert — a concurrent retry. Their
            // invocation is the one; this request joins it.
            var winner = invocationRepository.findByKey(definition.id(), request.idempotencyKey())
                    .orElseThrow(() -> e);
            return retried(winner, request, wait);
        } catch (RuntimeException e) {
            if (slot != null) slot.abandon();
            throw e;
        }
        if (slot != null) {
            slot.start();
        }
        workflowMetrics.syncInvocationStarted(definition.id());
        log.info("Synchronous invocation {} of '{}' started process {} (key '{}')",
                invocation.id(), definition.id(), invocation.processId(), request.idempotencyKey());
        return new Started(invocation, true, wait);
    }

    /** Waits for the invocation's reply, up to {@code wait}. Never fails: at worst it answers "not yet". */
    public CompletableFuture<View> await(Invocation invocation, Duration wait) {
        return waiters.await(invocation.processId(), wait)
                .thenApply(replied -> replied.map(process -> viewOf(invocation, process))
                        .orElseGet(() -> view(invocation)));
    }

    /**
     * The invocation with this id, for a caller who may read its process (the reply is the process's): the
     * definition's namespace and flow authorization, as for the process itself.
     *
     * @throws io.mateu.workflow.security.FlowAuthorizationDeniedException the caller may not read it
     */
    public Optional<Invocation> find(String invocationId, AuthorizationContext caller) {
        var invocation = invocationRepository.findById(invocationId);
        invocation.ifPresent(found -> access().authorize(found.workflowDefinitionId(), caller,
                "read invocation '" + invocationId + "'"));
        return invocation;
    }

    /**
     * The invocation a definition's idempotency key names, for a caller who may read the definition's processes.
     * Judged before the look-up, so a key that exists and one that does not are refused alike.
     *
     * @throws io.mateu.workflow.security.FlowAuthorizationDeniedException the caller may not read it
     */
    public Optional<Invocation> findByKey(String workflowDefinitionId, String idempotencyKey, AuthorizationContext caller) {
        access().authorize(workflowDefinitionId, caller, "read the invocations of workflow '" + workflowDefinitionId + "'");
        return invocationRepository.findByKey(workflowDefinitionId, idempotencyKey);
    }

    /** Who may invoke and read what ({@link io.mateu.workflow.application.services.ProcessAccess}); absent in hand-built instances (tests): everyone. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.services.ProcessAccess access;

    private io.mateu.workflow.application.services.ProcessAccess access() {
        return access != null ? access : io.mateu.workflow.application.services.ProcessAccess.open();
    }

    /** One look at a streamed invocation: what happened since the last look, and where it stands. */
    public record Tick(List<InvocationProgress.Event> events, View view, boolean processFinished) {
    }

    /**
     * Reads the process, its steps and its log once, and returns the progress events not sent yet —
     * the SSE stream's heartbeat. Plain reads of persisted state, so it sees the same thing on any
     * pod, whoever is running the process.
     */
    public Tick tick(Invocation invocation, InvocationProgress progress) {
        var process = processRepository.findById(invocation.processId());
        if (process.isEmpty()) {
            return new Tick(List.of(), new View(invocation, null, null), false);
        }
        var events = progress.next(process.get(),
                stepExecutionRepository.findByProcessId(invocation.processId()),
                logMessageRepository.findByProcessId(invocation.processId()));
        var status = process.get().getStatus();
        boolean finished = status == ProcessStatus.COMPLETED || status == ProcessStatus.CANCELLED
                || status == ProcessStatus.COMPENSATED || status == ProcessStatus.COMPENSATION_FAILED;
        return new Tick(events, viewOf(invocation, process.get()), finished);
    }

    /** The invocation as it stands now. */
    public View view(Invocation invocation) {
        return processRepository.findById(invocation.processId())
                .map(process -> viewOf(invocation, process))
                .orElseGet(() -> new View(invocation, null, null));
    }

    /** The wait a caller gets: what it asked for, else the definition's default, else the engine's — capped. */
    public Duration waitFor(WorkflowDefinition definition, Duration requested) {
        long millis;
        if (requested != null) {
            millis = requested.toMillis();
        } else if (definition != null && definition.syncInvocation() != null
                && definition.syncInvocation().defaultDeadlineMs() > 0) {
            millis = definition.syncInvocation().defaultDeadlineMs();
        } else {
            millis = defaultDeadlineMs;
        }
        return Duration.ofMillis(Math.max(0, Math.min(millis, maxDeadlineMs)));
    }

    /** The capped wait for a caller that is only reading (GET), not starting. */
    public Duration waitFor(Duration requested) {
        return waitFor(null, requested == null ? Duration.ZERO : requested);
    }

    private Started retried(Invocation existing, StartRequest request, Duration wait) {
        // Verified under the key the stored fingerprint names: a key rotation inside the invocation's
        // retention does not turn a genuine retry into a "key reused" refusal.
        if (!encryption.fingerprintMatches(existing.requestHash(), canonicalOf(request))) {
            throw reject(existing.workflowDefinitionId(), SyncInvocationRejectedException.Reason.IDEMPOTENCY_KEY_REUSED,
                    "Idempotency key '" + existing.idempotencyKey() + "' was already used for a different request.");
        }
        log.info("Synchronous invocation {} retried with key '{}'", existing.id(), existing.idempotencyKey());
        return new Started(existing, false, wait);
    }

    /** Creates the process, inside the invocation's transaction; refuses (rolling both back) if it was not. */
    private void create(WorkflowDefinition definition, Invocation invocation, StartRequest request) {
        var variables = request.variables() == null ? List.<Variable>of() : request.variables().entrySet().stream()
                .map(entry -> new Variable(entry.getKey(), entry.getValue()))
                .toList();
        var businessKey = request.businessKey() == null || request.businessKey().isBlank()
                ? null : request.businessKey();
        if (businessKey != null) {
            var holder = processRepository.findByBusinessKey(businessKey);
            // Taken, unless the definition's businessKeyPolicy lets a new run take the key over from it.
            if (holder.isPresent() && (!definition.id().equals(holder.get().getWorkflowDefinitionId())
                    || definition.keyPolicy().decide(holder.get().getStatus(),
                            io.mateu.workflow.application.usecases.process.operate.ProcessOperationRules.rollingBack(holder.get(), stepExecutionRepository.findByProcess(holder.get())))
                    == io.mateu.workflow.domain.aggregates.BusinessKeyPolicy.Decision.KEEP)) {
                throw reject(definition.id(), SyncInvocationRejectedException.Reason.BUSINESS_KEY_TAKEN,
                        "A process with business key '" + businessKey + "' already exists.");
            }
        }
        var flow = flowControl == null ? null : flowControl.getIfAvailable();
        if (definition.startPolicy() != null && flow != null) {
            admitUnderPolicy(flow, definition, invocation, request, businessKey, variables);
            return;
        }
        createNow(definition, invocation, request, businessKey, variables);
    }

    /**
     * The definition's {@code startPolicy} decides (2.33), with nothing held back: a synchronous caller is
     * answered now. Started (a singleton's replacement included) → the invocation goes on; a singleton that
     * skips → {@code SINGLETON_RUNNING}; no room in the throttle's window → {@code THROTTLED}, whatever its
     * {@code onLimit} — the invocation is rolled back with the refusal, so a retry is a new request.
     */
    private void admitUnderPolicy(io.mateu.workflow.application.flowcontrol.FlowControlService flow,
                                  WorkflowDefinition definition, Invocation invocation, StartRequest request,
                                  String businessKey, List<Variable> variables) {
        var values = new java.util.LinkedHashMap<String, String>();
        variables.forEach(v -> values.put(v.name(), v.value()));
        String flowKey;
        try {
            flowKey = io.mateu.workflow.application.flowcontrol.FlowKeys.overVariables(definition.startPolicy(),
                    definition.id(), businessKey, values);
        } catch (io.mateu.workflow.application.flowcontrol.FlowKeys.UnrenderableKeyException e) {
            throw new IllegalArgumentException(e.getMessage());
        }
        var start = new io.mateu.workflow.application.flowcontrol.FlowStart(
                io.mateu.workflow.application.flowcontrol.FlowStart.startScope(definition.id()), flowKey, definition.id(),
                businessKey, values, request.caller(), io.mateu.workflow.application.flowcontrol.FlowStart.START, null,
                definition.startPolicy(), false);
        var decision = flow.admit(start, s -> {
            createNow(definition, invocation, request, businessKey, variables);
            return new io.mateu.workflow.application.flowcontrol.FlowControlService.Started(invocation.processId(), businessKey);
        }, io.mateu.workflow.application.flowcontrol.FlowControlService.Mode.IMMEDIATE_ONLY);
        switch (decision.outcome()) {
            case STARTED, REPLACED -> {
            }
            case SKIPPED -> throw reject(definition.id(), SyncInvocationRejectedException.Reason.SINGLETON_RUNNING,
                    "A start of '" + definition.id() + "'" + (flowKey.isEmpty() ? "" : " for key '" + flowKey + "'")
                            + " is still running (startPolicy singleton: skip).");
            default -> throw reject(definition.id(), SyncInvocationRejectedException.Reason.THROTTLED,
                    "Start of '" + definition.id() + "' " + decision.detail() + "; retry later.");
        }
    }

    private void createNow(WorkflowDefinition definition, Invocation invocation, StartRequest request,
                           String businessKey, List<Variable> variables) {
        boolean tookLock = takeProcessLockOrRefuse(definition, invocation, businessKey, variables);
        try {
            createProcessUseCase.handle(new CreateProcessCommand(invocation.processId(),
                    invocation.workflowDefinitionId(), businessKey, variables, null, request.caller()));
            if (processRepository.findById(invocation.processId()).isEmpty()) {
                // CreateProcessUseCase declines silently (a definition switched off under us, a
                // business key taken by a concurrent start). The caller must hear about it, and the
                // invocation must not survive pointing at nothing.
                throw reject(definition.id(), SyncInvocationRejectedException.Reason.NOT_ACCEPTING,
                        "The process was not created (the definition stopped accepting instances,"
                                + " or its business key was taken concurrently).");
            }
        } catch (RuntimeException e) {
            if (tookLock) {
                // In a database this is rolled back with the transaction anyway; in memory mode it
                // has to be given back by hand.
                lockService.releaseAll(invocation.processId());
            }
            throw e;
        }
    }

    /**
     * {@code onLockBusy: FAIL}: take the definition's process-level lock for the new process now, in
     * the creation's transaction, or refuse the invocation outright — no instance, no place in the
     * queue, so the caller can simply retry. The process's own first step-over re-acquires it
     * reentrantly. With {@code WAIT} (the default) nothing happens here and the instance queues FIFO
     * like any other.
     *
     * @return whether a lock was taken here
     */
    private boolean takeProcessLockOrRefuse(WorkflowDefinition definition, Invocation invocation,
                                            String businessKey, List<Variable> variables) {
        var processLock = definition.processLock();
        if (processLock == null || definition.syncInvocation() == null
                || definition.syncInvocation().onLockBusy() != io.mateu.workflow.domain.aggregates.SyncInvocation.LockBusyPolicy.FAIL) {
            return false;
        }
        var candidate = Process.builder().id(invocation.processId()).businessKey(businessKey)
                .variables(variables).build();
        var key = io.mateu.workflow.domain.services.LockKeyResolver.resolveExpression(processLock.key(), candidate,
                "processLock key '" + processLock.key() + "' for definition " + definition.id());
        if (key == null) {
            return false; // the process itself will run unserialized, as the step-over decides
        }
        if (key.length() > lockService.maxKeyLength()) {
            return false; // the step-over fails the process, with the reason
        }
        var name = processLock.resolvedName(definition.id());
        if (lockService.tryAcquire(name, key, invocation.processId()) == io.mateu.workflow.application.out.LockService.Outcome.BUSY) {
            throw reject(definition.id(), SyncInvocationRejectedException.Reason.LOCK_BUSY,
                    "Another instance holds the lock '" + name + "' on '" + key + "'; retry later.");
        }
        return true;
    }

    /**
     * Sharded: a synchronous invocation is placed on the shard that received it (its database holds
     * the invocation, the process and the reply, and its waiters hold the caller). The idempotency
     * key — and the business key, if any, so message routing finds the process — are claimed for
     * this shard in the fleet's placement store. A retry that lands on another shard finds the key
     * already placed there and is told where ({@code ON_ANOTHER_SHARD}), so a gateway can re-route
     * it; without a placement store (or unsharded) there is nothing to claim.
     */
    private void placeOnThisShardOrRefuse(String definitionId, StartRequest request) {
        var store = placement.getIfAvailable();
        if (!sharding || store == null || shardId == null || shardId.isBlank()) {
            return;
        }
        var owner = store.claim("sync:" + definitionId + ":" + request.idempotencyKey(), shardId);
        if (!shardId.equals(owner)) {
            workflowMetrics.syncInvocationRejected(definitionId, SyncInvocationRejectedException.Reason.ON_ANOTHER_SHARD.name());
            throw new SyncInvocationRejectedException(SyncInvocationRejectedException.Reason.ON_ANOTHER_SHARD,
                    "Invocation key '" + request.idempotencyKey() + "' belongs to shard " + owner + ".", owner);
        }
        var businessKey = request.businessKey();
        if (businessKey != null && !businessKey.isBlank()) {
            var keyOwner = keys == null ? store.claim(businessKey, shardId) : keys.place(definitionId, businessKey, shardId);
            if (!shardId.equals(keyOwner)) {
                workflowMetrics.syncInvocationRejected(definitionId, SyncInvocationRejectedException.Reason.ON_ANOTHER_SHARD.name());
                throw new SyncInvocationRejectedException(SyncInvocationRejectedException.Reason.ON_ANOTHER_SHARD,
                        "Business key '" + businessKey + "' belongs to shard " + keyOwner + ".", keyOwner);
            }
        }
    }

    private SyncInvocationRejectedException reject(String definitionId, SyncInvocationRejectedException.Reason reason,
                                                   String message) {
        workflowMetrics.syncInvocationRejected(definitionId, reason.name());
        return new SyncInvocationRejectedException(reason, message);
    }

    private View viewOf(Invocation invocation, Process process) {
        return new View(invocation, process.getReply(), process.getStatus());
    }

    /**
     * The request's fingerprint: business key and variables, in a canonical order. The idempotency
     * key is not part of it (it is the lookup), and neither is the wait (a retry may be patient
     * differently and is still the same request).
     */
    static String hashOf(StartRequest request) {
        return io.mateu.workflow.crypto.Fingerprints.of(canonicalOf(request), null);
    }

    /** The request in the canonical form its fingerprint is computed over. */
    static String canonicalOf(StartRequest request) {
        var canonical = new StringBuilder();
        canonical.append("bk=").append(request.businessKey() == null ? "" : escaped(request.businessKey())).append('\n');
        new TreeMap<>(request.variables() == null ? Map.<String, String>of() : request.variables())
                .forEach((name, value) -> canonical.append(escaped(name).replace("=", "\\e")).append('=')
                        .append(escaped(value)).append('\n'));
        return canonical.toString();
    }

    /** With no line end in it, so a value cannot read as another variable. A plain one is written as it is. */
    private static String escaped(String text) {
        return text == null ? null : text.replace("\\", "\\\\").replace("\n", "\\n");
    }
}
