package io.mateu.workflow.e2e;

import io.mateu.workflow.application.aiusage.AiUsageService;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The AI usage ledger through the database: a worker reports {@code __usage} with a failed attempt and with the
 * retry that completes; both are recorded and priced from the price table, none of it becomes a process
 * variable, and the summary query groups them.
 */
@TestPropertySource(properties = {
        "workflow.ai.pricing.currency=EUR",
        "workflow.ai.pricing.models[0].model=claude-sonnet-5-5",
        "workflow.ai.pricing.models[0].input=3",
        "workflow.ai.pricing.models[0].output=15",
})
class AiUsageJpaE2eTest extends AbstractJpaE2eTest {

    @Autowired AiUsageService aiUsage;

    static final String USAGE = "{\"provider\":\"anthropic\",\"model\":\"claude-sonnet-5-5-20261001\","
            + "\"inputTokens\":1000,\"outputTokens\":100}";

    @Test
    void aFailedAttemptAndItsRetryAreBothAccountedForAndPriced() {
        var calls = new AtomicInteger();
        worker.on("think", (req, cb, n) -> {
            if (calls.incrementAndGet() == 1) {
                cb.fail(List.of(TestWorker.var("__usage", USAGE)), "invalid answer");
            } else {
                cb.complete(List.of(TestWorker.var("answer", "42"), TestWorker.var("__usage", "[" + USAGE + "]")));
            }
        });

        createProcess("ai-usage", "AI-1", new io.mateu.workflow.dtos.Variable("question", "?"));
        awaitStatus("AI-1", ProcessStatus.COMPLETED);

        var process = process("AI-1");
        assertThat(process.getVariables()).extracting(Variable::name).contains("answer").doesNotContain("__usage");
        var usage = aiUsage.usageOf(process.getId());
        assertThat(usage.records()).hasSize(2);
        assertThat(usage.records()).extracting(r -> r.outcome()).containsExactlyInAnyOrder("ERROR", "COMPLETED");
        assertThat(usage.totals().inputTokens()).isEqualTo(2000);
        // 1000 × 3/M + 100 × 15/M = 0.0045 per attempt
        assertThat(usage.totals().cost()).containsOnlyKeys("EUR");
        assertThat(usage.totals().cost().get("EUR")).isEqualByComparingTo("0.009");

        var summary = aiUsage.summary("ai-usage", null, null);
        assertThat(summary).singleElement().satisfies(row -> {
            assertThat(row.calls()).isEqualTo(2);
            assertThat(row.outputTokens()).isEqualTo(200);
            assertThat(row.cost()).isEqualByComparingTo("0.009");
            assertThat(row.currency()).isEqualTo("EUR");
        });
        assertThat(aiUsage.summary(null, null, null)).isNotEmpty();
    }
}
