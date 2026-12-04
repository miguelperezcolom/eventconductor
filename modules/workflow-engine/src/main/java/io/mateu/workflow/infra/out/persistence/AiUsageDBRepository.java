package io.mateu.workflow.infra.out.persistence;

import io.mateu.workflow.application.out.AiUsageRepository;
import io.mateu.workflow.domain.aggregates.AiUsageRecord;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "jpa")
@RequiredArgsConstructor
public class AiUsageDBRepository implements AiUsageRepository {

    final AiUsageRecordEntityRepository entities;

    /**
     * Runs in the caller's transaction (the step update): the row commits — or rolls back, to be written
     * again by the redelivered reply — together with the update that carried it. The id is deterministic, so
     * an existing row means this reply was already counted.
     */
    @Override
    public boolean saveIfAbsent(AiUsageRecord r) {
        if (entities.existsById(r.id())) {
            return false;
        }
        entities.save(new AiUsageRecordEntity(r.id(), r.processId(), r.workflowDefinitionId(), r.stepExecutionId(),
                r.stepId(), r.stepType(), r.attempt(), r.outcome(), r.provider(), r.model(), r.inputTokens(),
                r.outputTokens(), r.totalTokens(), r.cachedInputTokens(), r.cost(), r.currency(), r.costSource(),
                r.recordedAt()));
        return true;
    }

    @Override
    public List<AiUsageRecord> findByProcessId(String processId) {
        return entities.findAllByProcessIdOrderByRecordedAtAsc(processId).stream()
                .map(e -> new AiUsageRecord(e.getId(), e.getProcessId(), e.getWorkflowDefinitionId(),
                        e.getStepExecutionId(), e.getStepId(), e.getStepType(), e.getAttempt(), e.getOutcome(),
                        e.getProvider(), e.getModel(), e.getInputTokens(), e.getOutputTokens(), e.getTotalTokens(),
                        e.getCachedInputTokens(), e.getCost(), e.getCurrency(), e.getCostSource(), e.getRecordedAt()))
                .toList();
    }

    @Override
    public List<SummaryRow> summarize(String workflowDefinitionId, LocalDateTime from, LocalDateTime to) {
        var since = from == null ? LocalDateTime.of(1970, 1, 1, 0, 0) : from;
        var until = to == null ? LocalDateTime.of(9999, 1, 1, 0, 0) : to;
        var rows = workflowDefinitionId == null ? entities.summarize(since, until)
                : entities.summarizeDefinition(workflowDefinitionId, since, until);
        return rows.stream()
                .map(v -> new SummaryRow(v.getWorkflowDefinitionId(), v.getModel(), v.getCurrency(),
                        v.getCalls() == null ? 0 : v.getCalls(), v.getInputTokens() == null ? 0 : v.getInputTokens(),
                        v.getOutputTokens() == null ? 0 : v.getOutputTokens(),
                        v.getTotalTokens() == null ? 0 : v.getTotalTokens(), v.getCost()))
                .toList();
    }

    @Override
    @Transactional
    public void deleteByProcessIds(Collection<String> processIds) {
        if (!processIds.isEmpty()) {
            entities.deleteByProcessIdIn(processIds);
        }
    }
}
