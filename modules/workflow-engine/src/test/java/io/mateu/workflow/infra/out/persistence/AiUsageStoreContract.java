package io.mateu.workflow.infra.out.persistence;

import io.mateu.workflow.domain.aggregates.AiUsageRecord;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The AI usage ledger on a database the engine's migrations created (V63): idempotent writes, the cost report, the purge. */
abstract class AiUsageStoreContract {

    DataSource dataSource;
    AnnotationConfigApplicationContext context;
    AiUsageDBRepository ledger;
    TransactionTemplate tx;

    abstract DataSource newMigratedDatabase();

    abstract void dispose(DataSource dataSource);

    static final LocalDateTime T0 = LocalDateTime.of(2026, 11, 1, 9, 0);

    @BeforeEach
    void open() {
        dataSource = newMigratedDatabase();
        context = AnalyticsJpaTestContext.open(dataSource);
        ledger = new AiUsageDBRepository(context.getBean(AiUsageRecordEntityRepository.class));
        tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
    }

    @AfterEach
    void close() {
        if (context != null) context.close();
        if (dataSource != null) dispose(dataSource);
    }

    static AiUsageRecord record(String id, String process, String definition, String model, long in, long out,
                                String cost, String currency, LocalDateTime at) {
        return new AiUsageRecord(id, process, definition, "se-" + process, "triage", "LLM_CALL", 0, "COMPLETED",
                "anthropic", model, in, out, in + out, null, cost == null ? null : new BigDecimal(cost), currency,
                cost == null ? null : AiUsageRecord.COST_PRICE_TABLE, at);
    }

    @Test
    void aRecordIsWrittenOnceAndReadBackWhole() {
        var first = record("se-p1:0:0", "p1", "triage", "claude", 100, 10, "0.00045", "USD", T0);
        assertThat((boolean) tx.execute(s -> ledger.saveIfAbsent(first))).isTrue();
        assertThat((boolean) tx.execute(s -> ledger.saveIfAbsent(first))).isFalse();

        var read = ledger.findByProcessId("p1");
        assertThat(read).singleElement().satisfies(r -> {
            assertThat(r.cost()).isEqualByComparingTo("0.00045");
            assertThat(r.totalTokens()).isEqualTo(110L);
            assertThat(r.stepType()).isEqualTo("LLM_CALL");
            assertThat(r.recordedAt()).isEqualTo(T0);
        });
    }

    @Test
    void theCostReportGroupsByDefinitionModelAndCurrencyWithinThePeriod() {
        tx.executeWithoutResult(s -> {
            ledger.saveIfAbsent(record("a:0:0", "p1", "triage", "claude", 100, 10, "0.5", "USD", T0));
            ledger.saveIfAbsent(record("b:0:0", "p2", "triage", "claude", 200, 20, "0.25", "USD", T0.plusDays(1)));
            ledger.saveIfAbsent(record("c:0:0", "p3", "triage", "gpt", 50, 5, null, null, T0.plusDays(1)));
            ledger.saveIfAbsent(record("d:0:0", "p4", "refunds", "claude", 1, 1, "0.01", "USD", T0.plusDays(2)));
        });

        var all = ledger.summarize(null, null, null);
        assertThat(all).hasSize(3);
        var claude = ledger.summarize("triage", null, null).stream().filter(r -> "claude".equals(r.model())).findFirst().orElseThrow();
        assertThat(claude.calls()).isEqualTo(2);
        assertThat(claude.inputTokens()).isEqualTo(300);
        assertThat(claude.totalTokens()).isEqualTo(330);
        assertThat(claude.cost()).isEqualByComparingTo("0.75");
        var gpt = ledger.summarize("triage", null, null).stream().filter(r -> "gpt".equals(r.model())).findFirst().orElseThrow();
        assertThat(gpt.cost()).isNull();

        assertThat(ledger.summarize("triage", T0.plusHours(1), null)).extracting(r -> r.calls()).containsOnly(1L);
        assertThat(ledger.summarize(null, null, T0.plusHours(1))).singleElement()
                .satisfies(r -> assertThat(r.inputTokens()).isEqualTo(100));

        ledger.deleteByProcessIds(List.of("p1", "p2"));
        assertThat(ledger.findByProcessId("p1")).isEmpty();
        assertThat(ledger.summarize("triage", null, null)).extracting(r -> r.model()).containsExactly("gpt");
    }
}
