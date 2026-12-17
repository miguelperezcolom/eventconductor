package io.mateu.workflow.infra.out.mongo;

import io.mateu.core.infra.JsonSerializer;
import io.mateu.workflow.application.out.RuleRepository;
import io.mateu.workflow.domain.Rule;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

/** Rules in MongoDB ({@code ec_rule}): {@code rules.persistence=mongo}. */
@Service
@ConditionalOnProperty(name = "rules.persistence", havingValue = "mongo")
public class MongoRuleRepository implements RuleRepository {

    static final String COLLECTION = "ec_rule";

    final MongoTemplate mongo;

    public MongoRuleRepository(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    private static Rule read(Document document) {
        return document == null ? null : JsonSerializer.pojoFromJson(document.getString("json"), Rule.class);
    }

    @Override
    public Optional<Rule> findById(String id) {
        return Optional.ofNullable(read(mongo.findById(id, Document.class, COLLECTION)));
    }

    @Override
    public String save(Rule rule) {
        mongo.save(new Document("_id", rule.id()).append("json", JsonSerializer.toJson(rule)), COLLECTION);
        return rule.id();
    }

    @Override
    public List<Rule> findAll() {
        return mongo.findAll(Document.class, COLLECTION).stream().map(MongoRuleRepository::read).toList();
    }

    @Override
    public void deleteAllById(List<String> ids) {
        mongo.remove(Query.query(Criteria.where("_id").in(ids)), COLLECTION);
    }
}
