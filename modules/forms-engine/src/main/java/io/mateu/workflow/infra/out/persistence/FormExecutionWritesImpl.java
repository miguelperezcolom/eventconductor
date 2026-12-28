package io.mateu.workflow.infra.out.persistence;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaContext;
import org.springframework.transaction.annotation.Transactional;

import java.util.function.UnaryOperator;

/** Found by Spring Data by its name. */
public class FormExecutionWritesImpl implements FormExecutionWrites {

    private final EntityManager entityManager;

    public FormExecutionWritesImpl(JpaContext context) {
        this.entityManager = context.getEntityManagerByManagedType(FormExecutionEntity.class);
    }

    @Override
    @Transactional
    public void updateLocked(String id, UnaryOperator<FormExecutionEntity> change) {
        // The query locks the row (and writes what this transaction still had to write), but a task this
        // persistence context read before — the same request, with open-in-view — comes back as it was then.
        // Reading it again, on the row now locked, is what makes it the task as it is stored.
        var locked = entityManager.createQuery("SELECT f FROM FormExecutionEntity f WHERE f.id = :id", FormExecutionEntity.class)
                .setParameter("id", id)
                .setLockMode(LockModeType.PESSIMISTIC_WRITE)
                .getResultStream().findFirst().orElse(null);
        if (locked == null) {
            return;
        }
        entityManager.refresh(locked, LockModeType.PESSIMISTIC_WRITE);
        var changed = change.apply(locked);
        if (changed != null) {
            entityManager.merge(changed);
        }
    }

    @Override
    @Transactional
    public boolean insertIfAbsent(FormExecutionEntity task) {
        if (entityManager.find(FormExecutionEntity.class, task.getId()) != null) {
            return false;
        }
        entityManager.persist(task);
        entityManager.flush();
        return true;
    }
}
