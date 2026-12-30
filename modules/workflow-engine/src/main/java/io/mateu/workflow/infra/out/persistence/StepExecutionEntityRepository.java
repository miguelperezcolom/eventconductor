package io.mateu.workflow.infra.out.persistence;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;

public interface StepExecutionEntityRepository extends JpaRepository<StepExecutionEntity, String> {
    List<StepExecutionEntity> findAllByProcessIdOrderByOrder(String processId);
    List<StepExecutionEntity> findAllByProcessIdInOrderByOrder(java.util.Collection<String> processIds);
    List<StepExecutionEntity> findAllByStatusIn(List<String> statuses);

    /**
     * The steps of one process in these statuses. The {@code coalesce} changes nothing in the answer: it keeps the
     * database from using {@code idx_step_exec_status} here. Live steps are so few among the finished ones that
     * PostgreSQL's statistics often do not show any, and then it reads every live step of the database, and the
     * entries of those that finished since the last vacuum, to find those of one process: 56 ms instead of 0.1,
     * measured with 2.4 million steps, coming and going with each ANALYZE. A process has few steps; its id is enough.
     */
    @Query("select s from StepExecutionEntity s where s.processId = :processId and coalesce(s.status, '') in :statuses")
    List<StepExecutionEntity> findAllByProcessIdAndStatusIn(@Param("processId") String processId,
                                                            @Param("statuses") List<String> statuses);
    List<StepExecutionEntity> findAllByStatusInAndDeadlineAtLessThanEqual(List<String> statuses, LocalDateTime deadline);

    /** As above, for the ones that are due. */
    @Query("""
            select s from StepExecutionEntity s where s.processId = :processId
              and coalesce(s.status, '') in :statuses and s.deadlineAt <= :deadline
            """)
    List<StepExecutionEntity> findAllByProcessIdAndStatusInAndDeadlineAtLessThanEqual(@Param("processId") String processId,
                                                                                    @Param("statuses") List<String> statuses,
                                                                                    @Param("deadline") LocalDateTime deadline);

    List<StepExecutionEntity> findAllByStatusAndAwaitingMessageNameAndAwaitingCorrelationKey(String status, String messageName, String correlationKey);

    /**
     * Live steps with no deadline, waiting since before the given moment, <b>of the kinds for
     * which that is a fault</b>. Served by {@code idx_step_exec_status}, and it counts rather than
     * loads: the answer is a number for a gauge, and the whole point of the query is that the set
     * it counts may be large.
     *
     * <p>The type filter is what makes the number mean anything. Without it this counted every
     * USER_TASK and WAIT_FOR_MESSAGE in the system, because those have no deadline for the best of
     * reasons — a person takes days, a message catch waits indefinitely, and
     * {@code StepTimeoutDefaults} refuses to invent a deadline for either. So any deployment with
     * human tasks reported a permanently non-zero "work that will never finish", once a minute, on
     * every pod. The gauge documented as the one to alert on could not be alerted on.
     *
     * <p>ACTION and RULE are the machine work: a request went to a worker and an answer is owed.
     * Exactly the two types the fallback deadline is applied to, and for the same reason. A null
     * type is a row written before the column existed and is counted, because the alternative is
     * silence about the steps most likely to be stuck — the ones already in flight through an
     * upgrade. Those age out as their processes finish.
     *
     * <p>A forEach container is left out: it owes nothing itself — its iterations, which are counted,
     * are the work — and it has no deadline by design.
     */
    @Query("""
            select count(s) from StepExecutionEntity s
            where s.status in :statuses
              and s.deadlineAt is null
              and s.startedAt < :startedBefore
              and (s.stepType in :types or s.stepType is null)
              and not (s.parentExecutionId is null and s.scopeJson is not null)
            """)
    long countStalled(@Param("statuses") List<String> statuses,
                      @Param("startedBefore") LocalDateTime startedBefore,
                      @Param("types") List<String> types);

    /**
     * One page of the step-execution listing. Selects only the columns the listing paints — never
     * {@code step_json} or {@code variables}, which are the bulk of the table — and filters, orders
     * and pages in the database.
     *
     * <p>{@code :pattern} is a pre-lowercased LIKE pattern from {@code LikePattern} (the
     * text escaped, hence {@code escape '!'}) or null for "no
     * text filter". {@code :onlyErrors} spells out the two failure statuses as literals — the same
     * shorthand the process listing uses for {@code 'ERROR'} — so the planner sees a plain
     * predicate over an indexed column.
     */
    @Query(value = """
            select s.id as id, s.processId as processId, s.stepId as stepId, s.status as status,
                   s.startedAt as startedAt, s.attemptCount as attemptCount
            from StepExecutionEntity s
            where (:onlyErrors = false or s.status in ('ERROR', 'TIMEOUT'))
              and (:pattern is null
                   or lower(concat(s.id, ' ', coalesce(s.processId, ''), ' ', coalesce(s.stepId, ''))) like :pattern escape '!')
              and (:anyDefinition = true or s.workflowDefinitionId in :definitionIds)
            order by s.startedAt desc nulls last, s.id desc
            """)
    List<StepExecutionSummaryView> searchSummaries(@Param("onlyErrors") boolean onlyErrors,
                                                   @Param("pattern") String pattern,
                                                   @Param("anyDefinition") boolean anyDefinition,
                                                   @Param("definitionIds") java.util.Collection<String> definitionIds,
                                                   Pageable pageable);

    /** How many step executions the same filter matches — see {@code ProcessEntityRepository}. */
    @Query("""
            select count(s)
            from StepExecutionEntity s
            where (:onlyErrors = false or s.status in ('ERROR', 'TIMEOUT'))
              and (:pattern is null
                   or lower(concat(s.id, ' ', coalesce(s.processId, ''), ' ', coalesce(s.stepId, ''))) like :pattern escape '!')
              and (:anyDefinition = true or s.workflowDefinitionId in :definitionIds)
            """)
    long countSummaries(@Param("onlyErrors") boolean onlyErrors, @Param("pattern") String pattern,
                        @Param("anyDefinition") boolean anyDefinition,
                        @Param("definitionIds") java.util.Collection<String> definitionIds);

    /**
     * Every step execution whose process was created inside the window, as the columns analytics
     * reads. Joined to the process rather than filtered on the step's own
     * {@code workflowDefinitionId}, because the window analytics selects by is the process's
     * creation time, not the step's.
     */
    @Query("""
            select s.processId as processId, s.workflowDefinitionId as definitionId,
                   s.stepId as stepId, s.status as status,
                   s.order as order, s.startedAt as startedAt, s.finishedAt as finishedAt
            from StepExecutionEntity s
            join ProcessEntity p on p.id = s.processId
            where p.created is not null
              and p.testRun = false
              and (cast(:createdFrom as LocalDateTime) is null or p.created >= :createdFrom)
              and (cast(:createdTo as LocalDateTime) is null or p.created <= :createdTo)
              and not (s.parentExecutionId is null and s.scopeJson is not null)
            """)
    List<StepExecutionAnalyticsView> findAnalyticsRows(@Param("createdFrom") LocalDateTime createdFrom,
                                                       @Param("createdTo") LocalDateTime createdTo);

    /**
     * Analytics' step counts, per definition, step and status, for step executions whose
     * <b>process</b> was created inside the window — joined for the window, grouped by the step's
     * own definition id.
     *
     * <p>{@code min(s.order)} rides along because it is what the report lists steps by: flow order,
     * as the engine ran them.
     */
    @Query("""
            select s.workflowDefinitionId as definitionId, s.stepId as stepId, s.status as status,
                   count(s) as count, min(s.order) as firstOrder
            from StepExecutionEntity s
            join ProcessEntity p on p.id = s.processId
            where p.created is not null
              and p.testRun = false
              and (cast(:createdFrom as LocalDateTime) is null or p.created >= :createdFrom)
              and (cast(:createdTo as LocalDateTime) is null or p.created <= :createdTo)
              and not (s.parentExecutionId is null and s.scopeJson is not null)
            group by s.workflowDefinitionId, s.stepId, s.status
            """)
    List<StepCountView> aggregateStepCounts(@Param("createdFrom") LocalDateTime createdFrom,
                                            @Param("createdTo") LocalDateTime createdTo);

    /** How long each step's finished executions took — see {@code ProcessEntityRepository} on the units. */
    @Query("""
            select s.workflowDefinitionId as definitionId, s.stepId as stepId,
                   count(s) as samples,
                   sum(timestampdiff(nanosecond, s.startedAt, s.finishedAt)) as totalNanos,
                   percentile_disc(0.95) within group (
                       order by timestampdiff(nanosecond, s.startedAt, s.finishedAt)
                   ) as p95Nanos
            from StepExecutionEntity s
            join ProcessEntity p on p.id = s.processId
            where p.created is not null
              and p.testRun = false
              and s.startedAt is not null and s.finishedAt is not null
              and not (s.parentExecutionId is null and s.scopeJson is not null)
              and (cast(:createdFrom as LocalDateTime) is null or p.created >= :createdFrom)
              and (cast(:createdTo as LocalDateTime) is null or p.created <= :createdTo)
            group by s.workflowDefinitionId, s.stepId
            """)
    List<StepDurationView> aggregateStepDurations(@Param("createdFrom") LocalDateTime createdFrom,
                                                  @Param("createdTo") LocalDateTime createdTo);

    /**
     * The same two aggregates with no window, and therefore with no join.
     *
     * <p>The join exists only to reach {@code p.created} for the window. With no window it filters
     * nothing — measured on the reference deployment, zero step executions have no process and zero
     * processes have a null {@code created} — and it costs a third of the query: 4 521 ms with it,
     * 2 993 ms without, over 2 714 697 rows.
     *
     * <p>Two queries rather than one with a conditional join, because JPQL has no way to drop a
     * join at runtime and the alternative — a criteria builder — would hide the shape of the two
     * plans that actually run.
     */
    @Query("""
            select s.workflowDefinitionId as definitionId, s.stepId as stepId, s.status as status,
                   count(s) as count, min(s.order) as firstOrder
            from StepExecutionEntity s
            where not (s.parentExecutionId is null and s.scopeJson is not null)
            group by s.workflowDefinitionId, s.stepId, s.status
            """)
    List<StepCountView> aggregateStepCountsAllTime();

    @Query("""
            select s.workflowDefinitionId as definitionId, s.stepId as stepId,
                   count(s) as samples,
                   sum(timestampdiff(nanosecond, s.startedAt, s.finishedAt)) as totalNanos,
                   percentile_disc(0.95) within group (
                       order by timestampdiff(nanosecond, s.startedAt, s.finishedAt)
                   ) as p95Nanos
            from StepExecutionEntity s
            where s.startedAt is not null and s.finishedAt is not null
              and not (s.parentExecutionId is null and s.scopeJson is not null)
            group by s.workflowDefinitionId, s.stepId
            """)
    List<StepDurationView> aggregateStepDurationsAllTime();

    /** Projection for {@link #aggregateStepCounts}. */
    interface StepCountView {
        String getDefinitionId();
        String getStepId();
        String getStatus();
        long getCount();
        long getFirstOrder();
    }

    /** Projection for {@link #aggregateStepDurations}. */
    interface StepDurationView {
        String getDefinitionId();
        String getStepId();
        long getSamples();
        Long getTotalNanos();
        Long getP95Nanos();
    }

    /** Projection backing {@link #findAnalyticsRows} — no step JSON, no variables. */
    interface StepExecutionAnalyticsView {
        String getProcessId();
        String getDefinitionId();
        String getStepId();
        String getStatus();
        long getOrder();
        LocalDateTime getStartedAt();
        LocalDateTime getFinishedAt();
    }

    /** Projection backing {@link #searchSummaries} — the listing columns and nothing else. */
    interface StepExecutionSummaryView {
        String getId();
        String getProcessId();
        String getStepId();
        String getStatus();
        LocalDateTime getStartedAt();
        int getAttemptCount();
    }

    /**
     * Per step, how many of this definition's processes are stopped there — RUNNING, nothing live,
     * counted at the step they last finished. See {@code StepExecutionRepository#countStoppedByStep}.
     *
     * <p>Bounded by the RUNNING processes of one definition, not by the table: the {@code exists}
     * on status is what keeps it off the 2.7-million-row scan, and it runs when a definition is
     * opened rather than on any hot path.
     */
    @Query("""
            select se.stepId as stepId, count(distinct se.processId) as count
            from StepExecutionEntity se
            where se.workflowDefinitionId = :definitionId
              and se.finishedAt is not null
              and se.finishedAt = (
                  select max(x.finishedAt) from StepExecutionEntity x where x.processId = se.processId
              )
              and exists (
                  select 1 from ProcessEntity p where p.id = se.processId and p.status = 'RUNNING'
              )
              and not exists (
                  select 1 from StepExecutionEntity y
                  where y.processId = se.processId and y.status in ('PENDING', 'RUNNING')
              )
            group by se.stepId
            """)
    List<StoppedStepCountView> countStoppedByStep(@Param("definitionId") String definitionId);

    /**
     * Projection for {@link #countStoppedByStep}. Its own rather than the wider {@code
     * StepCountView}: a projection interface whose accessors the query does not select fails at
     * runtime, not at compile time.
     */
    interface StoppedStepCountView {
        String getStepId();
        long getCount();
    }


    /**
     * The failed steps (ERROR, TIMEOUT) of the failed processes (ERROR), newest failure first — the rows
     * the incidents view groups. A join from {@code idx_process_status} into
     * {@code idx_step_exec_process_status}; the definition filter is a flag rather than
     * {@code (:id is null or …)}, which is not portable.
     */
    @Query("""
            select s.id as stepExecutionId, s.processId as processId, coalesce(p.businessKey, p.releasedBusinessKey) as businessKey,
                   s.workflowDefinitionId as definitionId, s.stepId as stepId, s.status as status,
                   s.finishedAt as finishedAt
            from StepExecutionEntity s
            join ProcessEntity p on p.id = s.processId
            where p.status = 'ERROR'
              and s.status in ('ERROR', 'TIMEOUT')
              and s.parentExecutionId is null
              and (s.superseded is null or s.superseded = false)
              and (:anyDefinition = true or s.workflowDefinitionId = :definitionId)
            order by s.finishedAt desc nulls last, s.id
            """)
    List<FailedStepView> findFailedStepsOfFailedProcesses(@Param("anyDefinition") boolean anyDefinition,
                                                          @Param("definitionId") String definitionId,
                                                          org.springframework.data.domain.Pageable page);

    interface FailedStepView {
        String getStepExecutionId();

        String getProcessId();

        String getBusinessKey();

        String getDefinitionId();

        String getStepId();

        String getStatus();

        java.time.LocalDateTime getFinishedAt();
    }
}
