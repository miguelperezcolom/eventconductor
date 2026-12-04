package io.mateu.workflow.application.aiusage;

import io.mateu.workflow.application.out.AiUsageRepository;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.domain.aggregates.AiUsageRecord;
import io.mateu.workflow.domain.aggregates.StepExecution;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.infra.config.AiPricingProperties;
import io.mateu.workflow.infra.out.memory.InMemoryAiUsageRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class AiUsageServiceTest {

    final InMemoryAiUsageRepository ledger = new InMemoryAiUsageRepository();
    final WorkflowMetrics metrics = mock(WorkflowMetrics.class);
    final AiPricingProperties pricing = pricing();
    final AiUsageService service = service(ledger, metrics, pricing);

    static AiUsageService service(AiUsageRepository ledger, WorkflowMetrics metrics, AiPricingProperties pricing) {
        var beans = new StaticListableBeanFactory(Map.of("ledger", ledger, "metrics", metrics, "pricing", pricing));
        return new AiUsageService(beans.getBeanProvider(AiUsageRepository.class),
                beans.getBeanProvider(WorkflowMetrics.class), beans.getBeanProvider(AiPricingProperties.class));
    }

    static AiPricingProperties pricing() {
        var properties = new AiPricingProperties();
        properties.setCurrency("EUR");
        properties.getModels().add(price("claude", "1", "1", null));
        properties.getModels().add(price("claude-sonnet-5-5", "3", "15", "0.30"));
        return properties;
    }

    static AiPricingProperties.ModelPrice price(String model, String input, String output, String cached) {
        var price = new AiPricingProperties.ModelPrice();
        price.setModel(model);
        price.setInput(new BigDecimal(input));
        price.setOutput(new BigDecimal(output));
        price.setCachedInput(cached == null ? null : new BigDecimal(cached));
        return price;
    }

    static StepExecution execution(String stepType) {
        return StepExecution.builder().id("se-1").processId("p-1").workflowDefinitionId("triage").stepId("triage")
                .stepJson("{\"id\":\"triage\",\"type\":\"" + stepType + "\",\"name\":\"Triage\"}").build();
    }

    @Test
    void theUsageIsTakenOffTheReplyWhateverShapeItHas() {
        var split = AiUsageService.split(List.of(new Variable("answer", "yes"),
                new Variable("__usage", "[{\"model\":\"a\",\"inputTokens\":1},{\"model\":\"b\",\"outputTokens\":2}]")));
        assertThat(split.variables()).containsExactly(new Variable("answer", "yes"));
        assertThat(split.usage()).hasSize(2);

        var single = AiUsageService.split(List.of(new Variable("__usage", "{\"model\":\"a\",\"inputTokens\":1}")));
        assertThat(single.variables()).isEmpty();
        assertThat(single.usage()).hasSize(1);

        var unreadable = AiUsageService.split(List.of(new Variable("__usage", "not json"), new Variable("x", "1")));
        assertThat(unreadable.variables()).containsExactly(new Variable("x", "1"));
        assertThat(unreadable.usage()).isEmpty();

        var none = List.of(new Variable("x", "1"));
        assertThat(AiUsageService.split(none).variables()).isSameAs(none);
    }

    @Test
    void tokensArePricedByTheLongestModelPrefixWithTheCachedShareAtItsOwnPrice() {
        var split = AiUsageService.split(List.of(new Variable("__usage",
                "{\"provider\":\"anthropic\",\"model\":\"claude-sonnet-5-5-20261001\",\"inputTokens\":1000000,"
                        + "\"outputTokens\":100000,\"cachedInputTokens\":500000}")));
        service.record(execution("LLM_CALL"), 1, "COMPLETED", split.usage());

        var record = ledger.findByProcessId("p-1").getFirst();
        // 500k × 3/M + 500k × 0.30/M + 100k × 15/M = 1.5 + 0.15 + 1.5
        assertThat(record.cost()).isEqualByComparingTo("3.15");
        assertThat(record.currency()).isEqualTo("EUR");
        assertThat(record.costSource()).isEqualTo(AiUsageRecord.COST_PRICE_TABLE);
        assertThat(record.totalTokens()).isEqualTo(1_100_000L);
        assertThat(record.stepType()).isEqualTo("LLM_CALL");
        assertThat(record.id()).isEqualTo("se-1:1:0");
    }

    @Test
    void aReportedCostWinsAndAnUnknownModelIsRecordedUnpriced() {
        var split = AiUsageService.split(List.of(new Variable("__usage",
                "[{\"model\":\"claude-haiku\",\"inputTokens\":10,\"cost\":0.5,\"currency\":\"USD\"},"
                        + "{\"model\":\"gpt-x\",\"inputTokens\":10,\"outputTokens\":5}]")));
        service.record(execution("AGENT"), 0, "COMPLETED", split.usage());

        var records = ledger.findByProcessId("p-1");
        assertThat(records).extracting(AiUsageRecord::costSource).containsExactlyInAnyOrder(AiUsageRecord.COST_REPORTED, null);
        var unpriced = records.stream().filter(r -> "gpt-x".equals(r.model())).findFirst().orElseThrow();
        assertThat(unpriced.cost()).isNull();
        assertThat(unpriced.totalTokens()).isEqualTo(15L);

        var usage = service.usageOf("p-1");
        assertThat(usage.totals().calls()).isEqualTo(2);
        assertThat(usage.totals().cost()).containsOnlyKeys("USD");
        assertThat(usage.byModel()).hasSize(2);
    }

    @Test
    void aRedeliveredReplyIsCountedOnceAndMeteredOnce() {
        var split = AiUsageService.split(List.of(new Variable("__usage",
                "{\"model\":\"claude-sonnet-5-5\",\"inputTokens\":100,\"outputTokens\":10}")));
        service.record(execution("LLM_CALL"), 2, "COMPLETED", split.usage());
        service.record(execution("LLM_CALL"), 2, "COMPLETED", split.usage());
        service.record(execution("LLM_CALL"), 3, "ERROR", split.usage());

        assertThat(ledger.findByProcessId("p-1")).hasSize(2);
        verify(metrics, times(2)).aiUsageRecorded(eq("triage"), eq("LLM_CALL"), eq("claude-sonnet-5-5"),
                eq(100L), eq(10L), any(), eq("EUR"));
    }

    @Test
    void anEntryWithNothingToCountIsIgnored() {
        var split = AiUsageService.split(List.of(new Variable("__usage", "{\"model\":\"claude\"}")));
        service.record(execution("LLM_CALL"), 0, "COMPLETED", split.usage());
        assertThat(ledger.findByProcessId("p-1")).isEmpty();
    }

    @Test
    void theSummaryGroupsByDefinitionModelAndCurrencyWithinThePeriod() {
        service.record(execution("LLM_CALL"), 0, "COMPLETED", AiUsageService.split(List.of(new Variable("__usage",
                "{\"model\":\"claude-sonnet-5-5\",\"inputTokens\":100,\"outputTokens\":10}"))).usage());
        service.record(execution("LLM_CALL"), 1, "COMPLETED", AiUsageService.split(List.of(new Variable("__usage",
                "{\"model\":\"claude-sonnet-5-5\",\"inputTokens\":50,\"outputTokens\":5}"))).usage());

        var rows = service.summary("triage", null, null);
        assertThat(rows).hasSize(1);
        assertThat(rows.getFirst().calls()).isEqualTo(2);
        assertThat(rows.getFirst().inputTokens()).isEqualTo(150);
        assertThat(service.summary("other", null, null)).isEmpty();
        assertThat(service.summary(null, LocalDateTime.now().plusYears(1), null)).isEmpty();

        ledger.deleteByProcessIds(List.of("p-1"));
        assertThat(service.usageOf("p-1").records()).isEmpty();
    }
}
