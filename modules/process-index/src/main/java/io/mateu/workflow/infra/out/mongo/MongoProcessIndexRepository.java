package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.ProcessIndexRepository;
import io.mateu.workflow.application.readmodel.ProcessIndexRow;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * The process listing read model in MongoDB ({@code ec_process_index}), with the memory store's rules: the
 * projector's last write wins, and an older row arriving late does not overwrite a newer one.
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoProcessIndexRepository implements ProcessIndexRepository {

    static final String COLLECTION = "ec_process_index";

    final MongoTemplate mongo;

    public MongoProcessIndexRepository(MongoTemplate mongo) {
        this.mongo = mongo;
        var collection = mongo.getCollection(COLLECTION);
        collection.createIndex(com.mongodb.client.model.Indexes.ascending("status", "workflowDefinitionId"));
        collection.createIndex(com.mongodb.client.model.Indexes.ascending("businessKey"));
    }

    @Override
    public void upsert(ProcessIndexRow row) {
        var document = write(row);
        var collection = mongo.getCollection(COLLECTION);
        for (int attempt = 0; attempt < 10; attempt++) {
            var existing = collection.find(new Document("_id", row.processId())).first();
            if (existing == null) {
                try {
                    collection.insertOne(document);
                    return;
                } catch (com.mongodb.MongoWriteException raced) {
                    continue;
                }
            }
            var existingAt = existing.getDate("updatedAt");
            if (row.updatedAt() != null && existingAt != null && document.getDate("updatedAt").before(existingAt)) {
                return; // an older row arriving late
            }
            if (collection.replaceOne(existing, document).getMatchedCount() > 0) {
                return;
            }
        }
    }

    private List<ProcessIndexRow> find(Criteria criteria) {
        return mongo.find(Query.query(criteria), Document.class, COLLECTION).stream().map(this::read).toList();
    }

    @Override
    public List<ProcessIndexRow> findByStatusIn(Collection<String> statuses) {
        return find(Criteria.where("status").in(statuses));
    }

    @Override
    public List<ProcessIndexRow> findByWorkflowDefinitionIdAndStatusIn(String workflowDefinitionId, Collection<String> statuses) {
        return find(Criteria.where("workflowDefinitionId").is(workflowDefinitionId).and("status").in(statuses));
    }

    @Override
    public Optional<ProcessIndexRow> findByBusinessKey(String businessKey) {
        return find(Criteria.where("businessKey").is(businessKey)).stream().findFirst();
    }

    @Override
    public List<ProcessIndexRow> findAllByBusinessKey(String businessKey) {
        return List.copyOf(find(Criteria.where("businessKey").is(businessKey)));
    }

    @Override
    public Optional<ProcessIndexRow> findByProcessId(String processId) {
        return Optional.ofNullable(mongo.findById(processId, Document.class, COLLECTION)).map(this::read);
    }

    @Override
    public int deleteByProcessIds(Collection<String> processIds) {
        return (int) mongo.remove(Query.query(Criteria.where("_id").in(processIds)), COLLECTION).getDeletedCount();
    }

    @Override
    public Map<String, Long> countByStatus() {
        return mongo.findAll(Document.class, COLLECTION).stream()
                .collect(Collectors.groupingBy(d -> d.getString("status"), Collectors.counting()));
    }

    private static Date date(java.time.LocalDateTime time) {
        return time == null ? null : Date.from(time.toInstant(ZoneOffset.UTC));
    }

    private static java.time.LocalDateTime time(Date date) {
        return date == null ? null : java.time.LocalDateTime.ofInstant(date.toInstant(), ZoneOffset.UTC);
    }

    private static Document write(ProcessIndexRow row) {
        var attributes = row.searchAttributes() == null ? null : row.searchAttributes().stream()
                .map(a -> new Document("name", a.name()).append("type", a.type() == null ? null : a.type().name())
                        .append("keyword", a.keyword()).append("number", a.number()).append("date", date(a.date())))
                .toList();
        return new Document("_id", row.processId())
                .append("businessKey", row.businessKey())
                .append("name", row.name())
                .append("workflowDefinitionId", row.workflowDefinitionId())
                .append("workflowDefinitionVersion", row.workflowDefinitionVersion())
                .append("status", row.status())
                .append("completionPercentage", row.completionPercentage())
                .append("created", date(row.created()))
                .append("started", date(row.started()))
                .append("finished", date(row.finished()))
                .append("updatedAt", date(row.updatedAt()))
                .append("shardId", row.shardId())
                .append("searchAttributes", attributes);
    }

    private ProcessIndexRow read(Document d) {
        List<Document> attributes = d.getList("searchAttributes", Document.class);
        return new ProcessIndexRow(d.getString("_id"), d.getString("businessKey"), d.getString("name"),
                d.getString("workflowDefinitionId"), d.getInteger("workflowDefinitionVersion", 0), d.getString("status"),
                d.getInteger("completionPercentage", 0), time(d.getDate("created")), time(d.getDate("started")),
                time(d.getDate("finished")), time(d.getDate("updatedAt")), d.getString("shardId"),
                attributes == null ? null : attributes.stream().map(a -> new io.mateu.workflow.search.SearchAttributeValue(
                        a.getString("name"),
                        a.getString("type") == null ? null : io.mateu.workflow.search.SearchAttributeType.valueOf(a.getString("type")),
                        a.getString("keyword"), a.getDouble("number"), time(a.getDate("date")))).toList());
    }
}
