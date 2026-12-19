package io.mateu.workflow.infra.out.persistence;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface FormExecutionEntityRepository extends JpaRepository<FormExecutionEntity, String>,
        org.springframework.data.jpa.repository.JpaSpecificationExecutor<FormExecutionEntity> {

    interface TaskSummary {
        String getId();
        String getFormId();
        String getProcessId();
        String getUserId();
        String getStatus();
    }

    @Query("""
            SELECT f FROM FormExecutionEntity f
            WHERE f.status IN :statusNames AND (f.userId IS NULL OR f.userId = '' OR f.userId = :userId)
            """)
    Page<FormExecutionEntity> findByStatusAndUser(
            @Param("statusNames") List<String> statusNames,
            @Param("userId") String userId,
            Pageable pageable
    );

    /**
     * The same page, narrowed to the forms this person may work on (see {@code TaskAuthorization}).
     * A separate method rather than a nullable parameter on the one above, because "no restriction"
     * and "restricted to nothing" are opposite answers and a null collection in an {@code IN} would
     * quietly mean the wrong one. Callers with an empty set must not call this at all — they have
     * nothing to look for.
     */
    @Query("""
            SELECT f FROM FormExecutionEntity f
            WHERE f.status IN :statusNames AND (f.userId IS NULL OR f.userId = '' OR f.userId = :userId)
              AND f.formId IN :formIds
            """)
    Page<FormExecutionEntity> findByStatusAndUserAndForms(
            @Param("statusNames") List<String> statusNames,
            @Param("userId") String userId,
            @Param("formIds") java.util.Collection<String> formIds,
            Pageable pageable
    );

    List<FormExecutionEntity> findByStatus(String status);

    /**
     * The same page {@code findByStatusAndUser} returns, without narrowing by user — for reading
     * what the forms on a page declare rather than for showing anything. Passing a null user to
     * that one would silently drop every claimed task, since {@code f.userId = :userId} is never
     * true for null.
     */
    Page<FormExecutionEntity> findByStatusIn(List<String> statusNames, Pageable pageable);

    // Projection: leaves out the variables/values TEXT columns, which can be large
    @Query("""
            SELECT f.id AS id, f.formId AS formId, f.processId AS processId, f.userId AS userId, f.status AS status
            FROM FormExecutionEntity f
            WHERE f.status IN :statusNames AND (f.userId IS NULL OR f.userId = '' OR f.userId = :userId)
            """)
    Page<TaskSummary> findTaskSummariesByStatusAndUser(
            @Param("statusNames") List<String> statusNames,
            @Param("userId") String userId,
            Pageable pageable
    );

    /** {@link #findTaskSummariesByStatusAndUser} narrowed to the forms this person may work on. */
    @Query("""
            SELECT f.id AS id, f.formId AS formId, f.processId AS processId, f.userId AS userId, f.status AS status
            FROM FormExecutionEntity f
            WHERE f.status IN :statusNames AND (f.userId IS NULL OR f.userId = '' OR f.userId = :userId)
              AND f.formId IN :formIds
            """)
    Page<TaskSummary> findTaskSummariesByStatusAndUserAndForms(
            @Param("statusNames") List<String> statusNames,
            @Param("userId") String userId,
            @Param("formIds") java.util.Collection<String> formIds,
            Pageable pageable
    );

    // The userId guard makes claiming atomic: tasks already assigned to another user are skipped
    @Modifying(clearAutomatically = true)
    @Query("""
            UPDATE FormExecutionEntity f SET f.userId = :userId
            WHERE f.id IN :ids AND (f.userId IS NULL OR f.userId = '' OR f.userId = :userId)
            """)
    int claim(@Param("ids") List<String> ids, @Param("userId") String userId);

    List<FormExecutionEntity> findByStepExecutionId(String stepExecutionId);

    /**
     * The task's row, locked until the transaction ends ({@code SELECT … FOR UPDATE}): what makes a
     * read-then-write of a task one step ({@code FormExecutionDBRepository#update}). A claim — a single
     * UPDATE of the same row — waits for it too.
     */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT f FROM FormExecutionEntity f WHERE f.id = :id")
    java.util.Optional<FormExecutionEntity> findByIdForUpdate(@Param("id") String id);

    /**
     * Replaces the task's row with what {@code change} makes of it — null leaves it alone — in one
     * transaction, the row locked from the read to the write. No version column to migrate: of two
     * writers, the second waits and decides on what the first wrote.
     */
    @org.springframework.transaction.annotation.Transactional
    default void updateLocked(String id, java.util.function.UnaryOperator<FormExecutionEntity> change) {
        findByIdForUpdate(id).map(change).ifPresent(this::save);
    }

    /**
     * Gives one open task nobody holds to {@code userId}, in one statement: the guard is the claim,
     * so two people claiming the same task at once cannot both get it.
     */
    @org.springframework.transaction.annotation.Transactional
    @Modifying(clearAutomatically = true)
    @Query("""
            UPDATE FormExecutionEntity f SET f.userId = :userId, f.status = 'ASSIGNED'
            WHERE f.id = :id AND (f.userId IS NULL OR f.userId = '') AND f.status IN ('PENDING', 'ASSIGNED')
            """)
    int claimOne(@Param("id") String id, @Param("userId") String userId);

}
