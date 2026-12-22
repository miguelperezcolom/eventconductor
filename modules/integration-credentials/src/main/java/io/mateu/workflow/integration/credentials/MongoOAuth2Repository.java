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
 * OAuth2 apps ({@code ec_oauth2_app}) and pending consents ({@code ec_oauth2_authorization}) in MongoDB. A
 * pending consent is taken by an atomic find-and-delete, so a callback replayed (or raced) finds it once.
 */
public final class MongoOAuth2Repository implements OAuth2Repository {

    static final String APPS = "ec_oauth2_app";
    static final String AUTHORIZATIONS = "ec_oauth2_authorization";

    private final MongoTemplate mongo;

    public MongoOAuth2Repository(MongoTemplate mongo) {
        this.mongo = mongo;
        mongo.getCollection(AUTHORIZATIONS).createIndex(com.mongodb.client.model.Indexes.ascending("expiresAt"));
    }

    @Override
    public Optional<StoredApp> findApp(String name) {
        return Optional.ofNullable(MongoDocuments.read(mongo.findById(name, Document.class, APPS), StoredApp.class));
    }

    @Override
    public List<OAuth2App> findAllApps() {
        return mongo.find(new Query().with(Sort.by("_id")), Document.class, APPS).stream()
                .map(d -> MongoDocuments.read(d, StoredApp.class).app()).toList();
    }

    @Override
    public boolean insertApp(StoredApp app) {
        try {
            mongo.insert(MongoDocuments.of(app.app().name(), app), APPS);
            return true;
        } catch (org.springframework.dao.DuplicateKeyException taken) {
            return false;
        }
    }

    @Override
    public void updateApp(StoredApp app) {
        mongo.save(MongoDocuments.of(app.app().name(), app), APPS);
    }

    @Override
    public void deleteApp(String name) {
        mongo.remove(MongoDocuments.byId(name), APPS);
    }

    @Override
    public void insertAuthorization(PendingAuthorization authorization) {
        mongo.save(MongoDocuments.of(authorization.stateHash(), authorization, "expiresAt", authorization.expiresAt(),
                        "app", authorization.app()),
                AUTHORIZATIONS);
    }

    @Override
    public Optional<PendingAuthorization> takeAuthorization(String stateHash) {
        return Optional.ofNullable(MongoDocuments.read(
                mongo.findAndRemove(MongoDocuments.byId(stateHash), Document.class, AUTHORIZATIONS), PendingAuthorization.class));
    }

    @Override
    public void discardAuthorizations(String app) {
        mongo.remove(Query.query(Criteria.where("app").is(app)), AUTHORIZATIONS);
    }

    @Override
    public void purgeAuthorizations(Instant now) {
        mongo.remove(Query.query(Criteria.where("expiresAt").lt(MongoDocuments.bson(now))), AUTHORIZATIONS);
    }
}
