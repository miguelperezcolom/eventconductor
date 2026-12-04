package io.mateu.workflow.application.out;

import io.mateu.workflow.domain.aggregates.AiUsageRecord;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

/** The AI usage ledger: what each step attempt spent on which model (see {@link AiUsageRecord}). */
public interface AiUsageRepository {

    /** Stores the record unless one with its id exists already; true when it was new. */
    boolean saveIfAbsent(AiUsageRecord record);

    /** The records of a process, oldest first. */
    List<AiUsageRecord> findByProcessId(String processId);

    /**
     * Totals grouped by definition, model and currency, of the records written in {@code [from, to)}.
     * Every filter is optional (null).
     */
    List<SummaryRow> summarize(String workflowDefinitionId, LocalDateTime from, LocalDateTime to);

    /** Removes the records of these processes (retention purge). */
    void deleteByProcessIds(Collection<String> processIds);

    record SummaryRow(String workflowDefinitionId, String model, String currency, long calls, long inputTokens,
                      long outputTokens, long totalTokens, BigDecimal cost) {
    }
}
