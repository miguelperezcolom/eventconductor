package io.mateu.workflow.infra.in.trial;

import io.mateu.workflow.application.out.RuleSource;
import io.mateu.workflow.application.services.FactCoercer;
import io.mateu.workflow.application.services.RuleEvaluator;
import io.mateu.workflow.domain.Assignment;
import io.mateu.workflow.domain.Rule;
import io.mateu.workflow.domain.RuleType;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.TaskExecutionRequested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** A RULE step tried in the engine's JVM: the rule evaluated against the sample, as the rules worker would. */
class RuleTaskTrialRunnerTest {

    final Rule priority = new Rule("complaint-priority", "Complaint priority", null, RuleType.EXPRESSION, 1, 0,
            List.of(), null, List.of(new Assignment("priority", "nights > 2 ? 'high' : 'normal'")), null, null, null, null);

    final RuleSource source = new RuleSource() {
        public Optional<Rule> findById(String id) {
            return priority.id().equals(id) ? Optional.of(priority) : Optional.empty();
        }

        public List<Rule> findAll() {
            return List.of(priority);
        }
    };

    final RuleTaskTrialRunner runner = new RuleTaskTrialRunner(new RuleEvaluator(source), new FactCoercer());

    static TaskExecutionRequested task(List<Variable> variables) {
        return new TaskExecutionRequested("try-1", null, "wd", "classify", "evaluate-rule", variables, 1);
    }

    @Test
    void evaluatesTheNamedRuleAgainstTheSample() {
        assertThat(runner.serves("evaluate-rule")).isTrue();
        assertThat(runner.serves("http-call@1")).isFalse();

        var outcome = runner.run(task(List.of(new Variable("nights", "3"), new Variable("ruleId", "complaint-priority"))));

        assertThat(outcome.completed()).isTrue();
        assertThat(outcome.variables()).containsExactly(new Variable("priority", "high"));
        assertThat(outcome.observed()).containsKey("response");
    }

    /**
     * A rule that only hands a variable on must hand on the text it was given: an account number came back
     * as 1.2345678901234567E19, a reference 1E5 as 100000.0, apartment 3F as 3.0 and version 1.10 as 1.1 —
     * and those were written to the process.
     */
    @Test
    void aValuePassedThroughARuleComesBackUnchanged() {
        var echo = new Rule("echo", "Echo", null, RuleType.EXPRESSION, 1, 0, List.of(), null,
                List.of(new Assignment("account", "iban"), new Assignment("ref", "reference"),
                        new Assignment("apt", "apartment"), new Assignment("ver", "version"),
                        new Assignment("payload", "order"), new Assignment("title", "ticket"),
                        new Assignment("gross", "net * 2")),
                null, null, null, null);
        var echoing = new RuleTaskTrialRunner(new RuleEvaluator(new RuleSource() {
            public Optional<Rule> findById(String id) {
                return Optional.of(echo);
            }

            public List<Rule> findAll() {
                return List.of(echo);
            }
        }), new FactCoercer());

        var outcome = echoing.run(task(List.of(new Variable("iban", "12345678901234567890"),
                new Variable("reference", "1E5"), new Variable("apartment", "3F"), new Variable("version", "1.10"),
                new Variable("order", "{\"lines\":[1,2],\"total\":10.50}"),
                new Variable("ticket", "[4711] Login fails on Safari"), new Variable("net", "10.25"),
                new Variable("ruleId", "echo"))));

        assertThat(outcome.variables()).containsExactly(new Variable("account", "12345678901234567890"),
                new Variable("ref", "1E5"), new Variable("apt", "3F"), new Variable("ver", "1.10"),
                new Variable("payload", "{\"lines\":[1,2],\"total\":10.50}"),
                new Variable("title", "[4711] Login fails on Safari"),
                // what the rule computed is new, and exact
                new Variable("gross", "20.50"));
    }

    @Test
    void anUnknownRuleOrNoRuleIdIsAFailedOutcome() {
        assertThat(runner.run(task(List.of(new Variable("ruleId", "nope")))).completed()).isFalse();
        assertThat(runner.run(task(List.of())).reason()).contains("ruleId");
    }
}
