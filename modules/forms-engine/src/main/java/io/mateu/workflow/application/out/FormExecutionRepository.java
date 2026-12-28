package io.mateu.workflow.application.out;

import io.mateu.uidl.interfaces.CrudStore;
import io.mateu.workflow.domain.FormExecution;
import io.mateu.workflow.domain.TaskCaller;
import io.mateu.workflow.domain.TaskPage;
import io.mateu.workflow.domain.TaskQuery;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;

public interface FormExecutionRepository extends CrudStore<FormExecution> {

    /** The tasks a USER_TASK's step execution created — one per dispatch of it. */
    default List<FormExecution> findByStepExecutionId(String stepExecutionId) {
        return findAll().stream()
                .filter(task -> stepExecutionId != null && stepExecutionId.equals(task.stepExecutionId()))
                .toList();
    }

    /**
     * Stores a new task unless there is one with its id already, which is left as it is — atomically: of two
     * nodes storing the same task at once, one does.
     *
     * @return whether this call stored it
     */
    default boolean create(FormExecution task) {
        // For a store that offers nothing better: look, then write.
        if (findById(task.id()).isPresent()) {
            return false;
        }
        save(task);
        return true;
    }

    /**
     * One page of the tasks {@code query} asks for that {@code caller} may see (see
     * {@code TaskVisibility}), narrowed to {@code permittedFormIds} when that is not null — the forms
     * the caller's roles and scopes allow (null: no such restriction; empty: none at all).
     */
    TaskPage search(TaskQuery query, TaskCaller caller, Collection<String> permittedFormIds);

    /**
     * Gives the task to {@code userId} if nobody holds it — atomically: of two people claiming the same
     * task at once, one gets it and the other is told no. The task becomes ASSIGNED.
     *
     * @return whether this call claimed it
     */
    boolean claim(String taskId, String userId);

    /**
     * Changes a task as it is stored <em>now</em>, atomically: {@code change} receives the task read afresh
     * and returns what to store in its place, or null to leave it as it is — and nothing else written
     * through this method or {@link #claim} comes in between. What every transition of a task goes through
     * (complete, cancel, release, reassign, escalate): each decides on the task's current state, so a
     * completion and an escalation arriving together cannot overwrite one another with what they read
     * earlier.
     *
     * <p>{@code change} must be free of side effects: a store may call it more than once.
     *
     * @return the task as written; empty when there is no such task or {@code change} left it alone
     */
    default Optional<FormExecution> update(String taskId, UnaryOperator<FormExecution> change) {
        // For a store that offers nothing better: read, then write.
        var changed = findById(taskId).map(change);
        changed.ifPresent(this::save);
        return changed;
    }
}
