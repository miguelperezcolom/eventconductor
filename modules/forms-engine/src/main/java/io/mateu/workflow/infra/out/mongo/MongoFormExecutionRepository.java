package io.mateu.workflow.infra.out.mongo;

import io.mateu.core.infra.JsonSerializer;
import io.mateu.workflow.application.out.FormExecutionRepository;
import io.mateu.workflow.application.services.TaskInboxOrder;
import io.mateu.workflow.application.services.TaskVisibility;
import io.mateu.workflow.domain.FormExecution;
import io.mateu.workflow.domain.FormExecutionStatus;
import io.mateu.workflow.domain.TaskCaller;
import io.mateu.workflow.domain.TaskPage;
import io.mateu.workflow.domain.TaskQuery;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Human tasks in MongoDB ({@code ec_form_execution}): {@code forms.persistence=mongo}. The inbox query narrows
 * by the indexed fields in the database (status, form, process, business key) and applies the visibility and
 * ordering rules of the memory store to what is left; a claim is a conditional update, so two users never
 * claim the same task.
 */
@Service
@ConditionalOnProperty(name = "forms.persistence", havingValue = "mongo")
public class MongoFormExecutionRepository implements FormExecutionRepository {

    static final String COLLECTION = "ec_form_execution";

    final MongoTemplate mongo;

    public MongoFormExecutionRepository(MongoTemplate mongo) {
        this.mongo = mongo;
        var tasks = mongo.getCollection(COLLECTION);
        tasks.createIndex(com.mongodb.client.model.Indexes.ascending("status", "formId"));
        tasks.createIndex(com.mongodb.client.model.Indexes.ascending("processId"));
        tasks.createIndex(com.mongodb.client.model.Indexes.ascending("businessKey"));
        tasks.createIndex(com.mongodb.client.model.Indexes.ascending("stepExecutionId"));
    }

    private static FormExecution read(Document document) {
        return document == null ? null : JsonSerializer.pojoFromJson(document.getString("json"), FormExecution.class);
    }

    private static Document document(FormExecution task) {
        return new Document("_id", task.id()).append("json", JsonSerializer.toJson(task))
                .append("status", task.status() == null ? null : task.status().name())
                .append("formId", task.formId())
                .append("processId", task.processId())
                .append("businessKey", task.businessKey())
                .append("userId", task.userId())
                .append("stepExecutionId", task.stepExecutionId());
    }

    @Override
    public Optional<FormExecution> findById(String id) {
        return Optional.ofNullable(read(mongo.findById(id, Document.class, COLLECTION)));
    }

    @Override
    public String save(FormExecution execution) {
        mongo.save(document(execution), COLLECTION);
        return execution.id();
    }

    @Override
    public List<FormExecution> findAll() {
        return mongo.findAll(Document.class, COLLECTION).stream().map(MongoFormExecutionRepository::read).toList();
    }

    @Override
    public List<FormExecution> findByStepExecutionId(String stepExecutionId) {
        if (stepExecutionId == null) {
            return List.of();
        }
        return mongo.find(Query.query(Criteria.where("stepExecutionId").is(stepExecutionId)), Document.class, COLLECTION)
                .stream().map(MongoFormExecutionRepository::read).toList();
    }

    @Override
    public void deleteAllById(List<String> ids) {
        mongo.remove(Query.query(Criteria.where("_id").in(ids)), COLLECTION);
    }

    @Override
    public TaskPage search(TaskQuery query, TaskCaller caller, Collection<String> permittedFormIds) {
        var criteria = Criteria.where("status").in(query.statuses().stream().map(Enum::name).toList());
        if (permittedFormIds != null) {
            criteria = criteria.and("formId").in(permittedFormIds);
        }
        if (query.formId() != null) {
            criteria = permittedFormIds == null ? criteria.and("formId").is(query.formId())
                    : new Criteria().andOperator(criteria, Criteria.where("formId").is(query.formId()));
        }
        if (query.processId() != null) {
            criteria = criteria.and("processId").is(query.processId());
        }
        if (query.businessKey() != null) {
            criteria = criteria.and("businessKey").is(query.businessKey());
        }
        var now = TaskInboxOrder.nowUtc();
        var matching = mongo.find(Query.query(criteria), Document.class, COLLECTION).stream()
                .map(MongoFormExecutionRepository::read)
                .filter(task -> TaskVisibility.canSee(task, caller))
                .filter(task -> TaskVisibility.inScope(task, caller, query.scope()))
                .filter(task -> query.minPriority() == null || task.priorityOrDefault() >= query.minPriority())
                .filter(task -> query.overdue() == null || query.overdue() == task.isOverdue(now))
                .filter(task -> query.dueBefore() == null
                        || (task.dueDate() != null && task.dueDate().isBefore(query.dueBefore())))
                .filter(task -> query.matchesNamespace(task.namespace()))
                .sorted(TaskInboxOrder.comparator(query.sort()))
                .toList();
        var from = Math.min(matching.size(), query.page() * query.size());
        var to = Math.min(matching.size(), from + query.size());
        return new TaskPage(matching.subList(from, to), matching.size(), query.page(), query.size());
    }

    @Override
    public Optional<FormExecution> update(String taskId, java.util.function.UnaryOperator<FormExecution> change) {
        for (int attempt = 0; attempt < 50; attempt++) {
            var stored = mongo.findById(taskId, Document.class, COLLECTION);
            var task = read(stored);
            var changed = task == null ? null : change.apply(task);
            if (changed == null) {
                return Optional.empty();
            }
            // Conditional on the document as read, like a claim: any change in between makes this one retry.
            if (mongo.getCollection(COLLECTION).replaceOne(stored, document(changed)).getMatchedCount() > 0) {
                return Optional.of(changed);
            }
        }
        throw new java.util.ConcurrentModificationException("Task " + taskId + " kept changing while it was updated");
    }

    @Override
    public boolean claim(String taskId, String userId) {
        for (int attempt = 0; attempt < 50; attempt++) {
            var stored = mongo.findById(taskId, Document.class, COLLECTION);
            var task = read(stored);
            if (task == null || task.isAssigned() || !task.isOpen()) {
                return false;
            }
            var claimed = task.withUserId(userId).withStatus(FormExecutionStatus.ASSIGNED);
            // Conditional on the document as read: a concurrent claim (or any change) makes this one retry.
            if (mongo.getCollection(COLLECTION).replaceOne(stored, document(claimed)).getMatchedCount() > 0) {
                return true;
            }
        }
        return false;
    }
}
