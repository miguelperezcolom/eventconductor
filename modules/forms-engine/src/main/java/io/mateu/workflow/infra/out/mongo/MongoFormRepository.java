package io.mateu.workflow.infra.out.mongo;

import io.mateu.core.infra.JsonSerializer;
import io.mateu.workflow.application.out.FormRepository;
import io.mateu.workflow.application.services.FormValidator;
import io.mateu.workflow.domain.Form;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

/** Form definitions in MongoDB ({@code ec_form}): {@code forms.persistence=mongo}. */
@Service
@ConditionalOnProperty(name = "forms.persistence", havingValue = "mongo")
public class MongoFormRepository implements FormRepository {

    static final String COLLECTION = "ec_form";

    final MongoTemplate mongo;
    final FormValidator formValidator;

    public MongoFormRepository(MongoTemplate mongo) {
        this(mongo, new FormValidator());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public MongoFormRepository(MongoTemplate mongo, FormValidator formValidator) {
        this.mongo = mongo;
        this.formValidator = formValidator;
    }

    private static Form read(Document document) {
        return document == null ? null : JsonSerializer.pojoFromJson(document.getString("json"), Form.class);
    }

    @Override
    public Optional<Form> findById(String id) {
        return Optional.ofNullable(read(mongo.findById(id, Document.class, COLLECTION)));
    }

    @Override
    public String save(Form form) {
        // The same check as every other store: what is refused in a database is refused here.
        formValidator.validate(form);
        mongo.save(new Document("_id", form.id()).append("json", JsonSerializer.toJson(form)), COLLECTION);
        return form.id();
    }

    @Override
    public List<Form> findAll() {
        return mongo.findAll(Document.class, COLLECTION).stream().map(MongoFormRepository::read).toList();
    }

    @Override
    public void deleteAllById(List<String> ids) {
        mongo.remove(Query.query(Criteria.where("_id").in(ids)), COLLECTION);
    }
}
