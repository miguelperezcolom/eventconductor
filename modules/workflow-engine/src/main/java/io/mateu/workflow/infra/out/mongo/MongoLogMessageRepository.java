package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.LogMessageRepository;
import io.mateu.workflow.domain.aggregates.LogMessage;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

/** Process log lines in MongoDB ({@code ec_log_message}), redacted on the way in as in memory mode. */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoLogMessageRepository implements LogMessageRepository {

    static final String COLLECTION = "ec_log_message";

    final MongoTemplate mongo;
    io.mateu.workflow.application.services.SensitiveLogRedaction redaction;

    public MongoLogMessageRepository(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void redaction(@org.springframework.context.annotation.Lazy io.mateu.workflow.application.services.SensitiveLogRedaction redaction) {
        this.redaction = redaction;
    }

    @Override
    public Optional<LogMessage> findById(String id) {
        return Optional.ofNullable(MongoDocuments.read(mongo.findById(id, Document.class, COLLECTION), LogMessage.class));
    }

    @Override
    public String save(LogMessage message) {
        if (redaction != null) {
            message = redaction.redact(message);
        }
        mongo.save(MongoDocuments.of(message.id(), message, "processId", message.getProcessId(),
                "timestamp", message.getTimestamp()), COLLECTION);
        return message.id();
    }

    @Override
    public List<LogMessage> findAll() {
        return mongo.findAll(Document.class, COLLECTION).stream().map(d -> MongoDocuments.read(d, LogMessage.class)).toList();
    }

    @Override
    public void deleteAllById(List<String> ids) {
        mongo.remove(Query.query(Criteria.where("_id").in(ids)), COLLECTION);
    }

    @Override
    public List<LogMessage> findByProcessId(String processId) {
        return mongo.find(Query.query(Criteria.where("processId").is(processId)).with(Sort.by("timestamp", "_id")),
                Document.class, COLLECTION).stream().map(d -> MongoDocuments.read(d, LogMessage.class)).toList();
    }
}
