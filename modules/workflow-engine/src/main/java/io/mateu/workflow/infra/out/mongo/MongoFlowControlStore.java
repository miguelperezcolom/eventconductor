package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.flowcontrol.FlowControlStore;
import jakarta.annotation.PostConstruct;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * Debounce/throttle state in MongoDB: one document per key ({@code ec_flow_key}) and one per waiting start
 * ({@code ec_flow_pending}). A key is held through a {@link MongoMutex} across nodes, and what a failed
 * action wrote is put back as it was — the JDBC store's transaction rollback.
 */
@Component
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoFlowControlStore implements FlowControlStore {

    static final String KEYS = "ec_flow_key";
    static final String PENDING = "ec_flow_pending";

    final MongoTemplate mongo;
    MongoMutex mutex;

    public MongoFlowControlStore(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @PostConstruct
    void init() {
        mutex = new MongoMutex(mongo, "ec_flow_mutex", 60_000);
    }

    private KeyState state(String keyId) {
        return MongoDocuments.read(mongo.findById(keyId, Document.class, KEYS), KeyState.class);
    }

    private void saveState(KeyState state) {
        mongo.save(MongoDocuments.of(state.keyId(), state), KEYS);
    }

    private List<Pending> pendingOf(String keyId) {
        return mongo.find(Query.query(Criteria.where("keyId").is(keyId)), Document.class, PENDING).stream()
                .map(d -> MongoDocuments.read(d, Pending.class)).toList();
    }

    private void savePending(Pending p) {
        mongo.save(MongoDocuments.of(p.id(), p, "keyId", p.keyId(), "kind", p.kind(), "dueAt", p.dueAt()), PENDING);
    }

    @Override
    public <T> T withKey(String keyId, String scope, String flowKey, Function<KeyTx, T> action) {
        return mutex.with(keyId, () -> {
            var stateBefore = state(keyId);
            if (stateBefore == null) {
                stateBefore = new KeyState(keyId, scope, flowKey, null, 0, null, null, null);
                saveState(stateBefore);
            }
            var pendingBefore = pendingOf(keyId);
            try {
                return action.apply(tx(keyId));
            } catch (RuntimeException e) {
                saveState(stateBefore);
                mongo.remove(Query.query(Criteria.where("keyId").is(keyId)), PENDING);
                pendingBefore.forEach(this::savePending);
                throw e;
            }
        });
    }

    private KeyTx tx(String keyId) {
        return new KeyTx() {
            @Override
            public KeyState state() {
                return MongoFlowControlStore.this.state(keyId);
            }

            @Override
            public void saveState(KeyState state) {
                MongoFlowControlStore.this.saveState(state);
            }

            @Override
            public Optional<Pending> debounce() {
                return pendingOf(keyId).stream().filter(p -> p.kind() == Kind.DEBOUNCE).findFirst();
            }

            @Override
            public List<Pending> queued() {
                return pendingOf(keyId).stream().filter(p -> p.kind() == Kind.THROTTLE)
                        .sorted(java.util.Comparator.comparing(Pending::id)).toList();
            }

            @Override
            public List<Pending> setAside() {
                return pendingOf(keyId).stream().filter(p -> p.kind().aside())
                        .sorted(java.util.Comparator.comparing(Pending::id)).toList();
            }

            @Override
            public void savePending(Pending p) {
                MongoFlowControlStore.this.savePending(p);
            }

            @Override
            public void deletePending(String id) {
                mongo.remove(MongoDocuments.byId(id), PENDING);
            }
        };
    }

    @Override
    public List<String> dueKeys(LocalDateTime now, int max) {
        var keys = new ArrayList<String>();
        for (var d : mongo.find(Query.query(Criteria.where("dueAt").lte(MongoDocuments.bson(now))).with(Sort.by("dueAt")),
                Document.class, PENDING)) {
            var key = d.getString("keyId");
            if (!keys.contains(key)) {
                keys.add(key);
                if (keys.size() >= max) {
                    break;
                }
            }
        }
        return keys;
    }

    @Override
    public Optional<LocalDateTime> nextDueAt() {
        return Optional.ofNullable(mongo.findOne(new Query().with(Sort.by("dueAt")), Document.class, PENDING))
                .map(d -> MongoDocuments.localDateTime(d.getDate("dueAt")));
    }

    @Override
    public long pending(Kind kind) {
        return mongo.count(Query.query(Criteria.where("kind").is(kind.name())), PENDING);
    }
}
