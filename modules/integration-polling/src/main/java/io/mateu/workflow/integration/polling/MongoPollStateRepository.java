package io.mateu.workflow.integration.polling;

import io.mateu.workflow.infra.out.mongo.MongoDocuments;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;

import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * Polling triggers' state in MongoDB ({@code ec_poll_state}, items seen in {@code ec_poll_seen}), shared by every
 * node and kept across restarts: a cursor survives, and of many nodes claiming the same due trigger one wins.
 * Each change is a compare-and-set on the document's {@code rev}, the JDBC store's conditional UPDATE.
 */
public final class MongoPollStateRepository implements PollStateRepository {

    static final String STATES = "ec_poll_state";
    static final String SEEN = "ec_poll_seen";

    private final MongoTemplate mongo;

    public MongoPollStateRepository(MongoTemplate mongo) {
        this.mongo = mongo;
        mongo.getCollection(STATES).createIndex(com.mongodb.client.model.Indexes.ascending("runId"));
        mongo.getCollection(STATES).createIndex(com.mongodb.client.model.Indexes.ascending("lastRunId"));
        mongo.getCollection(SEEN).createIndex(com.mongodb.client.model.Indexes.ascending("at"));
    }

    private static String key(String workflowId, String triggerId) {
        return workflowId + "/" + triggerId;
    }

    private static Document document(PollState state) {
        return MongoDocuments.of(key(state.workflowId(), state.triggerId()), state, "rev", UUID.randomUUID().toString(),
                "runId", state.runId(), "lastRunId", state.lastRunId());
    }

    private static PollState read(Document document) {
        return MongoDocuments.read(document, PollState.class);
    }

    private Document stored(String key) {
        return mongo.getCollection(STATES).find(new Document("_id", key)).first();
    }

    /** Applies {@code change} (null: refused) on an unchanged document; whether it landed. */
    private boolean update(Document current, UnaryOperator<PollState> change) {
        for (int attempt = 0; attempt < 100 && current != null; attempt++) {
            var next = change.apply(read(current));
            if (next == null) {
                return false;
            }
            var replaced = mongo.getCollection(STATES).replaceOne(
                    new Document("_id", current.get("_id")).append("rev", current.get("rev")), document(next));
            if (replaced.getMatchedCount() > 0) {
                return true;
            }
            current = stored(current.getString("_id"));
        }
        return false;
    }

    @Override
    public Optional<PollState> find(String workflowId, String triggerId) {
        return Optional.ofNullable(stored(key(workflowId, triggerId))).map(MongoPollStateRepository::read);
    }

    @Override
    public Optional<PollState> findByRun(String runId) {
        return Optional.ofNullable(mongo.findOne(Query.query(new Criteria().orOperator(
                Criteria.where("runId").is(runId), Criteria.where("lastRunId").is(runId))), Document.class, STATES))
                .map(MongoPollStateRepository::read);
    }

    @Override
    public List<PollState> findAll() {
        return mongo.find(new Query().with(Sort.by("_id")), Document.class, STATES).stream()
                .map(MongoPollStateRepository::read).toList();
    }

    @Override
    public void createIfAbsent(String workflowId, String triggerId, Instant nextRunAt) {
        try {
            mongo.getCollection(STATES).insertOne(document(PollState.fresh(workflowId, triggerId, nextRunAt)));
        } catch (com.mongodb.MongoWriteException exists) {
            // putIfAbsent
        }
    }

    @Override
    public boolean claim(String workflowId, String triggerId, String runId, Instant now, Instant leaseUntil) {
        return update(stored(key(workflowId, triggerId)), state ->
                state.runId() != null || state.nextRunAt().isAfter(now) ? null
                        : new PollState(workflowId, triggerId, state.cursor(), state.initialized(), state.nextRunAt(),
                        state.lastRunAt(), state.lastOutcome(), state.lastError(), state.lastFound(), state.lastStarted(),
                        state.consecutiveFailures(), runId, leaseUntil, state.lastRunId(), state.refused()));
    }

    @Override
    public boolean finish(String runId, PollState outcome) {
        return update(stored(outcome.key()), state -> !runId.equals(state.runId()) ? null
                : new PollState(outcome.workflowId(), outcome.triggerId(), outcome.cursor(), outcome.initialized(),
                outcome.nextRunAt(), outcome.lastRunAt(), outcome.lastOutcome(), outcome.lastError(), outcome.lastFound(),
                outcome.lastStarted(), outcome.consecutiveFailures(), null, null, runId, outcome.refused()));
    }

    @Override
    public void readAgainFrom(String runId, String cursor) {
        findByRun(runId).ifPresent(found -> update(stored(found.key()), state ->
                runId.equals(state.runId()) ? state.readAgainFrom(cursor) : null));
    }

    @Override
    public void recordError(String runId, String error) {
        findByRun(runId).ifPresent(found -> update(stored(found.key()), state ->
                !runId.equals(state.runId()) && !runId.equals(state.lastRunId()) ? null
                        : new PollState(state.workflowId(), state.triggerId(), state.cursor(), state.initialized(),
                        state.nextRunAt(), state.lastRunAt(), state.lastOutcome(), error, state.lastFound(),
                        state.lastStarted(), state.consecutiveFailures(), state.runId(), state.leaseUntil(),
                        state.lastRunId(), state.refused())));
    }

    @Override
    public boolean dueNow(String workflowId, String triggerId, Instant now) {
        return update(stored(key(workflowId, triggerId)), state -> new PollState(workflowId, triggerId, state.cursor(),
                state.initialized(), now, state.lastRunAt(), state.lastOutcome(), state.lastError(), state.lastFound(),
                state.lastStarted(), state.consecutiveFailures(), state.runId(), state.leaseUntil(), state.lastRunId(), state.refused()));
    }

    private static String seenKey(String workflowId, String triggerId, String itemKey) {
        return key(workflowId, triggerId) + "#" + itemKey;
    }

    @Override
    public Set<String> seen(String workflowId, String triggerId, Collection<String> itemKeys) {
        var found = new HashSet<String>();
        if (itemKeys.isEmpty()) {
            return found;
        }
        var ids = itemKeys.stream().map(item -> seenKey(workflowId, triggerId, item)).toList();
        var prefix = key(workflowId, triggerId) + "#";
        mongo.find(Query.query(Criteria.where("_id").in(ids)), Document.class, SEEN)
                .forEach(d -> found.add(d.getString("_id").substring(prefix.length())));
        return found;
    }

    @Override
    public void markSeen(String workflowId, String triggerId, Collection<String> itemKeys, Instant now) {
        for (var item : itemKeys) {
            mongo.save(new Document("_id", seenKey(workflowId, triggerId, item)).append("at", MongoDocuments.bson(now)), SEEN);
        }
    }

    @Override
    public int purgeSeenBefore(Instant cutoff) {
        return (int) mongo.remove(Query.query(Criteria.where("at").lt(MongoDocuments.bson(cutoff))), SEEN).getDeletedCount();
    }
}
