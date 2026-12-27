package io.mateu.workflow.infra.out.persistence;

import io.mateu.workflow.application.out.AnalyticsAggregates;
import io.mateu.workflow.application.out.StepExecutionAnalyticsRow;
import io.mateu.workflow.paging.ServedPage;
import io.mateu.workflow.application.out.StepExecutionRepository;
import io.mateu.workflow.application.out.StepExecutionSummary;
import io.mateu.workflow.application.out.StepExecutionSummaryPage;
import io.mateu.workflow.domain.aggregates.*;
import io.mateu.workflow.domain.aggregates.Process;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static io.mateu.workflow.domain.aggregates.StepExecutionStatus.AWAITING_RETRY;
import static io.mateu.workflow.domain.aggregates.StepExecutionStatus.PENDING;
import static io.mateu.workflow.domain.aggregates.StepExecutionStatus.RUNNING;

import static io.mateu.core.infra.JsonSerializer.listFromJson;
import static io.mateu.core.infra.JsonSerializer.toJson;

@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "jpa")
@RequiredArgsConstructor
public class StepExecutionDBRepository implements StepExecutionRepository {

    final StepExecutionEntityRepository stepExecutionEntityRepository;
    final OutboxMessageEntityRepository outboxMessageEntityRepository;
    final io.mateu.workflow.application.out.WorkflowTracing workflowTracing;
    final io.mateu.workflow.infra.out.async.OutboxSignal outboxSignal;
    // Present only when the read model is switched on (workflow.analytics.rollup=true); empty
    // otherwise, and then aggregateSteps falls through to the GROUP BY below unchanged.
    final org.springframework.beans.factory.ObjectProvider<
            io.mateu.workflow.application.out.RollupAnalyticsPort> rollupAnalytics;

    /** Seals the sensitive variables of a step's row and of the events it emits; opens them on the way back. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    final io.mateu.workflow.application.services.VariableProtection protection;

    private io.mateu.workflow.application.services.VariableProtection protection() {
        return protection == null ? io.mateu.workflow.application.services.VariableProtection.none() : protection;
    }

    @Override
    public Optional<StepExecution> findById(String id) {
        return stepExecutionEntityRepository.findById(id).map(this::map);
    }

    /**
     * For the queries over several processes: one whose values cannot be opened is listed with them still sealed
     * (a view shows them masked) instead of failing the whole query. Whoever acts on it reads it by its id.
     */
    private StepExecution listed(StepExecutionEntity entity) {
        return map(entity, protection().toShow());
    }

    private StepExecution map(StepExecutionEntity entity) {
        return map(entity, protection());
    }

    private StepExecution map(StepExecutionEntity entity, io.mateu.workflow.application.services.VariableProtection protection) {
        if (io.mateu.workflow.crypto.SensitivePayloads.containsSealed(entity.getVariables())) {
            protection.policies().sealedValueSeen(entity.getProcessId());
        }
        return new StepExecution(
                entity.getId(),
                entity.getProcessId(),
                entity.getWorkflowDefinitionId(),
                entity.getStepId(),
                entity.getStepJson(),
                protection.variablesFromJson(entity.getVariables()),
                StepExecutionStatus.valueOf(entity.getStatus()),
                entity.getWorkerId(),
                entity.getOrder(),
                entity.getStartedAt(),
                entity.getFinishedAt(),
                entity.getAttemptCount(),
                entity.getDeadlineAt(),
                entity.getAwaitingMessageName(),
                EmptyKey.fromColumn(entity.getAwaitingCorrelationKey()),
                entity.getVersion(),
                entity.getInjectedByStepExecutionId(),
                entity.getInvocationId(), protection.openBlob(entity.getAgentRequest()), entity.getAgentHoldReason(), entity.getLastAgentStateSequence(), entity.isFailureNonRetryable(),
                entity.getDispatchCount() == null ? 0 : entity.getDispatchCount(),
                // Loops and forEach (V47): rows written before read as the first pass of an ordinary step.
                entity.getIteration() == null ? 0 : entity.getIteration(),
                Boolean.TRUE.equals(entity.getSuperseded()),
                entity.getLoopDecision(),
                entity.getParentExecutionId(),
                entity.getItemIndex(),
                protection.openBlob(entity.getScopeJson()),
                protection.openBlob(entity.getOutputJson()),
                // A label is made from the item, which may be sensitive: sealed like the scope.
                protection.label(entity.getItemLabel(), entity.getStepJson(), entity.getProcessId()),
                entity.getActor()
        );
    }

    /**
     * The row and the outbox rows of its events commit together: in one transaction of its own, or the
     * caller's when there is one. Saved one after the other with nothing around them (a start through the
     * API), a database that went away in between left the row without its events. For a new process that
     * meant PENDING forever, with nothing to drive it. Found by the pre-2.53 chaos campaign.
     *
     * <p>Programmatic, not {@code @Transactional}: a proxy of this class breaks the admin UI, which handles
     * the repository by its fields. Not final, and so not one of the fields the UI treats as injected: an
     * instance the UI rebuilt has none, and saves as it always did.
     */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private transient org.springframework.transaction.support.TransactionTemplate rowWithItsEvents;

    @org.springframework.beans.factory.annotation.Autowired
    void rowWithItsEvents(org.springframework.beans.factory.ObjectProvider<org.springframework.transaction.PlatformTransactionManager> manager) {
        var unique = manager.getIfUnique();
        this.rowWithItsEvents = unique == null ? null : new org.springframework.transaction.support.TransactionTemplate(unique);
    }

    /** Not final either, for the same reason: an empty correlation key needs a stand-in on Oracle ({@link EmptyKey}). */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private transient boolean emptyTextIsNull;

    @org.springframework.beans.factory.annotation.Autowired
    void database(org.springframework.beans.factory.ObjectProvider<DbLockDialect> dialect) {
        var known = dialect.getIfAvailable();
        this.emptyTextIsNull = known != null && known.emptyTextIsNull();
    }

    /** Not final; absent in an instance built by hand. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private transient StatementLimit statementLimit;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void statementLimit(StatementLimit statementLimit) {
        this.statementLimit = statementLimit;
    }

    private void checkSize(String what, String value) {
        if (statementLimit != null) {
            statementLimit.check(what, value);
        }
    }

    @Override
    public String save(StepExecution stepExecution) {
        var transactions = rowWithItsEvents;
        if (transactions == null
                || org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            return saveRowAndEvents(stepExecution);
        }
        return transactions.execute(status -> saveRowAndEvents(stepExecution));
    }

    private String saveRowAndEvents(StepExecution stepExecution) {
        // The policy of the step's process: its rendered requests, forEach scope and collected output too.
        var sensitive = protection().policies().ofProcessId(stepExecution.getProcessId());
        var entity = new StepExecutionEntity(
            stepExecution.id(),
                stepExecution.getProcessId(),
                stepExecution.getWorkflowDefinitionId(),
                stepExecution.getStepId(),
                stepExecution.getStepJson(),
                stepExecution.stepTypeName(),
                protection().variablesJson(stepExecution.getVariables(), sensitive),
                stepExecution.getStatus().name(),
                stepExecution.getWorkerId(),
                stepExecution.getOrder(),
                stepExecution.getStartedAt(),
                stepExecution.getFinishedAt(),
                stepExecution.getAttemptCount(),
                stepExecution.getDeadlineAt(),
                stepExecution.getAwaitingMessageName(),
                EmptyKey.toColumn(stepExecution.getAwaitingCorrelationKey(), emptyTextIsNull),
                null, null,
                stepExecution.getVersion(),
                stepExecution.getInjectedByStepExecutionId(),
                stepExecution.getInvocationId(),
                // The rendered agent request embeds whatever taskPrompt and input read: sealed whole, like a forEach scope.
                protection().sealBlob(stepExecution.getAgentRequest(), sensitive),
                stepExecution.getAgentHoldReason(), stepExecution.getLastAgentStateSequence(), stepExecution.isFailureNonRetryable()
        );
        entity.setDispatchCount(stepExecution.getDispatchCount());
        entity.setIteration(stepExecution.getIteration());
        entity.setSuperseded(stepExecution.isSuperseded());
        entity.setLoopDecision(stepExecution.getLoopDecision());
        entity.setParentExecutionId(stepExecution.getParentExecutionId());
        entity.setItemIndex(stepExecution.getItemIndex());
        entity.setScopeJson(protection().sealBlob(stepExecution.getScopeJson(), sensitive));
        entity.setOutputJson(protection().sealBlob(stepExecution.getOutputJson(), sensitive));
        entity.setItemLabel(protection().sealBlob(stepExecution.getItemLabel(), sensitive));
        entity.setActor(stepExecution.getActor());
        checkSize("The variables of step execution " + stepExecution.getId(), entity.getVariables());
        stepExecutionEntityRepository.save(entity);

        // Captured here, at the one moment the event and the context that produced it are both
        // in hand: the relay publishes this row later, from a thread that has neither.
        var traceContext = workflowTracing.currentTraceContext();
        var outbox = stepExecution.popEvents().stream()
                .map(event -> {
                    var row = new OutboxMessageEntity(event, traceContext);
                    row.setPayload(protection().sealPayload(row.getPayload(), sensitive));
                    // Driving this process inline (the synchronous fast path): its own rows are
                    // written already claimed by this pod, so no relay races the driver for them.
                    var claim = io.mateu.workflow.infra.out.async.InlineDrive.claimFor(event);
                    return claim == null ? row : row.claimedBy(claim.processId(), claim.pod(), claim.claimUntil());
                }).toList();
        outbox.forEach(row -> checkSize("An event of step execution " + stepExecution.getId(), row.getPayload()));
        outboxMessageEntityRepository.saveAll(outbox);
        if (outbox.stream().anyMatch(row -> OutboxMessageStatus.Pending.name().equals(row.getStatus()))) {
            // Wake this pod's relay once the transaction commits, rather than leaving the row to
            // be found on the next poll — which is latency added to every step.
            outboxSignal.raise();
        }

        return stepExecution.id();
    }

    @Override
    public List<StepExecution> findAll() {
        return stepExecutionEntityRepository.findAll().stream().map(this::listed).toList();
    }

    @Override
    public void deleteAllById(List<String> selectedIds) {
        stepExecutionEntityRepository.deleteAllById(selectedIds);
    }

    @Override
    public List<StepExecution> findByProcessId(String processId) {
        return stepExecutionEntityRepository.findAllByProcessIdOrderByOrder(processId).stream()
                .map(this::map).toList();
    }

    @Override
    public java.util.Map<String, List<StepExecution>> findByProcessIds(java.util.Collection<String> processIds) {
        var result = new java.util.LinkedHashMap<String, List<StepExecution>>();
        if (processIds == null || processIds.isEmpty()) return result;
        // Chunked, like the child-link lookup: some databases cap the length of an IN list.
        var ids = new java.util.ArrayList<>(new java.util.LinkedHashSet<>(processIds));
        for (int from = 0; from < ids.size(); from += PROCESS_ID_CHUNK) {
            for (var entity : stepExecutionEntityRepository.findAllByProcessIdInOrderByOrder(
                    ids.subList(from, Math.min(from + PROCESS_ID_CHUNK, ids.size())))) {
                result.computeIfAbsent(entity.getProcessId(), k -> new java.util.ArrayList<>()).add(listed(entity));
            }
        }
        return result;
    }

    private static final int PROCESS_ID_CHUNK = 500;

    @Override
    public List<StepExecution> findPendingOrRunning() {
        return stepExecutionEntityRepository
                .findAllByStatusIn(List.of(PENDING.name(), RUNNING.name()))
                .stream().map(this::listed).toList();
    }

    @Override
    public List<StepExecution> findPendingOrRunningByProcessId(String processId) {
        return stepExecutionEntityRepository
                .findAllByProcessIdAndStatusIn(processId, List.of(PENDING.name(), RUNNING.name()))
                .stream().map(this::map).toList();
    }

    @Override
    public List<StepExecution> findDue(LocalDateTime now) {
        // AWAITING_RETRY joins the scan so a step waiting out its backoff is woken the same way a
        // TIMER is; classification (timeout vs timer vs retry) happens by status/type downstream.
        return stepExecutionEntityRepository
                .findAllByStatusInAndDeadlineAtLessThanEqual(
                        List.of(PENDING.name(), RUNNING.name(), AWAITING_RETRY.name()), now)
                .stream().map(this::listed).toList();
    }

    @Override
    public List<StepExecution> findDueByProcessId(String processId, LocalDateTime now) {
        // Intentionally PENDING/RUNNING only: this feeds the timeout check, which must never see an
        // AWAITING_RETRY step (its startedAt is the failed attempt's and would read as expired).
        return stepExecutionEntityRepository
                .findAllByProcessIdAndStatusInAndDeadlineAtLessThanEqual(
                        processId, List.of(PENDING.name(), RUNNING.name()), now)
                .stream().map(this::map).toList();
    }

    @Override
    public List<StepExecution> findDueRetriesByProcessId(String processId, LocalDateTime now) {
        return stepExecutionEntityRepository
                .findAllByProcessIdAndStatusInAndDeadlineAtLessThanEqual(
                        processId, List.of(AWAITING_RETRY.name()), now)
                .stream().map(this::map).toList();
    }

    @Override
    public List<StepExecution> findWaitingForMessage(String messageName, String correlationKey) {
        if (correlationKey == null) {
            // SQL equality never matches null; short-circuit rather than issue a query that
            // cannot return anything.
            return List.of();
        }
        return stepExecutionEntityRepository
                .findAllByStatusAndAwaitingMessageNameAndAwaitingCorrelationKey(
                        PENDING.name(), messageName, EmptyKey.toColumn(correlationKey, emptyTextIsNull))
                .stream().map(this::listed).toList();
    }

    /**
     * The step types whose waiting is machine work: a request went out to a worker and an answer
     * is owed. The same two the fallback deadline is applied to (see {@code StepTimeoutDefaults}),
     * because it is the same question — everything else waits without a deadline on purpose.
     */
    private static final List<String> AWAITING_A_WORKER =
            List.of(StepType.ACTION.name(), StepType.RULE.name(), StepType.HTTP_CALL.name(),
                    StepType.LLM_CALL.name());

    @Override
    public long countStalled(LocalDateTime startedBefore) {
        return stepExecutionEntityRepository.countStalled(
                List.of(PENDING.name(), RUNNING.name()), startedBefore, AWAITING_A_WORKER);
    }

    /**
     * Two {@code GROUP BY}s over a join, instead of the engine's largest table.
     *
     * <p>345 564 step executions were loaded to produce a grid of a few rows, once per workflow
     * definition on the page. The join is only for the window — the grouping is by the step
     * execution's own definition id.
     */
    @Override
    public AnalyticsAggregates.StepAggregates aggregateSteps(LocalDateTime from, LocalDateTime to) {
        var rollup = rollupAnalytics.getIfAvailable();
        if (rollup != null) {
            return rollup.aggregateSteps(from, to);
        }
        // No window means no reason to join: the join reaches p.created and nothing else, so with
        // both bounds open it filters nothing and costs a third of the query. Measured on the
        // reference deployment, 4 521 ms against 2 993 ms over 2 714 697 rows.
        //
        // This is the common case, not an edge one — the page's default window is open, and on a
        // deployment whose processes were all created on one day a narrower default would return
        // exactly the same rows anyway.
        if (from == null && to == null) {
            return aggregateStepsAllTime();
        }
        var counts = stepExecutionEntityRepository.aggregateStepCounts(from, to).stream()
                .map(v -> new AnalyticsAggregates.DefinitionStepCount(
                        v.getDefinitionId(), v.getStepId(),
                        StepExecutionStatus.valueOf(v.getStatus()), v.getCount(), v.getFirstOrder()))
                .toList();
        var durations = stepExecutionEntityRepository.aggregateStepDurations(from, to).stream()
                .map(v -> new AnalyticsAggregates.DefinitionStepDuration(
                        v.getDefinitionId(), v.getStepId(),
                        new AnalyticsAggregates.DurationAggregate(
                                v.getSamples(), v.getTotalNanos(), v.getP95Nanos())))
                .toList();
        return new AnalyticsAggregates.StepAggregates(counts, durations);
    }

    /** The same report with the window open, off the join-free queries. */
    private AnalyticsAggregates.StepAggregates aggregateStepsAllTime() {
        var counts = stepExecutionEntityRepository.aggregateStepCountsAllTime().stream()
                .map(v -> new AnalyticsAggregates.DefinitionStepCount(
                        v.getDefinitionId(), v.getStepId(),
                        StepExecutionStatus.valueOf(v.getStatus()), v.getCount(), v.getFirstOrder()))
                .toList();
        var durations = stepExecutionEntityRepository.aggregateStepDurationsAllTime().stream()
                .map(v -> new AnalyticsAggregates.DefinitionStepDuration(
                        v.getDefinitionId(), v.getStepId(),
                        new AnalyticsAggregates.DurationAggregate(
                                v.getSamples(), v.getTotalNanos(), v.getP95Nanos())))
                .toList();
        return new AnalyticsAggregates.StepAggregates(counts, durations);
    }

    /**
     * Joined to the process so the window narrows the scan, and projected down to six columns. The
     * default would have loaded the whole table — and analytics called it once per definition.
     */
    @Override
    public List<StepExecutionAnalyticsRow> findAnalyticsRows(LocalDateTime processCreatedFrom,
                                                             LocalDateTime processCreatedTo) {
        return stepExecutionEntityRepository.findAnalyticsRows(processCreatedFrom, processCreatedTo).stream()
                .map(view -> new StepExecutionAnalyticsRow(
                        view.getProcessId(),
                        view.getDefinitionId(),
                        view.getStepId(),
                        StepExecutionStatus.valueOf(view.getStatus()),
                        view.getOrder(),
                        view.getStartedAt(),
                        view.getFinishedAt()))
                .toList();
    }

    /**
     * Pushed all the way down to SQL, unlike the in-memory default: this is the largest table the
     * engine writes, and each row carries the step's JSON and variables that the listing never
     * shows.
     */
    @Override
    public StepExecutionSummaryPage searchSummaries(String searchText, boolean onlyErrors, int page, int size) {
        return searchSummaries(searchText, onlyErrors, page, size, null);
    }

    @Override
    public StepExecutionSummaryPage searchSummaries(String searchText, boolean onlyErrors, int page, int size,
                                                    java.util.Set<String> definitionIds) {
        boolean anyDefinition = definitionIds == null;
        var ids = anyDefinition ? java.util.List.of("") : java.util.List.copyOf(definitionIds);
        var pattern = (searchText == null || searchText.isBlank())
                ? null : io.mateu.workflow.search.LikePattern.containing(searchText);
        // Counted first: which page can be served depends on how many there are — see ServedPage.
        var total = stepExecutionEntityRepository.countSummaries(onlyErrors, pattern, anyDefinition, ids);
        var served = ServedPage.of(page, size, total);
        var content = stepExecutionEntityRepository
                .searchSummaries(onlyErrors, pattern, anyDefinition, ids, PageRequest.of(served.number(), served.size()))
                .stream()
                .map(view -> new StepExecutionSummary(
                        view.getId(),
                        view.getProcessId(),
                        view.getStepId(),
                        StepExecutionStatus.valueOf(view.getStatus()),
                        view.getStartedAt(),
                        view.getAttemptCount()))
                .toList();
        return new StepExecutionSummaryPage(content, total, served.number(), served.size());
    }

    @Override
    public java.util.Map<String, Integer> countStoppedByStep(String workflowDefinitionId) {
        return stepExecutionEntityRepository.countStoppedByStep(workflowDefinitionId).stream()
                .collect(java.util.stream.Collectors.toMap(
                        StepExecutionEntityRepository.StoppedStepCountView::getStepId,
                        view -> (int) view.getCount()));
    }

}
