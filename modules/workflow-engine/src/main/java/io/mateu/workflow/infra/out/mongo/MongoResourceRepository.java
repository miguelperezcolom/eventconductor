package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.ResourceRepository;
import io.mateu.workflow.domain.aggregates.Resource;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

/** Resources a process produced, in MongoDB ({@code ec_resource}). */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoResourceRepository implements ResourceRepository {

    static final String COLLECTION = "ec_resource";

    final MongoTemplate mongo;

    public MongoResourceRepository(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @Override
    public Optional<Resource> findById(String id) {
        return Optional.ofNullable(MongoDocuments.read(mongo.findById(id, Document.class, COLLECTION), Resource.class));
    }

    @Override
    public String save(Resource resource) {
        mongo.save(MongoDocuments.of(resource.id(), resource, "processId", resource.getProcessId()), COLLECTION);
        return resource.id();
    }

    @Override
    public List<Resource> findAll() {
        return mongo.findAll(Document.class, COLLECTION).stream().map(d -> MongoDocuments.read(d, Resource.class)).toList();
    }

    @Override
    public void deleteAllById(List<String> ids) {
        mongo.remove(Query.query(Criteria.where("_id").in(ids)), COLLECTION);
    }

    @Override
    public List<Resource> findByProcessId(String processId) {
        return mongo.find(Query.query(Criteria.where("processId").is(processId)), Document.class, COLLECTION).stream()
                .map(d -> MongoDocuments.read(d, Resource.class)).toList();
    }
}
