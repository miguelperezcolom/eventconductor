package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.ProcessTraceContextRepository;
import io.mateu.workflow.dtos.TraceContext;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.Optional;

/** The trace context each process was started in, in MongoDB ({@code ec_trace_context}). */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoProcessTraceContextRepository implements ProcessTraceContextRepository {

    static final String COLLECTION = "ec_trace_context";

    final MongoTemplate mongo;

    public MongoProcessTraceContextRepository(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @Override
    public void save(String processId, TraceContext context) {
        if (processId != null && context != null) {
            mongo.save(MongoDocuments.of(processId, context), COLLECTION);
        }
    }

    @Override
    public Optional<TraceContext> findByProcessId(String processId) {
        return processId == null ? Optional.empty()
                : Optional.ofNullable(MongoDocuments.read(mongo.findById(processId, Document.class, COLLECTION), TraceContext.class));
    }

    @Override
    public void deleteAllByProcessId(Collection<String> processIds) {
        mongo.remove(Query.query(Criteria.where("_id").in(processIds)), COLLECTION);
    }
}
