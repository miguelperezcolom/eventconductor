package io.mateu.workflow.infra.in.async;

import io.mateu.workflow.infra.in.async.processdomainevent.ProcessDomainEventCommand;
import io.mateu.workflow.infra.in.async.processdomainevent.ProcessDomainEventUseCase;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventCommand;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventUseCase;
import io.mateu.workflow.crypto.UnknownEncryptionKeyException;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.TraceContext;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.listener.BatchListenerFailedException;
import org.springframework.kafka.support.KafkaHeaders;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.messaging.Message;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

@Configuration
@ConditionalOnProperty(name = "workflow.mode", havingValue = "kafka")
@RequiredArgsConstructor
@Slf4j
public class OrchestratorKafkaConsumerConfig {

    final ProcessDomainEventUseCase processDomainEventUseCase;
    final ProcessUpstreamEventUseCase processUpstreamEventUseCase;
    final TransactionTemplate transactionTemplate;
    final io.mateu.workflow.application.out.DeadLetterPublisher deadLetterPublisher;

    /** Absent in hand-built instances (tests). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.application.services.StepTooLargeService stepTooLarge;

    /**
     * How many of a poll batch's per-process groups may commit at once, within one consumer thread.
     *
     * <p>Default 1 keeps the original behaviour exactly: groups run one after another on the consumer
     * thread, so in-pod parallelism equals the number of partitions the pod owns (one consumer thread
     * per partition). That ties throughput to partition count — a busy batch on a single partition
     * carries hundreds of <em>independent</em> processes and still commits them one at a time.
     *
     * <p>Above 1, the independent groups of a batch are handed to a shared bounded pool, so a pod can
     * work more processes at once than it has partitions. The groups are independent by construction —
     * distinct processes, distinct rows, and Kafka only orders <em>within</em> a partition, an order
     * this preserves inside each group — so nothing about ownership or ordering changes. Each group
     * still commits in its own transaction, which means the pool takes a JDBC connection per busy
     * thread, and for a moment a second one where a message is kept for a step that will wait for it: keep this
     * below the connection pool size (see {@code DB_POOL_SIZE}). Raising it
     * past the partition count is the point — that is where it stops being what partitioning already
     * gave.
     */
    @Value("${workflow.consumer.process-parallelism:1}")
    int processParallelism;

    /** Non-null only when {@link #processParallelism} > 1; shared across all consumer threads so the
     * total number of concurrent process transactions in the pod is bounded by the pool, not multiplied
     * by the number of partitions. */
    private ExecutorService processExecutor;

    @PostConstruct
    void startProcessExecutor() {
        if (processParallelism > 1) {
            processExecutor = new ThreadPoolExecutor(
                    processParallelism, processParallelism, 0L, TimeUnit.MILLISECONDS,
                    new LinkedBlockingQueue<>(),
                    runnable -> {
                        var thread = new Thread(runnable, "process-group-worker");
                        thread.setDaemon(true);
                        return thread;
                    });
            log.info("Per-process parallelism enabled: {} concurrent process transactions per pod "
                    + "(the JDBC pool must have more connections than this)", processParallelism);
        }
    }

    @PreDestroy
    void stopProcessExecutor() {
        if (processExecutor != null) {
            processExecutor.shutdown();
        }
    }

    /** Opens the sealed values of an event read from {@code outbox}; those from outside are opened by their use case. */
    io.mateu.workflow.application.services.VariableProtection protection =
            io.mateu.workflow.application.services.VariableProtection.none();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void protection(io.mateu.workflow.application.services.VariableProtection protection) {
        this.protection = protection;
    }

    /** Where an event waits for an encryption key that is missing. Absent without a database, and in hand-built instances. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.infra.out.async.EventsWaitingForTheirKey waiting;

    @Bean
    public Consumer<Message<List<DomainEvent>>> consumeOutbox() {
        return message -> perProcess(withDeliveryIds(message, message.getPayload()), RecordPositions.of(message),
                this::handleOwn, "outbox");
    }

    private void handleOwn(DomainEvent event) {
        processDomainEventUseCase.handle(new ProcessDomainEventCommand(protection.openEvent(event)));
    }

    private void handleFromOutside(DomainEvent event) {
        processUpstreamEventUseCase.handle(new ProcessUpstreamEventCommand(event));
    }

    /**
     * Handles an event that waited for its key as its consumer would have. Throws what makes it wait longer: the key
     * that is still missing ({@link UnknownEncryptionKeyException#behind}), or a retryable failure.
     */
    public void handleAgain(DomainEvent event, String source) {
        processGroup(List.of(event), "outbox".equals(source) ? this::handleOwn : this::handleFromOutside, source);
    }

    /**
     * Takes the whole message, not just the payloads, for one reason: the per-record headers. A
     * service that starts a process from inside its own trace may say so with W3C
     * {@code traceparent}/{@code tracestate}/{@code baggage} record headers instead of the
     * {@code traceContext} field, and those headers are only on the message. See
     * {@link #withRecordTraceContexts}.
     */
    @Bean
    public Consumer<Message<List<DomainEvent>>> consumeUpstream() {
        return message -> perProcess(withDeliveryIds(message, admitted(message, withRecordTraceContexts(message), "upstream")),
                RecordPositions.of(message), this::handleFromOutside, "upstream");
    }

    /**
     * The batch's events, each {@link ProcessCreationRequested} that arrived with W3C trace headers
     * but no {@code traceContext} of its own given one from its record's headers.
     *
     * <p>Folded into the payload here, at the edge, rather than carried beside it: the event may be
     * forwarded before it is handled (to the shard that owns its business key) and a field survives
     * that hop where a header on this record would not. The payload wins when both are there — a
     * producer that set the field meant it, while a header may just be whatever span the producer's
     * relay happened to be running in.
     */
    /** Checks every command's envelope (workflow.security.inbound.*); refused ones are parked, not processed. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    io.mateu.workflow.infra.security.InboundAuthenticity inboundAuthenticity;

    /**
     * The batch's events that pass inbound authenticity, processed as the identity their envelopes establish. A
     * refused event is parked here and left as a null in its place — the list keeps its record positions — and is
     * committed with the batch: it is handled.
     */
    List<DomainEvent> admitted(Message<List<DomainEvent>> message, List<DomainEvent> events, String topic) {
        var check = inboundAuthenticity;
        if (check == null || !check.active()) {
            return events;
        }
        var converted = message.getHeaders().get(KafkaHeaders.BATCH_CONVERTED_HEADERS);
        var perRecord = converted != null ? converted : message.getHeaders().get(KafkaHeaders.NATIVE_HEADERS);
        var envelopes = new ArrayList<String>(events.size());
        for (int i = 0; i < events.size(); i++) {
            envelopes.add(perRecord instanceof List<?> headers && headers.size() == events.size()
                    ? io.mateu.workflow.infra.security.InboundAuthenticity.envelopeOf(headers.get(i)) : null);
        }
        return check.admit(events, envelopes, RecordPositions.of(message).deliveryIds(), topic);
    }

    public static List<DomainEvent> withRecordTraceContexts(Message<List<DomainEvent>> message) {
        var events = message.getPayload();
        // Mapped per record when the binder has a header mapper (the default); the raw Kafka headers
        // when it has none.
        var converted = message.getHeaders().get(KafkaHeaders.BATCH_CONVERTED_HEADERS);
        var perRecord = converted != null ? converted : message.getHeaders().get(KafkaHeaders.NATIVE_HEADERS);
        if (!(perRecord instanceof List<?> headers) || headers.size() != events.size()) {
            return events;
        }
        List<DomainEvent> result = null;
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i) instanceof ProcessCreationRequested creation && creation.traceContext() == null) {
                var context = traceContextOf(headers.get(i));
                if (context != null) {
                    if (result == null) {
                        result = new ArrayList<>(events);
                    }
                    result.set(i, creation.withTraceContext(context));
                }
            }
        }
        return result == null ? events : result;
    }

    /**
     * The batch's events, each {@link io.mateu.workflow.dtos.events.integration.MessageReceived} that came without a
     * delivery id given its record's place: topic, partition and offset, the same for whichever pod is handed the
     * record again, and the record's time, so that a topic created anew does not repeat the ids of the old one.
     */
    static List<DomainEvent> withDeliveryIds(Message<? extends List<?>> message, List<DomainEvent> events) {
        List<DomainEvent> result = null;
        List<String> places = null;
        var times = message.getHeaders().get(KafkaHeaders.RECEIVED_TIMESTAMP) instanceof List<?> t ? t : null;
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i) instanceof io.mateu.workflow.dtos.events.integration.MessageReceived received
                    && received.deliveryId() == null) {
                if (places == null) {
                    places = RecordPositions.of(message).deliveryIds();
                    if (places == null || places.size() != events.size()) {
                        return events;
                    }
                    result = new ArrayList<>(events);
                }
                result.set(i, received.withDeliveryId(places.get(i)
                        + (times != null && times.size() == events.size() ? "/" + times.get(i) : "")));
            }
        }
        return result == null ? events : result;
    }

    @SuppressWarnings("unchecked")
    private static TraceContext traceContextOf(Object recordHeaders) {
        if (recordHeaders instanceof java.util.Map<?, ?> mapped) {
            return TraceContext.fromHeaders((java.util.Map<String, ?>) mapped);
        }
        if (recordHeaders instanceof org.apache.kafka.common.header.Headers raw) {
            return TraceContext.fromHeaders(name -> {
                var header = raw.lastHeader(name);
                return header == null ? null : header.value();
            });
        }
        return null;
    }

    /**
     * The shared cross-shard messages channel. Every shard binds this to the one {@code messages}
     * topic under its own consumer group, so each receives every {@link io.mateu.workflow.dtos.events.integration.MessageReceived}
     * and correlates it against its own WAIT_FOR_MESSAGE steps; the shard that owns the waiter resumes
     * it, the rest match nothing and drop it (fail-closed). Correlation is the same upstream path — only
     * the topic the message arrived on differs. Bound only where {@code messages} is configured (sharded
     * deployments); an unlisted function bean is inert, so single-cluster deployments are unaffected.
     */
    @Bean
    public Consumer<Message<List<DomainEvent>>> consumeMessages() {
        return message -> perProcess(withDeliveryIds(message, admitted(message, message.getPayload(), "messages")), RecordPositions.of(message),
                this::handleFromOutside, "messages");
    }

    /**
     * Commits a poll batch as one transaction per process rather than one per event — a busy
     * batch carries several events for the same process, and collapsing those into a single
     * commit is where the saving is.
     *
     * <p>Per process, and not per batch, on purpose. A batch-wide transaction sounds better and
     * is a trap: one failure inside it — an optimistic conflict, which is exactly what a
     * rebalance produces — marks the whole transaction rollback-only, so every other event that
     * believed it had committed is rolled back with it and redelivered, and the pods least able
     * to cope get the largest batches to redo. Per process the blast radius is one process, which
     * is already the unit of redelivery.
     *
     * <p>Events of a process stay in the order they arrived: Kafka orders them within a
     * partition, and the grouping preserves encounter order. Events with no process of their own
     * each get their own transaction.
     *
     * <p><b>A retryable failure names the record to resume from.</b> It is thrown as a
     * {@link BatchListenerFailedException} pointing at the first record of the earliest group that
     * failed. The container's error handler ({@link KafkaConsumerErrorHandling}) then commits every
     * record before it and redelivers from it, with back-off and without limit — the conflict is
     * retried, not discarded, and the groups that already committed are not redone wholesale. That
     * position is safe because groups run in order of their first record: every record before the
     * failed group's first belongs to a group that has already committed or parked. Records after it
     * that did commit are redone, which the handlers' idempotence makes harmless.
     *
     * <p>An event whose process does not open without a missing key does not hold the partition, nor is it lost: it is stored with
     * what follows it for its process ({@link io.mateu.workflow.infra.out.async.EventsWaitingForTheirKey}), and so
     * is what comes later while it waits. An event that does not open though its process does is parked, and holds nothing.
     *
     * <p>With {@link #processParallelism} above 1 the groups commit concurrently; every group runs
     * before the failure is reported, and the earliest failed group is the one named.
     */
    void perProcess(List<DomainEvent> events, RecordPositions positions, Consumer<DomainEvent> handle,
                    String source) {
        var byProcess = new LinkedHashMap<String, Group>();
        for (int i = 0; i < events.size(); i++) {
            var event = events.get(i);
            if (event == null) {
                continue; // refused by inbound authenticity and parked: handled, its position commits with the batch
            }
            var key = event.partitionKey() == null
                    // No process: give it a group of its own so it neither drags others down nor
                    // is dragged down by them.
                    ? " unkeyed-" + i
                    : event.partitionKey();
            var index = i;
            var group = byProcess.computeIfAbsent(key, k -> new Group(index));
            group.events.add(event);
            group.indexes.add(index);
        }
        markThoseBehindAWaitingOne(byProcess, source);
        if (processExecutor == null) {
            for (var group : byProcess.values()) {
                try {
                    processOrSetAside(group, positions, handle, source);
                } catch (RuntimeException retryable) {
                    throw positions.failedAt(group.firstIndex, retryable, source);
                }
            }
            return;
        }
        processGroupsInParallel(byProcess.values(), positions, handle, source);
    }

    /** One process's slice of a batch, and where in the batch it starts. */
    static final class Group {
        final int firstIndex;
        final List<DomainEvent> events = new ArrayList<>();
        final List<Integer> indexes = new ArrayList<>();
        /** Whether earlier events of the process, from the same topic, wait for their key. */
        boolean behind;

        Group(int firstIndex) {
            this.firstIndex = firstIndex;
        }
    }

    private boolean waitsForKeys() {
        return waiting != null && waiting.active();
    }

    private void markThoseBehindAWaitingOne(Map<String, Group> byProcess, String source) {
        if (!waitsForKeys()) {
            return;
        }
        var keys = byProcess.entrySet().stream().filter(e -> e.getValue().events.getFirst().partitionKey() != null)
                .map(Map.Entry::getKey).toList();
        if (!keys.isEmpty()) {
            waiting.waiting(source, keys).forEach(key -> byProcess.get(key).behind = true);
        }
    }

    private void processOrSetAside(Group group, RecordPositions positions, Consumer<DomainEvent> handle, String source) {
        int from = 0;
        if (!group.behind) {
            try {
                processGroup(group.events, handle, source);
                return;
            } catch (KeyMissingException e) {
                from = e.index;
                io.mateu.workflow.application.services.MissingKeyWarnings.warn(log, "An event from " + source + " of process "
                        + group.events.get(from).partitionKey(), e.missing);
            }
        }
        var rest = new ArrayList<io.mateu.workflow.infra.out.async.EventsWaitingForTheirKey.Arrived>();
        for (int i = from; i < group.events.size(); i++) {
            if (!isDeadlineCheck(group.events.get(i))) {
                rest.add(new io.mateu.workflow.infra.out.async.EventsWaitingForTheirKey.Arrived(group.events.get(i), positions.placeOf(group.indexes.get(i))));
            }
        }
        if (!rest.isEmpty()) {
            keep(source, rest);
        }
    }

    /**
     * What a scan of the engine asks for as long as the step is due. It is not kept: there would be one more with each
     * scan, and once the process opens, the answers that wait for it come before its deadlines.
     */
    private static boolean isDeadlineCheck(DomainEvent event) {
        return event instanceof io.mateu.workflow.dtos.events.integration.TimeoutCheckRequested
                || event instanceof io.mateu.workflow.dtos.events.integration.TimerCheckRequested
                || event instanceof io.mateu.workflow.dtos.events.integration.RetryDueCheckRequested;
    }

    /** Stores what waits. An event the database does not take is parked, as one that cannot be handled. */
    private void keep(String source, List<io.mateu.workflow.infra.out.async.EventsWaitingForTheirKey.Arrived> events) {
        try {
            waiting.add(source, events);
        } catch (RuntimeException e) {
            if (io.mateu.workflow.application.services.EventFailures.isRetryable(e)) {
                throw e;
            }
            if (events.size() == 1) {
                deadLetterPublisher.park(events.getFirst().event(), e, source);
                return;
            }
            events.forEach(arrived -> keep(source, List.of(arrived)));
        }
    }

    /** One event of a slice needs a key that is missing here. Those before it are handled; it and the rest are not. */
    private static final class KeyMissingException extends RuntimeException {
        final int index;
        final UnknownEncryptionKeyException missing;

        KeyMissingException(int index, UnknownEncryptionKeyException missing) {
            super(missing.getMessage(), missing);
            this.index = index;
            this.missing = missing;
        }
    }

    private UnknownEncryptionKeyException missingKey(List<DomainEvent> group, RuntimeException failure) {
        if (!waitsForKeys()) {
            return null;
        }
        if (group.size() == 1) {
            try {
                protection.openEvent(group.getFirst());
            } catch (UnknownEncryptionKeyException itself) {
                return waiting.itsProcessIsClosed(group.getFirst()) ? itself : null;
            } catch (RuntimeException e) {
                return null; // it does not open for another reason, which no key mends
            }
        }
        return UnknownEncryptionKeyException.behind(failure);
    }

    /**
     * Runs one process's slice of the batch in its own transaction. A retryable failure is thrown so
     * the caller can have the record redelivered; anything else is parked and swallowed so a single
     * poison process cannot stall the partition for good. A park the broker refuses is thrown too:
     * the record is then the only copy of those events, and it is redelivered rather than committed.
     */
    private void processGroup(List<DomainEvent> group, Consumer<DomainEvent> handle, String source) {
        try {
            io.mateu.workflow.application.services.TransactionReason.run(transactionTemplate, () ->
                    group.forEach(event -> {
                        log.debug("Processing {}", event);
                        handle.accept(event);
                    }));
        } catch (RuntimeException e) {
            var missing = missingKey(group, e);
            if (missing != null && group.size() == 1) {
                throw new KeyMissingException(0, missing);
            }
            if (missing == null && io.mateu.workflow.application.services.EventFailures.isRetryable(e)) {
                // The environment, not the event: let it out so the record is redelivered rather
                // than committed over work that never happened. Handlers are idempotent, so
                // repeating the slices that did commit is harmless.
                throw e;
            }
            if (group.size() > 1) {
                // One of them is defective, and the transaction they shared took the others down with it.
                // Each goes again on its own, so only the one that fails by itself is parked.
                for (int i = 0; i < group.size(); i++) {
                    try {
                        processGroup(List.of(group.get(i)), handle, source);
                    } catch (KeyMissingException behindIt) {
                        throw new KeyMissingException(i, behindIt.missing);
                    }
                }
                return;
            }
            if (group.getFirst() instanceof io.mateu.workflow.dtos.events.integration.TaskStatusChanged reply
                    && reply.variables() != null && !reply.variables().isEmpty()
                    && io.mateu.workflow.application.services.DatabaseRefusals.statementTooLarge(e)
                    && io.mateu.workflow.application.services.RefusedWorkerReply.endsTheTask(reply)) {
                // Parked, the step would wait for good for an answer that cannot be stored: it fails instead.
                log.error("The answer for task {} cannot be stored; failing it", reply.taskExecutionId(), e);
                io.mateu.workflow.application.services.RefusedWorkerReply.failureOf(reply, io.mateu.workflow.application
                        .usecases.stepexecution.update.UpdateStepExecutionUseCase.TOO_LARGE_TO_STORE).forEach(told -> processGroup(List.of(told), handle, source));
                return;
            }
            var tooLarge = io.mateu.workflow.application.out.StepOverTooLargeException.behind(e);
            if (tooLarge != null && stepTooLarge != null && stepTooLarge.failedAfter(tooLarge)) {
                return; // its process goes on from the step that failed, which says why
            }
            // This slice will fail the same way forever. Park its events where someone can look at
            // them and replay them, and let the rest of the batch through — the alternative is a
            // poison event stalling a partition for good.
            group.forEach(event -> deadLetterPublisher.park(event, e, source));
        }
    }

    /**
     * Submits every group to the shared pool, waits for all of them, and — only after they have all
     * run — reports the earliest group that failed, so the batch resumes from there. Waiting for the
     * whole batch rather than failing fast means every group that can commit does, and only the
     * failed ones (and whatever follows the earliest of them) are redelivered.
     */
    private void processGroupsInParallel(Iterable<Group> groups, RecordPositions positions,
                                         Consumer<DomainEvent> handle, String source) {
        var futures = new LinkedHashMap<Group, Future<?>>();
        for (var group : groups) {
            futures.put(group, processExecutor.submit(() -> processOrSetAside(group, positions, handle, source)));
        }
        Group earliest = null;
        RuntimeException failure = null;
        for (var entry : futures.entrySet()) {
            RuntimeException thrown = null;
            try {
                entry.getValue().get();
            } catch (ExecutionException e) {
                var cause = e.getCause();
                thrown = cause instanceof RuntimeException re ? re : new RuntimeException(cause);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                thrown = new RuntimeException("Interrupted while processing a poll batch", e);
            }
            if (thrown != null && (earliest == null || entry.getKey().firstIndex < earliest.firstIndex)) {
                earliest = entry.getKey();
                failure = thrown;
            }
        }
        if (earliest != null) {
            throw positions.failedAt(earliest.firstIndex, failure, source);
        }
    }

    /**
     * Where each event of a batch came from, so a failure can name its record — read from the
     * per-record {@code kafka_receivedTopic}/{@code kafka_receivedPartitionId}/{@code kafka_offset}
     * header lists, which the binder keeps aligned with the payload even when it drops a record it
     * could not convert.
     *
     * <p>When the lists are missing or do not line up, the failure names the payload index instead;
     * that is right whenever no record was dropped, and if the error handler cannot find it in the
     * batch it redelivers the whole batch — later, with back-off, never discarded.
     */
    record RecordPositions(List<?> topics, List<?> partitions, List<?> offsets, List<?> times, int size) {

        static final RecordPositions NONE = new RecordPositions(null, null, null, null, 0);

        static RecordPositions of(Message<? extends List<?>> message) {
            var headers = message.getHeaders();
            return new RecordPositions(
                    headers.get(KafkaHeaders.RECEIVED_TOPIC) instanceof List<?> t ? t : null,
                    headers.get(KafkaHeaders.RECEIVED_PARTITION) instanceof List<?> p ? p : null,
                    headers.get(KafkaHeaders.OFFSET) instanceof List<?> o ? o : null,
                    headers.get(KafkaHeaders.RECEIVED_TIMESTAMP) instanceof List<?> t ? t : null,
                    message.getPayload().size());
        }

        /** Each record's topic-partition-offset, in batch order; null when the headers do not line up. */
        List<String> deliveryIds() {
            if (topics == null || partitions == null || offsets == null || topics.size() != size
                    || partitions.size() != size || offsets.size() != size) {
                return null;
            }
            var ids = new ArrayList<String>(size);
            for (int i = 0; i < size; i++) ids.add(topics.get(i) + "-" + partitions.get(i) + "@" + offsets.get(i));
            return ids;
        }

        /** The record of one event and its time (a topic created anew repeats offsets); null when it is not known. */
        String placeOf(int index) {
            var places = deliveryIds();
            return places == null || times == null || times.size() != size ? null : places.get(index) + "/" + times.get(index);
        }

        BatchListenerFailedException failedAt(int index, RuntimeException cause, String source) {
            var text = "A retryable failure processing a batch from " + source
                    + "; redelivering from the failed record";
            if (topics != null && partitions != null && offsets != null
                    && topics.size() == size && partitions.size() == size && offsets.size() == size
                    && index < size
                    && partitions.get(index) instanceof Number partition
                    && offsets.get(index) instanceof Number offset) {
                return new BatchListenerFailedException(text, cause, new ConsumerRecord<>(
                        String.valueOf(topics.get(index)), partition.intValue(), offset.longValue(), null, null));
            }
            return new BatchListenerFailedException(text, cause, index);
        }
    }

}
