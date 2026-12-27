package io.mateu.workflow.infra.out.mongo;

import io.mateu.core.infra.JsonSerializer;
import io.mateu.workflow.application.services.DeferredEvents;
import io.mateu.workflow.application.services.EventDelivery;
import io.mateu.workflow.application.services.EventFailures;
import io.mateu.workflow.application.out.TooLargeToStoreException;
import io.mateu.workflow.application.services.VariableProtection;
import io.mateu.workflow.crypto.UnknownEncryptionKeyException;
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
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.util.Date;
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
 *
 * <p>The grace is for a node that died: while a delivery goes on — its worker takes its time — the claim on its row is
 * renewed, and an event is not over until everything it left for later is ({@link EventDelivery}).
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
            var row = new Document("_id", event instanceof OperationLeftUnfinished operation ? operation.operationId()
                    : UUID.randomUUID().toString())
                    .append("type", event.getClass().getName())
                    .append("payload", protection.sealPayload(JsonSerializer.toJson(event), sensitive));
            rows.add(at(row, "createdAt", 0));
        }
        return rows;
    }

    /** Next to a time of the outbox kept as local time: the instant it is, and the local time it was written with. */
    static final String INSTANT = "Instant";
    static final String WRITTEN = "Written";

    /**
     * Sets {@code field} to {@code millis} from now, twice over. As local time, as every version has kept it: a node of
     * an earlier one sharing the database reads that. And as the instant it is, which is what counts here: a grace is
     * time gone by, and local time jumps an hour the nights the clocks change. When an earlier version writes the field
     * it leaves the other two as they were, so the instant only counts beside the local time it was written with.
     */
    private static Document at(Document document, String field, long millis) {
        var local = MongoDocuments.bson(EngineClock.now().plusNanos(millis * 1_000_000));
        return document.append(field, local)
                .append(field + INSTANT, Date.from(EngineClock.instant().plusMillis(millis)))
                .append(field + WRITTEN, local);
    }

    /** The rows whose {@code field} is {@code millis} ago or more, whichever version wrote it. */
    private static Document past(String field, long millis) {
        var written = List.of("$" + field, "$" + field + WRITTEN);
        return new Document("$or", List.of(
                new Document("$expr", new Document("$eq", written))
                        .append(field + INSTANT, new Document("$lte", Date.from(EngineClock.instant().minusMillis(millis)))),
                new Document("$expr", new Document("$ne", written))
                        .append(field, new Document("$lte", MongoDocuments.bson(EngineClock.now().minusNanos(millis * 1_000_000))))));
    }

    /** {@link #past} for a staged row already read. */
    private static boolean isPast(Document row, String field, long millis) {
        if (!(row.get(field) instanceof Date local)) {
            return true;
        }
        return local.equals(row.get(field + WRITTEN)) && row.get(field + INSTANT) instanceof Date instant
                ? !instant.toInstant().isAfter(EngineClock.instant().minusMillis(millis))
                : !local.after((Date) MongoDocuments.bson(EngineClock.now().minusNanos(millis * 1_000_000)));
    }

    /**
     * Writes {@code document} over the stored one, as a replace would, adding {@code staged} to the events it still
     * stages: one single-document write, so the state and its events land together or not at all. Events an earlier
     * save staged and could not move yet are kept, which a plain replace would have wiped.
     *
     * @param over the revisions it may be written over (see {@link MongoIdentityMap}): stored at any other, somebody
     *             else changed it since it was read, and this write would undo that. Null: whatever is there, or nothing
     * @throws OptimisticLockingFailureException the document changed; worth doing again from what is stored now
     * @throws TooLargeToStoreException          no MongoDB document may be this large
     */
    void write(String collection, Document document, List<Document> staged, java.util.Collection<String> over) {
        Object stagedValue = staged.isEmpty()
                ? "$" + STAGED // whatever is there; absent stays absent
                : new Document("$concatArrays", List.of(new Document("$ifNull", List.of("$" + STAGED, List.of())),
                        new Document("$literal", staged)));
        var replacement = new Document("$mergeObjects", List.of(new Document("$literal", document),
                new Document(STAGED, stagedValue)));
        var which = new Document("_id", document.get("_id"));
        if (over != null) {
            which.append(MongoIdentityMap.REV, new Document("$in", List.copyOf(over)));
        }
        var written = mongo.execute(collection, documents -> {
            try {
                return documents.updateOne(which, List.of(new Document("$replaceWith", replacement)),
                        new com.mongodb.client.model.UpdateOptions().upsert(over == null));
            } catch (RuntimeException e) {
                if (isTooLarge(e)) {
                    throw new TooLargeToStoreException(String.valueOf(document.get("_id")), "a MongoDB document holds 16 MB at most", e);
                }
                throw e;
            }
        });
        if (over != null && written.getMatchedCount() == 0) {
            throw new OptimisticLockingFailureException("Document " + document.get("_id") + " of " + collection
                    + " changed since it was read");
        }
    }

    /** Refused for its size: by the driver before sending it, or by the server (BSONObjectTooLarge, and what an update made). */
    private static boolean isTooLarge(RuntimeException e) {
        return e instanceof org.bson.BsonMaximumSizeExceededException
                || e instanceof com.mongodb.MongoException mongo
                        && (mongo.getCode() == 10334 || mongo.getCode() == 17419 || mongo.getCode() == 17420);
    }

    /**
     * Moves what {@link #write} staged on document {@code ownerId} to {@code ec_outbox}, then delivers {@code events}
     * on this thread as {@link #raise} does. A failure leaves the events staged, for {@link #rescueStaged}.
     */
    void release(String collection, String ownerId, List<Document> staged, List<DomainEvent> events) {
        if (staged.isEmpty()) {
            return;
        }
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
        var claims = new java.util.ArrayList<Claim>(toDeliver.size());
        for (var row : toDeliver.keySet()) {
            claims.add(insertRow(row, inlineGraceMs));
        }
        unstage(collection, ownerId, List.copyOf(toDeliver.keySet()));
        var claim = claims.iterator();
        toDeliver.values().forEach(event -> {
            var its = claim.next();
            DeferredEvents.raise(event, e -> deliver(its, e));
        });
    }

    /**
     * Moves to {@code ec_outbox} the events that documents have been staging longer than the inline grace — a save
     * whose move failed (the database went away right after the write) or whose JVM died — for the relay to deliver.
     * How many were moved.
     */
    int rescueStaged(int limit) {
        int moved = 0;
        // The rows are looked at one by one below; local time may be an hour ahead of what the grace says.
        var maybe = (Date) MongoDocuments.bson(EngineClock.now().minusNanos(inlineGraceMs * 1_000_000).plusHours(1));
        for (var collection : STAGING_COLLECTIONS) {
            var query = Query.query(Criteria.where(STAGED + ".createdAt").lte(maybe)).limit(limit);
            query.fields().include("_id").include(STAGED);
            for (var owner : mongo.find(query, Document.class, collection)) {
                // Only the rows past the grace: a younger one belongs to a save still moving and delivering it.
                var rows = owner.getList(STAGED, Document.class).stream()
                        .filter(row -> isPast(row, "createdAt", inlineGraceMs))
                        .toList();
                if (rows.isEmpty()) {
                    continue;
                }
                for (var row : rows) {
                    insertRow(row, 0);
                }
                unstage(collection, owner.getString("_id"), rows);
                moved += rows.size();
            }
        }
        return moved;
    }

    private Claim insertRow(Document staged, long claimMillis) {
        var row = at(new Document(staged).append("status", PENDING), "claimUntil", claimMillis);
        try {
            mongo.insert(row, COLLECTION);
        } catch (org.springframework.dao.DuplicateKeyException alreadyMoved) {
            // An earlier move inserted it and could not unstage it: it is in the outbox already.
        }
        return new Claim(row, claimMillis);
    }

    /** A row this node may deliver, until when, and when it was told so. */
    private static final class Claim {
        final String id;
        final long millis;
        private Date until;
        private long since = System.nanoTime();

        Claim(Document row, long millis) {
            this.id = row.getString("_id");
            this.until = row.getDate("claimUntil");
            this.millis = millis;
        }

        boolean isOld() {
            return System.nanoTime() - since >= java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(millis) / 2;
        }
    }

    /** Claims the row anew; false when it is not this node's any more: another one has it, or has delivered it. */
    private boolean renew(Claim claim) {
        synchronized (claim) {
            var update = at(new Document(), "claimUntil", claim.millis);
            boolean renewed = mongo.updateFirst(Query.query(Criteria.where("_id").is(claim.id).and("status").is(PENDING)
                            .and("claimUntil").is(claim.until)), Update.fromDocument(new Document("$set", update)), COLLECTION)
                    .getMatchedCount() > 0;
            if (renewed) {
                claim.until = update.getDate("claimUntil");
                claim.since = System.nanoTime();
            }
            return renewed;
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
            var row = new Document("_id", UUID.randomUUID().toString())
                    .append("type", event.getClass().getName())
                    .append("payload", protection.sealPayload(JsonSerializer.toJson(event), sensitive));
            var claim = insertRow(at(row, "createdAt", 0), inlineGraceMs);
            DeferredEvents.raise(event, e -> deliver(claim, e));
        }
    }

    private void deliver(Claim claim, DomainEvent event) {
        // It may have waited its turn behind the deliveries of its siblings, and those behind their workers.
        if (claim.isOld() && !renew(claim)) {
            log.info("Outbox message {} waited longer than its grace and another node took it", claim.id);
            return;
        }
        try {
            handle(claim, event);
        } catch (RuntimeException e) {
            if (UnknownEncryptionKeyException.behind(e) == null && !EventFailures.isRetryable(e)) {
                park(claim.id);
            }
            throw e;
        }
    }

    /**
     * The rows this node is at work on. An outage longer than their claim leaves them looking abandoned, and this node
     * would deliver again what it is still doing, or whose answer it is about to store.
     */
    private final java.util.Set<String> inHand = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** Has the engine handle the event, its row this node's for as long as that takes; the row goes when it is over. */
    private void handle(Claim claim, DomainEvent event) {
        var renewal = claim.millis <= 0 ? null : MongoLeases.renewing(claim.millis, "outbox message " + claim.id, () -> renew(claim));
        inHand.add(claim.id);
        boolean handled = false;
        try {
            EventDelivery.run(() -> processDomainEventUseCase.handle(new ProcessDomainEventCommand(event)), done -> {
                stop(renewal);
                try {
                    if (done) {
                        mongo.remove(MongoDocuments.byId(claim.id), COLLECTION);
                    }
                } finally {
                    inHand.remove(claim.id);
                } // else its claim runs out, and a relay delivers it
            });
            handled = true;
        } finally {
            if (!handled) {
                stop(renewal);
                inHand.remove(claim.id);
            }
        }
    }

    private static void stop(java.util.concurrent.Future<?> renewal) {
        if (renewal != null) {
            renewal.cancel(false);
        }
    }

    /** Claims the oldest row whose owner's time is up, for {@code leaseMs}; empty when there is none. */
    Optional<Document> claimNext(long leaseMs) {
        var query = new org.springframework.data.mongodb.core.query.BasicQuery(new Document("status", PENDING)
                .append("_id", new Document("$nin", List.copyOf(inHand)))
                .append("$and", List.of(past("claimUntil", 0)))).with(Sort.by("createdAt"));
        var update = Update.fromDocument(new Document("$set", at(new Document(), "claimUntil", leaseMs)));
        return Optional.ofNullable(mongo.findAndModify(query, update, FindAndModifyOptions.options().returnNew(true),
                Document.class, COLLECTION));
    }

    /** Delivers a row claimed for {@code leaseMs}; false when it failed and stays for a later pass. */
    boolean deliverClaimed(Document row, long leaseMs) {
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
            if (keyMissing(id, e)) {
                return false;
            }
            log.error("Outbox message {} cannot be deserialized, marking as Error", id, e);
            park(id);
            return false;
        }
        try {
            handle(new Claim(row, leaseMs), event);
            return true;
        } catch (Exception e) {
            if (keyMissing(id, e)) {
                return false;
            }
            if (EventFailures.isRetryable(e)) {
                log.error("Failed to process outbox message {}, will retry", id, e);
            } else {
                log.error("Outbox message {} cannot be processed, marking as Error", id, e);
                park(id);
            }
            return false;
        }
    }

    /** A row whose key is not configured here stays Pending: its claim runs out and a relay tries it again. */
    private static boolean keyMissing(String id, Exception failure) {
        var missing = UnknownEncryptionKeyException.behind(failure);
        if (missing != null) {
            io.mateu.workflow.application.services.MissingKeyWarnings.warn(log, "Outbox message " + id, missing);
        }
        return missing != null;
    }

    long pending() {
        return mongo.count(Query.query(Criteria.where("status").is(PENDING)), COLLECTION);
    }

    private void park(String id) {
        mongo.updateFirst(MongoDocuments.byId(id), Update.update("status", ERROR), COLLECTION);
    }
}
