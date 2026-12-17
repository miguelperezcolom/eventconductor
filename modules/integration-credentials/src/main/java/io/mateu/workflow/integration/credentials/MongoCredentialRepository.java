package io.mateu.workflow.integration.credentials;

import io.mateu.workflow.infra.out.mongo.MongoDocuments;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;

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

    private final MongoTemplate mongo;

    public MongoCredentialRepository(MongoTemplate mongo) {
        this.mongo = mongo;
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
    public void touch(String name, Instant usedAt) {
        find(name).ifPresent(stored -> update(new Stored(stored.credential().withLastUsedAt(usedAt), stored.secrets())));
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
