package io.mateu.workflow.infra.out.mongo;

import io.mateu.core.infra.JsonSerializer;
import io.mateu.workflow.application.services.DeferredEvents;
import io.mateu.workflow.application.services.EventFailures;
import io.mateu.workflow.application.services.VariableProtection;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.events.domain.OperationLeftUnfinished;
import io.mateu.workflow.infra.in.async.processdomainevent.ProcessDomainEventCommand;
import io.mateu.workflow.infra.in.async.processdomainevent.ProcessDomainEventUseCase;
import io.mateu.workflow.time.EngineClock;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The domain events of the Mongo stores: delivered on this thread, as the memory stores deliver them, and
 * written down first, so a crash between a save and its consequences does not lose them.
 *
 * <p>Every event a save raises is inserted here as {@code Pending}, claimed for a grace period by this very
 * delivery, and then handed to the engine through {@link DeferredEvents} exactly as memory mode does — so a
 * step-over's writes all land before any of their consequences run, and a test or a caller sees the same
 * synchronous progress. Delivered, the row is deleted. A delivery that never happened (the JVM died) or that
 * failed retryably leaves its row Pending; once the grace period is over the {@link MongoOutboxRelay} of any
 * node claims it and delivers it again — at least once, which is the engine's contract with its handlers. A
 * failure that can never succeed parks the row as {@code Error}, the embedded dead letter of JPA mode too.
 */
@Component
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
@Slf4j
public class MongoOutbox {

    static final String COLLECTION = "ec_outbox";
    static final String PENDING = "Pending";
    static final String ERROR = "Error";

    final MongoTemplate mongo;

    @Lazy
    @Autowired
    ProcessDomainEventUseCase processDomainEventUseCase;

    VariableProtection protection = VariableProtection.none();

    /** How long an inline delivery owns its row before a relay may deliver it again. */
    @Value("${workflow.mongo.outbox.inline-grace-ms:60000}")
    long inlineGraceMs = 60_000;

    public MongoOutbox(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @Autowired(required = false)
    void protection(VariableProtection protection) {
        this.protection = protection;
    }

    /**
     * The field of a process or step document where its save leaves the events it raised, in the same
     * single-document write as the state they announce. Mongo here is no replica set, so there is no transaction
     * around a save and its outbox rows: a database that went away between the two left the state written and its
     * events lost — a step stored as failed whose failure nobody ever handled. Staged, they survive; {@link #release}
     * moves them to {@code ec_outbox} at once, and {@link #rescueStaged} later when that move did not happen.
     */
    static final String STAGED = "outboxStaged";

    /** The collections whose documents stage events. */
    static final List<String> STAGING_COLLECTIONS = List.of(MongoProcessRepository.COLLECTION,
            MongoStepExecutionRepository.COLLECTION);

    /** The rows for {@code events}, to stage on the saved document. */
    List<Document> stage(List<DomainEvent> events, io.mateu.workflow.crypto.SensitiveNames sensitive) {
        var rows = new java.util.ArrayList<Document>(events.size());
        for (var event : events) {
            rows.add(new Document("_id", event instanceof OperationLeftUnfinished operation ? operation.operationId()
                    : UUID.randomUUID().toString())
                    .append("type", event.getClass().getName())
                    .append("payload", protection.sealPayload(JsonSerializer.toJson(event), sensitive))
                    .append("createdAt", MongoDocuments.bson(EngineClock.now())));
        }
        return rows;
    }

    /**
     * Writes {@code document} over the stored one, as a replace would, adding {@code staged} to the events it still
     * stages: one single-document write, so the state and its events land together or not at all. Events an earlier
     * save staged and could not move yet are kept, which a plain replace would have wiped.
     */
    void write(String collection, Document document, List<Document> staged) {
        Object stagedValue = staged.isEmpty()
                ? "$" + STAGED // whatever is there; absent stays absent
                : new Document("$concatArrays", List.of(new Document("$ifNull", List.of("$" + STAGED, List.of())),
                        new Document("$literal", staged)));
        var replacement = new Document("$mergeObjects", List.of(new Document("$literal", document),
                new Document(STAGED, stagedValue)));
        mongo.execute(collection, documents -> documents.updateOne(new Document("_id", document.get("_id")),
                List.of(new Document("$replaceWith", replacement)),
                new com.mongodb.client.model.UpdateOptions().upsert(true)));
    }

    /**
     * Moves what {@link #write} staged on document {@code ownerId} to {@code ec_outbox}, then delivers {@code events}
     * on this thread as {@link #raise} does. A failure leaves the events staged, for {@link #rescueStaged}.
     */
    void release(String collection, String ownerId, List<Document> staged, List<DomainEvent> events) {
        if (staged.isEmpty()) {
            return;
        }
        var now = EngineClock.now();
        // An unfinished operation's stays staged: the operation takes it back when it ends, or it is rescued.
        var toDeliver = new java.util.LinkedHashMap<Document, DomainEvent>();
        for (int i = 0; i < staged.size(); i++) {
            if (!(events.get(i) instanceof OperationLeftUnfinished)) {
                toDeliver.put(staged.get(i), events.get(i));
            }
        }
        if (toDeliver.isEmpty()) {
            return;
        }
        for (var row : toDeliver.keySet()) {
            insertRow(row, now.plusNanos(inlineGraceMs * 1_000_000));
        }
        unstage(collection, ownerId, List.copyOf(toDeliver.keySet()));
        toDeliver.forEach((row, event) -> {
            var id = row.getString("_id");
            DeferredEvents.raise(event, e -> deliver(id, e));
        });
    }

    /**
     * Moves to {@code ec_outbox} the events that documents have been staging longer than the inline grace — a save
     * whose move failed (the database went away right after the write) or whose JVM died — for the relay to deliver.
     * How many were moved.
     */
    int rescueStaged(int limit) {
        int moved = 0;
        var cutoff = (java.util.Date) MongoDocuments.bson(EngineClock.now().minusNanos(inlineGraceMs * 1_000_000));
        for (var collection : STAGING_COLLECTIONS) {
            var query = Query.query(Criteria.where(STAGED + ".createdAt").lte(cutoff)).limit(limit);
            query.fields().include("_id").include(STAGED);
            for (var owner : mongo.find(query, Document.class, collection)) {
                // Only the rows past the grace: a younger one belongs to a save still moving and delivering it.
                var rows = owner.getList(STAGED, Document.class).stream()
                        .filter(row -> !(row.get("createdAt") instanceof java.util.Date at) || !at.after(cutoff))
                        .toList();
                if (rows.isEmpty()) {
                    continue;
                }
                for (var row : rows) {
                    insertRow(row, EngineClock.now());
                }
                unstage(collection, owner.getString("_id"), rows);
                moved += rows.size();
            }
        }
        return moved;
    }

    private void insertRow(Document staged, java.time.LocalDateTime claimUntil) {
        try {
            mongo.insert(new Document("_id", staged.getString("_id"))
                    .append("type", staged.getString("type"))
                    .append("payload", staged.getString("payload"))
                    .append("status", PENDING)
                    .append("createdAt", staged.get("createdAt"))
                    .append("claimUntil", MongoDocuments.bson(claimUntil)), COLLECTION);
        } catch (org.springframework.dao.DuplicateKeyException alreadyMoved) {
            // An earlier move inserted it and could not unstage it: it is in the outbox already.
        }
    }

    void unstage(String collection, String ownerId, List<Document> rows) {
        var ids = rows.stream().map(row -> row.getString("_id")).toList();
        mongo.execute(collection, documents -> documents.updateOne(new Document("_id", ownerId),
                new Document("$pull", new Document(STAGED, new Document("_id", new Document("$in", ids))))));
    }

    /** Records {@code events}, then delivers them on this thread (after the enclosing batch, if one is open). */
    public void raise(List<DomainEvent> events, io.mateu.workflow.crypto.SensitiveNames sensitive) {
        for (var event : events) {
            var id = UUID.randomUUID().toString();
            var now = EngineClock.now();
            mongo.insert(new Document("_id", id)
                    .append("type", event.getClass().getName())
                    .append("payload", protection.sealPayload(JsonSerializer.toJson(event), sensitive))
                    .append("status", PENDING)
                    .append("createdAt", MongoDocuments.bson(now))
                    .append("claimUntil", MongoDocuments.bson(now.plusNanos(inlineGraceMs * 1_000_000))), COLLECTION);
            DeferredEvents.raise(event, e -> deliver(id, e));
        }
    }

    private void deliver(String id, DomainEvent event) {
        try {
            processDomainEventUseCase.handle(new ProcessDomainEventCommand(event));
        } catch (RuntimeException e) {
            if (!EventFailures.isRetryable(e)) {
                park(id);
            }
            throw e;
        }
        mongo.remove(MongoDocuments.byId(id), COLLECTION);
    }

    /** Claims the oldest row whose owner's time is up, for {@code leaseMs}; empty when there is none. */
    Optional<Document> claimNext(long leaseMs) {
        var now = EngineClock.now();
        var query = Query.query(Criteria.where("status").is(PENDING).and("claimUntil").lte(MongoDocuments.bson(now)))
                .with(Sort.by("createdAt"));
        var update = Update.update("claimUntil", MongoDocuments.bson(now.plusNanos(leaseMs * 1_000_000)));
        return Optional.ofNullable(mongo.findAndModify(query, update, FindAndModifyOptions.options().returnNew(true),
                Document.class, COLLECTION));
    }

    /** Delivers a claimed row; false when it failed and stays for a later pass. */
    boolean deliverClaimed(Document row) {
        var id = row.getString("_id");
        DomainEvent event;
        try {
            var type = row.getString("type");
            if (type == null || !type.startsWith("io.mateu.")) {
                throw new ClassNotFoundException("Outbox message type '" + type + "' is not an allowed event class");
            }
            event = (DomainEvent) JsonSerializer.pojoFromJson(protection.openPayload(row.getString("payload")),
                    Class.forName(type));
        } catch (Exception e) {
            log.error("Outbox message {} cannot be deserialized, marking as Error", id, e);
            park(id);
            return false;
        }
        try {
            processDomainEventUseCase.handle(new ProcessDomainEventCommand(event));
            mongo.remove(MongoDocuments.byId(id), COLLECTION);
            return true;
        } catch (Exception e) {
            if (EventFailures.isRetryable(e)) {
                log.error("Failed to process outbox message {}, will retry", id, e);
            } else {
                log.error("Outbox message {} cannot be processed, marking as Error", id, e);
                park(id);
            }
            return false;
        }
    }

    long pending() {
        return mongo.count(Query.query(Criteria.where("status").is(PENDING)), COLLECTION);
    }

    private void park(String id) {
        mongo.updateFirst(MongoDocuments.byId(id), Update.update("status", ERROR), COLLECTION);
    }
}
