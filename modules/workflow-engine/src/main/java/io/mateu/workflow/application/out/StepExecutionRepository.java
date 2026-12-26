package io.mateu.workflow.application.out;

import io.mateu.workflow.paging.ServedPage;
import io.mateu.uidl.interfaces.CrudStore;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;

public interface StepExecutionRepository extends CrudStore<StepExecution> {

    /**
     * A process's step executions, by id.
     *
     * <p>By id rather than by aggregate, because the ORDER matters to the caller: this is a query,
     * and on JPA a query auto-flushes whatever writes are pending — including a pending version
     * bump on the very process being asked about. A caller that maps the aggregate BEFORE calling
     * this holds a version the flush then supersedes, and saving it afterwards fails optimistic
     * locking. Taking an id lets the caller run the query first and map the process after.
     */
    List<StepExecution> findByProcessId(String processId);

    /**
     * The step executions of several processes at once, by process id (each list in execution
     * order; a process with none is absent). For views that show a handful of child runs together —
     * the process graph's lanes — and must not ask once per child. The default asks once per
     * process, which is what an in-memory store does anyway; a database store answers in one query.
     */
    default java.util.Map<String, List<StepExecution>> findByProcessIds(java.util.Collection<String> processIds) {
        var result = new java.util.LinkedHashMap<String, List<StepExecution>>();
        if (processIds == null) return result;
        for (var id : new java.util.LinkedHashSet<>(processIds)) {
            var executions = findByProcessId(id);
            if (!executions.isEmpty()) result.put(id, executions);
        }
        return result;
    }

    /** Convenience for callers that hold the aggregate and are not about to save it. */
    default List<StepExecution> findByProcess(Process process) {
        return findByProcessId(process.id());
    }

    List<StepExecution> findPendingOrRunning();

    /**
     * Whether two threads that read an execution may be given the same instance: what one changes the other sees
     * before it is saved, so whoever decides on more than one execution has to read them under the process lock.
     */
    default boolean sharesInstances() {
        return false;
    }

    /**
     * Saves an execution that was read, and changed, without the process lock: only if nobody has saved it since, this
     * JVM included. A store that keeps a version on every row does that on any save.
     *
     * @throws org.springframework.dao.OptimisticLockingFailureException somebody did; worth doing again from a new read
     */
    default String saveIfUnchanged(StepExecution stepExecution) {
        return save(stepExecution);
    }

    /**
     * Drops whatever instances of these executions the store would hand out again: their caller changed them
     * and failed before writing them. Nothing to do for a store that reads a new instance every time, nor for
     * the memory store, whose instances are the data.
     */
    default void forget(java.util.Collection<String> ids) {
    }

    /**
     * The live (PENDING or RUNNING) step executions of a single process. Callers that already
     * know the process must use this instead of filtering {@link #findPendingOrRunning()} in
     * memory: that scan grows with the number of live steps across the whole system, and the
     * schedulers fan out one check per due process, so an in-memory filter turns a single scan
     * tick into one full table load per process it finds.
     */
    List<StepExecution> findPendingOrRunningByProcessId(String processId);

    /**
     * The live step executions whose materialised deadline has passed — the scheduler's whole
     * working set. Backed by an index on the deadline, so the cost tracks the work that is
     * actually due rather than the number of steps waiting, which is what makes long waits
     * (a TIMER pending for weeks) free between their start and their due moment.
     */
    List<StepExecution> findDue(LocalDateTime now);

    /**
     * The live step executions of ONE process whose materialised deadline has passed. Same index
     * as {@link #findDue(LocalDateTime)} but scoped to a process: the timeout/timer schedulers fan
     * out a per-process check when the global scan finds due work, and this lets that check load
     * only the steps actually due instead of every live step of the process (which then had to
     * deserialise each step's JSON just to recompute a deadline already materialised on the row).
     */
    List<StepExecution> findDueByProcessId(String processId, LocalDateTime now);

    /**
     * The AWAITING_RETRY steps of ONE process whose backoff deadline has passed — the ones ready to
     * be re-dispatched. Deliberately separate from {@link #findDueByProcessId(String, LocalDateTime)}
     * so the timeout path never sees a step that is only waiting to retry (its {@code startedAt} is
     * the failed attempt's, so a timeout check would wrongly expire it).
     */
    List<StepExecution> findDueRetriesByProcessId(String processId, LocalDateTime now);

    /**
     * The WAIT_FOR_MESSAGE steps subscribed to this message under this correlation key. A null
     * key matches nothing, which is how the fail-closed contract of an unevaluable correlation
     * expression survives being indexed.
     */
    List<StepExecution> findWaitingForMessage(String messageName, String correlationKey);

    /**
     * How many live steps are waiting on a worker, since before {@code startedBefore}, with no
     * deadline to fire — work nothing in the engine will ever look at again.
     *
     * <p>Steps whose waiting is unbounded by design are not counted: a USER_TASK waits for a
     * person, a WAIT_FOR_MESSAGE waits for a message that may never come, a PROCESS waits for its
     * child. Those have no deadline for the same reason the fallback timeout refuses to give them
     * one, and counting them turned this into a number that was never zero anywhere a human ever
     * approved anything.
     *
     * <p>This is the blind spot the deadline index creates. A step with a timeout is safe: the
     * scheduler finds it and the retry path recovers it. A step without one is invisible by
     * construction, so if its dispatch or its reply is lost the process stops, permanently, and
     * no metric, log or query in the engine says anything. On a four-hour run with a broker
     * outage in it, 3 356 processes ended that way and the only thing that noticed was a person
     * wondering why the drain had stopped.
     *
     * <p>Counting them does not fix them — see {@code workflow.default-step-timeout-ms} for
     * that — but a number that can be alerted on is the difference between a stuck process and a
     * silently stuck process.
     *
     * @return zero from implementations that cannot answer cheaply (memory); the caller only reports it
     */
    default long countStalled(LocalDateTime startedBefore) {
        return 0;
    }

    /**
     * One page of the step-execution listing, most recently started first. Filtering, ordering and
     * paging all belong to the store, for the same reason they do on
     * {@link ProcessRepository#searchSummaries}: this is the largest table the engine writes, and
     * the two columns a listing never shows (the step JSON and the variables) are most of it.
     *
     * <p>This default implementation is the in-memory one — the whole store is already in the heap
     * there. The JPA store overrides it with a real query.
     *
     * @param searchText matched against id, process id and step id, case-insensitively; null or
     *                   blank matches everything
     * @param onlyErrors keep only steps in {@link StepExecutionStatus#ERROR} or
     *                   {@link StepExecutionStatus#TIMEOUT}
     * @param page       zero-based page number
     * @param size       rows per page
     */
    /**
     * Every step execution belonging to a process created within the window, as the few fields
     * analytics reads. The window is on the <b>process</b>, because that is what analytics selects
     * by; the step's own timestamps are what it measures.
     *
     * <p>Analytics used to get these from {@link #findAll()}, once per workflow definition. On a
     * deployment with 345 564 step executions that was the engine's largest table loaded six times
     * over — step JSON, variables and all — for one page.
     */
    default List<StepExecutionAnalyticsRow> findAnalyticsRows(LocalDateTime processCreatedFrom,
                                                              LocalDateTime processCreatedTo) {
        // The window is deliberately not applied here. This store holds no processes, so it cannot
        // tell which ones were created inside it; returning a superset is correct because the
        // caller indexes these by process and only ever looks up processes already in the window.
        // The JPA store, which can join, narrows it properly.
        return findAll().stream()
                // A forEach container is not a run of its step — its iterations are (see
                // StepExecution#isRunOfItsStep); the JPA queries leave it out the same way.
                .filter(StepExecution::isRunOfItsStep)
                .map(StepExecutionAnalyticsRow::from)
                .toList();
    }

    /**
     * The analytics report's step half, already reduced — per definition and step: how many
     * executions ended in each status, the order the step ran in, and the duration distribution.
     * Scoped to step executions whose <b>process</b> was created inside the window, because that is
     * what the report selects by.
     *
     * <p>This default is the in-memory one, folding rows exactly as the service used to. The JPA
     * store overrides it with two {@code GROUP BY}s over a join, because there the alternative was
     * loading the engine's largest table to count it.
     */
    default AnalyticsAggregates.StepAggregates aggregateSteps(LocalDateTime from, LocalDateTime to) {
        var rows = findAnalyticsRows(from, to);
        var counts = new java.util.LinkedHashMap<String, Long>();
        var statuses = new java.util.LinkedHashMap<String, StepExecutionStatus>();
        var firstOrder = new java.util.LinkedHashMap<String, Long>();
        var durations = new java.util.LinkedHashMap<String, java.util.List<Long>>();
        for (var row : rows) {
            // Test runs are not analytics; their steps carry the run's private definition id.
            if (io.mateu.workflow.domain.aggregates.TestRunIds.isTestRun(row.definitionId())) continue;
            var stepKey = row.definitionId() + "\u0000" + row.stepId();
            var key = stepKey + "\u0000" + row.status();
            counts.merge(key, 1L, Long::sum);
            statuses.putIfAbsent(key, row.status());
            firstOrder.merge(stepKey, row.order(), Math::min);
            if (row.startedAt() != null && row.finishedAt() != null) {
                durations.computeIfAbsent(stepKey, k -> new java.util.ArrayList<>())
                        .add(java.time.Duration.between(row.startedAt(), row.finishedAt()).toNanos());
            }
        }
        var countRows = counts.entrySet().stream().map(e -> {
            var parts = e.getKey().split("\u0000", -1);
            return new AnalyticsAggregates.DefinitionStepCount(parts[0], parts[1],
                    statuses.get(e.getKey()), e.getValue(),
                    firstOrder.getOrDefault(parts[0] + "\u0000" + parts[1], 0L));
        }).toList();
        var durationRows = durations.entrySet().stream().map(e -> {
            var parts = e.getKey().split("\u0000", -1);
            return new AnalyticsAggregates.DefinitionStepDuration(parts[0], parts[1],
                    AnalyticsMath.aggregate(e.getValue()));
        }).toList();
        return new AnalyticsAggregates.StepAggregates(countRows, durationRows);
    }

    default StepExecutionSummaryPage searchSummaries(String searchText, boolean onlyErrors, int page, int size) {
        return searchSummaries(searchText, onlyErrors, page, size, null);
    }

    /**
     * The same, among the steps of processes of {@code definitionIds} only (null: of any) — what a caller who may
     * read only some is shown, counted and searched.
     */
    default StepExecutionSummaryPage searchSummaries(String searchText, boolean onlyErrors, int page, int size,
                                                     java.util.Set<String> definitionIds) {
        var needle = searchText == null ? "" : searchText.toLowerCase();
        var matching = findAll().stream()
                .filter(stepExecution -> !onlyErrors
                        || StepExecutionStatus.ERROR.equals(stepExecution.getStatus())
                        || StepExecutionStatus.TIMEOUT.equals(stepExecution.getStatus()))
                .filter(stepExecution -> definitionIds == null
                        || definitionIds.contains(stepExecution.getWorkflowDefinitionId()))
                .filter(stepExecution -> needle.isEmpty()
                        || searchableText(stepExecution).toLowerCase().contains(needle))
                .sorted(Comparator.comparing(StepExecution::getStartedAt,
                        Comparator.nullsLast(Comparator.<LocalDateTime>reverseOrder())))
                .toList();
        var served = ServedPage.of(page, size, matching.size());
        var content = matching.stream()
                .skip(served.offset())
                .limit(served.size())
                .map(StepExecutionSummary::from)
                .toList();
        return new StepExecutionSummaryPage(content, matching.size(), served.number(), served.size());
    }

    private static String searchableText(StepExecution stepExecution) {
        return stepExecution.id() + " " + stepExecution.getProcessId() + " " + stepExecution.getStepId();
    }


    /**
     * How many processes of a definition are stopped at each step, keyed by that step's id.
     *
     * <p>"Stopped" means RUNNING with no live step execution at all: the last step completed, no
     * successor became eligible, and there is nothing waiting on a worker. The process is counted
     * at the step it last finished, because that is where it is on the graph.
     *
     * <p>This exists because such a process appears nowhere. {@code findPendingOrRunning} is what
     * the graph's counts and heatmap are built from, and by definition it cannot see a process with
     * no live step — so the one that most needs looking at is the one the picture leaves out.
     *
     * @return empty from implementations that cannot answer cheaply; the caller only decorates
     */
    default java.util.Map<String, Integer> countStoppedByStep(String workflowDefinitionId) {
        return java.util.Map.of();
    }

}
