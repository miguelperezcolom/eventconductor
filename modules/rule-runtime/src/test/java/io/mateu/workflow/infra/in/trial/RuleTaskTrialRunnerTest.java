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

    @Test
    void anUnknownRuleOrNoRuleIdIsAFailedOutcome() {
        assertThat(runner.run(task(List.of(new Variable("ruleId", "nope")))).completed()).isFalse();
        assertThat(runner.run(task(List.of())).reason()).contains("ruleId");
    }
}
