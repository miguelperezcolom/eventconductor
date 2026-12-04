package io.mateu.workflow.domain.aggregates;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * What one attempt of one step spent on one model: a row of the AI usage ledger.
 *
 * <p>Written from the reserved {@code __usage} variable a worker puts on its reply (the built-in
 * {@code llm-call} task always does; an AGENT runtime or any worker may). Append-only and idempotent:
 * the {@link #id} is {@code <stepExecutionId>:<attempt>:<index>}, so a redelivered reply writes nothing new.
 *
 * @param attempt           the dispatch of the step the reply was about (a retry is another row)
 * @param outcome           the status the reply reported (COMPLETED, ERROR…)
 * @param cachedInputTokens input tokens served from the provider's prompt cache, when reported
 * @param cost              what it cost, or null when neither the reporter nor the price table says
 * @param costSource        {@code REPORTED} (the reporter stated the cost) or {@code PRICE_TABLE}; null without a cost
 */
public record AiUsageRecord(String id, String processId, String workflowDefinitionId, String stepExecutionId,
                            String stepId, String stepType, int attempt, String outcome, String provider,
                            String model, Long inputTokens, Long outputTokens, Long totalTokens,
                            Long cachedInputTokens, BigDecimal cost, String currency, String costSource,
                            LocalDateTime recordedAt) {

    public static final String COST_REPORTED = "REPORTED";
    public static final String COST_PRICE_TABLE = "PRICE_TABLE";

    public static String idOf(String stepExecutionId, int attempt, int index) {
        return stepExecutionId + ":" + attempt + ":" + index;
    }
}
