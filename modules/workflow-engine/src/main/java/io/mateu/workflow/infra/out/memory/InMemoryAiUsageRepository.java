package io.mateu.workflow.infra.out.memory;

import io.mateu.workflow.application.out.AiUsageRepository;
import io.mateu.workflow.domain.aggregates.AiUsageRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "memory", matchIfMissing = true)
public class InMemoryAiUsageRepository implements AiUsageRepository {

    private final Map<String, AiUsageRecord> store = new ConcurrentHashMap<>();

    @Override
    public boolean saveIfAbsent(AiUsageRecord record) {
        return store.putIfAbsent(record.id(), record) == null;
    }

    @Override
    public List<AiUsageRecord> findByProcessId(String processId) {
        return store.values().stream()
                .filter(record -> Objects.equals(processId, record.processId()))
                .sorted(Comparator.comparing(AiUsageRecord::recordedAt, Comparator.nullsFirst(Comparator.naturalOrder())))
                .toList();
    }

    @Override
    public List<SummaryRow> summarize(String workflowDefinitionId, LocalDateTime from, LocalDateTime to) {
        record Key(String definition, String model, String currency) {
        }
        var groups = new LinkedHashMap<Key, long[]>();
        var costs = new LinkedHashMap<Key, BigDecimal>();
        store.values().stream()
                .filter(r -> workflowDefinitionId == null || workflowDefinitionId.equals(r.workflowDefinitionId()))
                .filter(r -> from == null || (r.recordedAt() != null && !r.recordedAt().isBefore(from)))
                .filter(r -> to == null || (r.recordedAt() != null && r.recordedAt().isBefore(to)))
                .sorted(Comparator.comparing(AiUsageRecord::id))
                .forEach(r -> {
                    var key = new Key(r.workflowDefinitionId(), r.model(), r.currency());
                    var sums = groups.computeIfAbsent(key, k -> new long[4]);
                    sums[0]++;
                    sums[1] += r.inputTokens() == null ? 0 : r.inputTokens();
                    sums[2] += r.outputTokens() == null ? 0 : r.outputTokens();
                    sums[3] += r.totalTokens() == null ? 0 : r.totalTokens();
                    if (r.cost() != null) costs.merge(key, r.cost(), BigDecimal::add);
                });
        return groups.entrySet().stream()
                .map(e -> new SummaryRow(e.getKey().definition(), e.getKey().model(), e.getKey().currency(),
                        e.getValue()[0], e.getValue()[1], e.getValue()[2], e.getValue()[3], costs.get(e.getKey())))
                .toList();
    }

    @Override
    public void deleteByProcessIds(Collection<String> processIds) {
        store.values().removeIf(record -> processIds.contains(record.processId()));
    }
}
