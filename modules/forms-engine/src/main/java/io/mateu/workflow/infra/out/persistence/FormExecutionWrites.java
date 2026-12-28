package io.mateu.workflow.infra.out.persistence;

import java.util.function.UnaryOperator;

/** The writes of a task that need the persistence context itself; part of {@link FormExecutionEntityRepository}. */
public interface FormExecutionWrites {

    /**
     * Replaces the task's row with what {@code change} makes of it — null leaves it alone — in one
     * transaction, the row locked from the read to the write. No version column to migrate: of two
     * writers, the second waits and decides on what the first wrote.
     */
    void updateLocked(String id, UnaryOperator<FormExecutionEntity> change);

    /**
     * Stores a new row, unless there is one with its id.
     *
     * @return whether it was stored
     * @throws org.springframework.dao.DataIntegrityViolationException when another node stored it at the same time
     */
    boolean insertIfAbsent(FormExecutionEntity task);
}
