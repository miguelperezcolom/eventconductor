package io.mateu.workflow.application.aiusage;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.out.AiUsageRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.domain.aggregates.AiUsageRecord;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.infra.config.AiPricingProperties;
import io.mateu.workflow.time.EngineClock;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static io.mateu.core.infra.JsonSerializer.pojoFromJson;

/**
 * Token and cost accounting of AI work.
 *
 * <p>A worker reports what an attempt spent in the reserved reply variable {@value #USAGE_VARIABLE} — one
 * object or an array of them ({@code provider, model, inputTokens, outputTokens, totalTokens,
 * cachedInputTokens, cost, currency}), with a completion or with a failure. The engine takes it off the reply
 * ({@link #split}) — it never becomes a process variable — and writes one {@link AiUsageRecord} per entry
 * ({@link #record}), pricing tokens from {@code workflow.ai.pricing} when the reporter stated no cost.
 */
@Service
@Slf4j
public class AiUsageService {

    /** The reserved reply variable carrying a worker's model usage. */
    public static final String USAGE_VARIABLE = "__usage";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final BigDecimal MILLION = BigDecimal.valueOf(1_000_000);
    /** Entries beyond this in one reply are ignored: a reply is one attempt, not a log. */
    private static final int MAX_ENTRIES = 50;

    private final ObjectProvider<AiUsageRepository> repository;
    private final ObjectProvider<WorkflowMetrics> metrics;
    private final ObjectProvider<AiPricingProperties> pricing;

    public AiUsageService(ObjectProvider<AiUsageRepository> repository, ObjectProvider<WorkflowMetrics> metrics,
                          ObjectProvider<AiPricingProperties> pricing) {
        this.repository = repository;
        this.metrics = metrics;
        this.pricing = pricing;
    }

    /** A reply's variables without the usage, and the usage entries it carried. */
    public record Split(List<Variable> variables, List<JsonNode> usage) {
    }

    /** Takes {@value #USAGE_VARIABLE} off a reply's variables. Never fails: an unreadable report is dropped and logged. */
    public static Split split(List<Variable> variables) {
        if (variables == null || variables.stream().noneMatch(v -> v != null && USAGE_VARIABLE.equals(v.name()))) {
            return new Split(variables, List.of());
        }
        var rest = new ArrayList<Variable>();
        var usage = new ArrayList<JsonNode>();
        for (var variable : variables) {
            if (variable == null || !USAGE_VARIABLE.equals(variable.name())) {
                rest.add(variable);
                continue;
            }
            try {
                var node = variable.value() == null ? null : JSON.readTree(variable.value());
                if (node != null && node.isArray()) {
                    node.forEach(entry -> {
                        if (entry.isObject() && usage.size() < MAX_ENTRIES) usage.add(entry);
                    });
                } else if (node != null && node.isObject()) {
                    usage.add(node);
                }
            } catch (Exception e) {
                log.warn("Ignoring an unreadable {} report: {}", USAGE_VARIABLE, e.getMessage());
            }
        }
        return new Split(rest, usage);
    }

    /**
     * Records what one reply reported for this step execution.
     *
     * @param attempt the dispatch the reply was about
     * @param outcome the status it reported
     */
    public void record(StepExecution execution, int attempt, String outcome, List<JsonNode> usage) {
        var ledger = repository.getIfAvailable();
        if (ledger == null || usage == null || usage.isEmpty()) {
            return;
        }
        var stepType = stepTypeOf(execution);
        var now = EngineClock.now();
        for (int i = 0; i < usage.size(); i++) {
            var record = toRecord(execution, stepType, attempt, outcome, i, usage.get(i), now);
            if (record == null) continue;
            try {
                if (ledger.saveIfAbsent(record)) {
                    var meter = metrics.getIfAvailable();
                    if (meter != null) {
                        meter.aiUsageRecorded(record.workflowDefinitionId(), record.stepType(), record.model(),
                                record.inputTokens(), record.outputTokens(), record.cost(), record.currency());
                    }
                }
            } catch (RuntimeException e) {
                io.mateu.workflow.application.services.EventFailures.rethrowIfTransactionLost(e);
                // Accounting must never fail the step it accounts for.
                log.warn("Could not record the AI usage of step execution {}: {}", execution.id(), e.toString());
            }
        }
    }

    AiUsageRecord toRecord(StepExecution execution, String stepType, int attempt, String outcome, int index,
                           JsonNode entry, LocalDateTime now) {
        var input = longOf(entry, "inputTokens");
        var output = longOf(entry, "outputTokens");
        var total = longOf(entry, "totalTokens");
        var cached = longOf(entry, "cachedInputTokens");
        var reportedCost = decimalOf(entry, "cost");
        if (total == null && (input != null || output != null)) {
            total = (input == null ? 0 : input) + (output == null ? 0 : output);
        }
        if (input == null && output == null && total == null && reportedCost == null) {
            return null;
        }
        var model = textOf(entry, "model");
        BigDecimal cost = null;
        String currency = null;
        String costSource = null;
        if (reportedCost != null) {
            cost = reportedCost;
            currency = textOf(entry, "currency");
            if (currency == null) currency = currency();
            costSource = AiUsageRecord.COST_REPORTED;
        } else {
            var price = priceOf(model);
            if (price != null && (input != null || output != null)) {
                cost = price(price, input, output, cached);
                currency = currency();
                costSource = AiUsageRecord.COST_PRICE_TABLE;
            }
        }
        return new AiUsageRecord(AiUsageRecord.idOf(execution.id(), attempt, index), execution.getProcessId(),
                execution.getWorkflowDefinitionId(), execution.id(), execution.getStepId(), stepType, attempt,
                outcome, textOf(entry, "provider"), model, input, output, total, cached, cost, currency, costSource, now);
    }

    /** Tokens priced per million: the cached share of the input at the cached price, the rest at the input price. */
    static BigDecimal price(AiPricingProperties.ModelPrice price, Long input, Long output, Long cached) {
        var inputPrice = price.getInput() == null ? BigDecimal.ZERO : price.getInput();
        var cachedPrice = price.getCachedInput() == null ? inputPrice : price.getCachedInput();
        var outputPrice = price.getOutput() == null ? BigDecimal.ZERO : price.getOutput();
        long in = input == null ? 0 : input;
        long fromCache = cached == null ? 0 : Math.min(cached, in);
        var total = inputPrice.multiply(BigDecimal.valueOf(in - fromCache))
                .add(cachedPrice.multiply(BigDecimal.valueOf(fromCache)))
                .add(outputPrice.multiply(BigDecimal.valueOf(output == null ? 0 : output)));
        return total.divide(MILLION, 8, RoundingMode.HALF_UP).stripTrailingZeros();
    }

    /** The price of a model: the entry whose model name is the longest prefix of it. */
    AiPricingProperties.ModelPrice priceOf(String model) {
        var table = pricing.getIfAvailable();
        if (model == null || table == null || table.getModels() == null) {
            return null;
        }
        return table.getModels().stream()
                .filter(price -> price.getModel() != null && !price.getModel().isBlank()
                        && model.startsWith(price.getModel()))
                .max(Comparator.comparingInt(price -> price.getModel().length()))
                .orElse(null);
    }

    private String currency() {
        var table = pricing.getIfAvailable();
        return table == null || table.getCurrency() == null ? "USD" : table.getCurrency();
    }

    // ── Reading ──────────────────────────────────────────────────────────────────────────────────

    /** What a process's steps spent: totals, per model, and every record. Empty without a ledger. */
    public ProcessAiUsage usageOf(String processId) {
        var ledger = repository.getIfAvailable();
        var records = ledger == null ? List.<AiUsageRecord>of() : ledger.findByProcessId(processId).stream()
                .sorted(Comparator.comparing(AiUsageRecord::recordedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                        .thenComparing(AiUsageRecord::id))
                .toList();
        var byModel = new LinkedHashMap<String, List<AiUsageRecord>>();
        records.forEach(record -> byModel.computeIfAbsent(String.valueOf(record.model()), m -> new ArrayList<>()).add(record));
        return new ProcessAiUsage(processId, Totals.of(records),
                byModel.entrySet().stream().map(e -> new ModelUsage(
                        "null".equals(e.getKey()) ? null : e.getKey(), Totals.of(e.getValue()))).toList(),
                records);
    }

    /** Totals grouped by definition and model, of the records written in {@code [from, to)}. */
    public List<AiUsageRepository.SummaryRow> summary(String workflowDefinitionId, LocalDateTime from, LocalDateTime to) {
        var ledger = repository.getIfAvailable();
        return ledger == null ? List.of() : ledger.summarize(workflowDefinitionId, from, to);
    }

    public record ProcessAiUsage(String processId, Totals totals, List<ModelUsage> byModel, List<AiUsageRecord> records) {
    }

    public record ModelUsage(String model, Totals totals) {
    }

    /**
     * @param cost what was priced, per currency ({@code {"USD": 0.0123}}); usage that could not be priced
     *             counts in the tokens only
     */
    public record Totals(long calls, long inputTokens, long outputTokens, long totalTokens, long cachedInputTokens,
                         Map<String, BigDecimal> cost) {

        public static Totals of(List<AiUsageRecord> records) {
            long in = 0, out = 0, total = 0, cached = 0;
            var cost = new TreeMap<String, BigDecimal>();
            for (var record : records) {
                in += record.inputTokens() == null ? 0 : record.inputTokens();
                out += record.outputTokens() == null ? 0 : record.outputTokens();
                total += record.totalTokens() == null ? 0 : record.totalTokens();
                cached += record.cachedInputTokens() == null ? 0 : record.cachedInputTokens();
                if (record.cost() != null) {
                    cost.merge(record.currency() == null ? "?" : record.currency(), record.cost(), BigDecimal::add);
                }
            }
            return new Totals(records.size(), in, out, total, cached, cost);
        }
    }

    // ── Helpers ──────────────────────────────────────────────────────────────────────────────────

    private static String stepTypeOf(StepExecution execution) {
        try {
            var step = execution.getStepJson() == null ? null : pojoFromJson(execution.getStepJson(), Step.class);
            return step == null || step.type() == null ? null : step.type().name();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String textOf(JsonNode entry, String field) {
        var value = entry.path(field);
        return value.isMissingNode() || value.isNull() || value.asText().isBlank() ? null : value.asText();
    }

    private static Long longOf(JsonNode entry, String field) {
        var value = entry.path(field);
        if (value.isNumber()) return value.longValue() < 0 ? null : value.longValue();
        if (value.isTextual()) {
            try {
                var parsed = Long.parseLong(value.asText().trim());
                return parsed < 0 ? null : parsed;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static BigDecimal decimalOf(JsonNode entry, String field) {
        var value = entry.path(field);
        try {
            BigDecimal parsed = value.isNumber() ? value.decimalValue()
                    : value.isTextual() ? new BigDecimal(value.asText().trim()) : null;
            return parsed == null || parsed.signum() < 0 ? null : parsed;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
