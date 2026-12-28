package io.mateu.workflow.infra.in.ui.pages;

import io.mateu.workflow.application.out.RuleCatalogMetrics;
import io.mateu.workflow.application.services.RuleJsonMapper;
import io.mateu.workflow.application.services.RuleValidator;
import io.mateu.workflow.application.usecases.deleterule.DeleteRuleUseCase;
import io.mateu.workflow.application.usecases.saverule.SaveRuleUseCase;
import io.mateu.workflow.infra.out.memory.InMemoryRuleRepository;
import io.mateu.workflow.infra.out.async.NoopRuleCatalogEventPublisher;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The rule's page says which of its cells probably do not say what was meant, and saves it all the same. */
class RuleRowWarningsTest {

    @Test
    void theSavedRuleShowsItsWarningsAndTheCorrectedOneNone() {
        var rules = new InMemoryRuleRepository();
        var validator = new RuleValidator();
        var events = new NoopRuleCatalogEventPublisher();
        var rows = new RuleRowsRepository(rules, new RuleJsonMapper(),
                new SaveRuleUseCase(rules, validator, events, RuleCatalogMetrics.NOOP),
                new DeleteRuleUseCase(rules, events, RuleCatalogMetrics.NOOP), validator);
        var definition = """
                {"id": "r1", "name": "Discount", "type": "decision-table", "inputs": ["category"], "outputs": ["discount"],
                 "rows": [{"when": ["%s"], "then": ["10"]}]}
                """;

        rows.save(new RuleRow(null, null, null, 0, definition.formatted("!= GOLD"), null));
        var row = rows.findById("r1").orElseThrow();
        assertThat(row.warnings()).contains("GOLD", "!= 'GOLD'");

        rows.save(new RuleRow("r1", row.name(), row.type(), row.version(), definition.formatted("!= 'GOLD'"), row.warnings()));
        assertThat(rows.findById("r1").orElseThrow().warnings()).isEmpty();
    }
}
