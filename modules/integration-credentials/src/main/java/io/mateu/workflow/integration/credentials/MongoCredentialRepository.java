package io.mateu.workflow.integration.credentials;

import io.mateu.workflow.infra.out.mongo.MongoDocuments;
import io.mateu.workflow.infra.out.mongo.MongoMutex;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Stored credentials in MongoDB ({@code ec_credential}, audit in {@code ec_credential_audit}): the secrets
 * as sealed as in every store — envelope-encrypted before they reach this class, never in clear here.
 */
public final class MongoCredentialRepository implements CredentialRepository {

    static final String CREDENTIALS = "ec_credential";
    static final String AUDIT = "ec_credential_audit";
    static final String LOCKS = "ec_credential_lock";
    /** How long a node that died holding a credential is waited for; a live one renews it. */
    private static final long LEASE_MS = 30_000;

    private final MongoTemplate mongo;
    private final MongoMutex mutex;

    public MongoCredentialRepository(MongoTemplate mongo) {
        this.mongo = mongo;
        this.mutex = new MongoMutex(mongo, LOCKS, LEASE_MS);
        mongo.getCollection(AUDIT).createIndex(com.mongodb.client.model.Indexes.ascending("credentialName", "at"));
    }

    private static Stored read(Document document) {
        return MongoDocuments.read(document, Stored.class);
    }

    @Override
    public Optional<Stored> find(String name) {
        return Optional.ofNullable(read(mongo.findById(name, Document.class, CREDENTIALS)));
    }

    @Override
    public List<Credential> findAll() {
        return mongo.find(new Query().with(Sort.by("_id")), Document.class, CREDENTIALS).stream()
                .map(d -> read(d).credential()).toList();
    }

    @Override
    public boolean insert(Stored stored) {
        try {
            mongo.insert(MongoDocuments.of(stored.credential().name(), stored), CREDENTIALS);
            return true;
        } catch (org.springframework.dao.DuplicateKeyException taken) {
            return false;
        }
    }

    @Override
    public void update(Stored stored) {
        mongo.save(MongoDocuments.of(stored.credential().name(), stored), CREDENTIALS);
    }

    @Override
    public void delete(String name) {
        mongo.remove(MongoDocuments.byId(name), CREDENTIALS);
    }

    @Override
    public <T> T locked(String name, java.util.function.Function<Optional<Stored>, T> work) {
        return mutex.with(name, () -> work.apply(find(name)));
    }

    /** Only while the document is the one read: a use is never worth writing old secrets over new ones. */
    @Override
    public void touch(String name, Instant usedAt) {
        var document = mongo.findById(name, Document.class, CREDENTIALS);
        if (document == null) {
            return;
        }
        var stored = read(document);
        var touched = MongoDocuments.toJson(new Stored(stored.credential().withLastUsedAt(usedAt), stored.secrets()));
        mongo.updateFirst(Query.query(Criteria.where("_id").is(name).and("json").is(document.getString("json"))),
                new Update().set("json", touched), CREDENTIALS);
    }

    @Override
    public void audit(CredentialAuditEntry entry) {
        mongo.insert(MongoDocuments.of(entry.id(), entry, "credentialName", entry.credentialName(), "at", entry.at()), AUDIT);
    }

    @Override
    public List<CredentialAuditEntry> auditOf(String name, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        return mongo.find(Query.query(Criteria.where("credentialName").is(name))
                        .with(Sort.by(Sort.Direction.DESC, "at")).limit(limit), Document.class, AUDIT).stream()
                .map(d -> MongoDocuments.read(d, CredentialAuditEntry.class)).toList();
    }
}
