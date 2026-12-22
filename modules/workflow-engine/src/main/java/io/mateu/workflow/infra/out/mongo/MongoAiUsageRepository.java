package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.AiUsageRepository;
import io.mateu.workflow.domain.aggregates.AiUsageRecord;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;

/** The AI usage ledger in MongoDB ({@code ec_ai_usage}): one row per call, the first write of an id wins. */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoAiUsageRepository implements AiUsageRepository {

    static final String COLLECTION = "ec_ai_usage";

    final MongoTemplate mongo;

    public MongoAiUsageRepository(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @Override
    public boolean saveIfAbsent(AiUsageRecord record) {
        try {
            mongo.insert(MongoDocuments.of(record.id(), record, "processId", record.processId(),
                    "workflowDefinitionId", record.workflowDefinitionId(), "recordedAt", record.recordedAt()), COLLECTION);
            return true;
        } catch (org.springframework.dao.DuplicateKeyException already) {
            return false;
        }
    }

    @Override
    public List<AiUsageRecord> findByProcessId(String processId) {
        return mongo.find(Query.query(Criteria.where("processId").is(processId)), Document.class, COLLECTION).stream()
                .map(d -> MongoDocuments.read(d, AiUsageRecord.class))
                .sorted(Comparator.comparing(AiUsageRecord::recordedAt, Comparator.nullsFirst(Comparator.naturalOrder())))
                .toList();
    }

    @Override
    public List<SummaryRow> summarize(String workflowDefinitionId, LocalDateTime from, LocalDateTime to) {
        var criteria = new Criteria();
        if (workflowDefinitionId != null) {
            criteria = criteria.and("workflowDefinitionId").is(workflowDefinitionId);
        }
        if (from != null || to != null) {
            var time = criteria.and("recordedAt");
            if (from != null) {
                time = time.gte(MongoDocuments.bson(from));
            }
            if (to != null) {
                time = time.lt(MongoDocuments.bson(to));
            }
        }
        record Key(String definition, String model, String currency) {
        }
        var groups = new LinkedHashMap<Key, long[]>();
        var costs = new LinkedHashMap<Key, BigDecimal>();
        mongo.find(Query.query(criteria).with(Sort.by("_id")), Document.class, COLLECTION).stream()
                .map(d -> MongoDocuments.read(d, AiUsageRecord.class))
                .forEach(r -> {
                    var key = new Key(r.workflowDefinitionId(), r.model(), r.currency());
                    var sums = groups.computeIfAbsent(key, k -> new long[4]);
                    sums[0]++;
                    sums[1] += r.inputTokens() == null ? 0 : r.inputTokens();
                    sums[2] += r.outputTokens() == null ? 0 : r.outputTokens();
                    sums[3] += r.totalTokens() == null ? 0 : r.totalTokens();
                    if (r.cost() != null) {
                        costs.merge(key, r.cost(), BigDecimal::add);
                    }
                });
        return groups.entrySet().stream()
                .map(e -> new SummaryRow(e.getKey().definition(), e.getKey().model(), e.getKey().currency(),
                        e.getValue()[0], e.getValue()[1], e.getValue()[2], e.getValue()[3], costs.get(e.getKey())))
                .toList();
    }

    @Override
    public void deleteByProcessIds(Collection<String> processIds) {
        mongo.remove(Query.query(Criteria.where("processId").in(processIds)), COLLECTION);
    }
}
