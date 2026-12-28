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
import io.mateu.workflow.infra.out.shared.TaskSealing;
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

    /** Variables and answers are stored sealed when there is a key: see {@link TaskSealing}. */
    private io.mateu.workflow.crypto.VariableEncryption encryption = io.mateu.workflow.crypto.VariableEncryption.DISABLED;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void encryption(io.mateu.workflow.crypto.VariableEncryption encryption) {
        this.encryption = encryption == null ? io.mateu.workflow.crypto.VariableEncryption.DISABLED : encryption;
    }

    private FormExecution read(Document document) {
        return document == null ? null
                : TaskSealing.open(JsonSerializer.pojoFromJson(document.getString("json"), FormExecution.class), encryption);
    }

    private Document document(FormExecution task) {
        return new Document("_id", task.id())
                .append("json", JsonSerializer.toJson(TaskSealing.seal(task, encryption)))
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
    public boolean create(FormExecution task) {
        try {
            mongo.insert(document(task), COLLECTION);
            return true;
        } catch (org.springframework.dao.DuplicateKeyException alreadyThere) {
            return false;
        }
    }

    @Override
    public List<FormExecution> findAll() {
        return mongo.findAll(Document.class, COLLECTION).stream().map(this::read).toList();
    }

    @Override
    public List<FormExecution> findByStepExecutionId(String stepExecutionId) {
        if (stepExecutionId == null) {
            return List.of();
        }
        return mongo.find(Query.query(Criteria.where("stepExecutionId").is(stepExecutionId)), Document.class, COLLECTION)
                .stream().map(this::read).toList();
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
                .map(this::read)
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
        return inTurn(taskId, () -> {
            var contention = new Contention(taskId);
            while (true) {
                var stored = mongo.findById(taskId, Document.class, COLLECTION);
                var task = read(stored);
                var changed = task == null ? null : change.apply(task);
                if (changed == null) {
                    return Optional.empty();
                }
                // Conditional on the document as read, like a claim: a change in between makes this one read again.
                if (replace(stored, changed)) {
                    return Optional.of(changed);
                }
                contention.lost();
            }
        });
    }

    @Override
    public boolean claim(String taskId, String userId) {
        return inTurn(taskId, () -> {
            var contention = new Contention(taskId);
            while (true) {
                var stored = mongo.findById(taskId, Document.class, COLLECTION);
                var task = read(stored);
                if (task == null || task.isAssigned() || !task.isOpen()) {
                    return false;
                }
                // Conditional on the document as read: a concurrent claim (or any change) makes this one read again.
                if (replace(stored, task.withUserId(userId).withStatus(FormExecutionStatus.ASSIGNED))) {
                    return true;
                }
                contention.lost();
            }
        });
    }

    private boolean replace(Document stored, FormExecution changed) {
        return mongo.getCollection(COLLECTION).replaceOne(stored, document(changed)).getMatchedCount() > 0;
    }

    /*
     * Why writers take turns. Every write is conditional on the document as its writer read it, so of two
     * writers at once one loses and reads again. Racing freely, the writer that has just won gets the new
     * state back first and tends to win the next round too, so under a burst a writer could lose every round
     * until it ran out of attempts ("kept changing", or a claim reported taken while it was still open).
     * Writers in this engine therefore queue, in arrival order, on the task they write; the conditional write
     * only has to settle what other engines do, and against those a loser waits a short, random, growing
     * moment before reading again, which takes away the winner's head start.
     */

    private static final int STRIPES = 64;
    private final java.util.concurrent.locks.ReentrantLock[] turns = java.util.stream.IntStream.range(0, STRIPES)
            .mapToObj(i -> new java.util.concurrent.locks.ReentrantLock(true))
            .toArray(java.util.concurrent.locks.ReentrantLock[]::new);

    private <T> T inTurn(String taskId, java.util.function.Supplier<T> work) {
        var turn = turns[Math.floorMod(java.util.Objects.hashCode(taskId), STRIPES)];
        turn.lock();
        try {
            return work.get();
        } finally {
            turn.unlock();
        }
    }

    /** Writes lost to other engines: a jittered, growing pause, and a give-up only after a long stretch of them. */
    static final class Contention {
        static final java.time.Duration GIVE_UP_AFTER = java.time.Duration.ofSeconds(30);
        private final String taskId;
        private final long deadline = System.nanoTime() + GIVE_UP_AFTER.toNanos();
        private int lost;

        Contention(String taskId) {
            this.taskId = taskId;
        }

        void lost() {
            if (System.nanoTime() - deadline > 0) {
                throw new java.util.ConcurrentModificationException(
                        "Task " + taskId + " kept changing while it was updated (" + lost + " writes lost)");
            }
            var ceiling = 1L << Math.min(++lost, 6); // 2, 4 … 64 ms
            try {
                Thread.sleep(java.util.concurrent.ThreadLocalRandom.current().nextLong(ceiling + 1));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new java.util.ConcurrentModificationException("Interrupted while updating task " + taskId);
            }
        }
    }
}
