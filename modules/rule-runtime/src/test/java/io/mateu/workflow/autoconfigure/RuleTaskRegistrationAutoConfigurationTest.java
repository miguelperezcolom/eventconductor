package io.mateu.workflow.autoconfigure;

import io.mateu.workflow.application.services.FactCoercer;
import io.mateu.workflow.application.services.RuleEvaluator;
import io.mateu.workflow.infra.in.embedded.RuleTaskHandler;
import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskRegistration;
import io.mateu.workflow.worker.api.TaskRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * RULE steps in an embedded app: rule-runtime registers {@code evaluate-rule} with the worker SDK, only where nothing
 * else answers it, and an application's own registration still wins.
 */
class RuleTaskRegistrationAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(RuleRuntimeAutoConfiguration.class,
                    RuleTaskRegistrationAutoConfiguration.class));

    @Test
    void anEmbeddedAppWithARulesSourceServesEvaluateRule() {
        runner.withPropertyValues("rules.source=classpath").run(context -> {
            assertThat(context).hasBean("eventconductorRuleTaskRegistration");
            var registration = context.getBean("eventconductorRuleTaskRegistration", TaskRegistration.class);
            assertThat(registration.id()).isEqualTo("evaluate-rule");
            assertThat(registration.version()).isZero();
        });
        // workflow.mode unset is embedded, as for worker-embedded; set explicitly, the same.
        runner.withPropertyValues("rules.source=classpath", "workflow.mode=embedded")
                .run(context -> assertThat(context).hasBean("eventconductorRuleTaskRegistration"));
    }

    @Test
    void kafkaModeLeavesItToTheRuleRuntimesOwnConsumer() {
        runner.withPropertyValues("rules.source=classpath", "workflow.mode=kafka")
                .run(context -> assertThat(context).doesNotHaveBean("eventconductorRuleTaskRegistration"));
    }

    @Test
    void withoutARulesSourceNothingIsClaimed() {
        runner.run(context -> assertThat(context).doesNotHaveBean("eventconductorRuleTaskRegistration"));
    }

    @Test
    void aRuleSourceOfTheAppsOwnIsEnough() {
        runner.withBean("mySource", io.mateu.workflow.application.out.RuleSource.class,
                        () -> new io.mateu.workflow.infra.out.classpath.ClasspathRuleSource(
                                new io.mateu.workflow.application.services.RuleJsonMapper()))
                .run(context -> assertThat(context).hasBean("eventconductorRuleTaskRegistration"));
    }

    @Test
    void itCanBeTurnedOffOrReplaced() {
        runner.withPropertyValues("rules.source=classpath", "rules.embedded-worker.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean("eventconductorRuleTaskRegistration"));
        runner.withPropertyValues("rules.source=classpath")
                .withBean("eventconductorRuleTaskRegistration", String.class, () -> "mine")
                .run(context -> assertThat(context.getBean("eventconductorRuleTaskRegistration")).isEqualTo("mine"));
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void anApplicationsOwnEvaluateRuleWinsWithoutAClash() {
        TaskRegistration<Map<String, Object>, Map<String, Object>> own = new TaskRegistration<>("evaluate-rule", 1,
                "rules", (Class) Map.class, (Class) Map.class, (input, context) -> Map.of("mine", "yes"));
        runner.withPropertyValues("rules.source=classpath").withBean("evaluateRule", TaskRegistration.class, () -> own)
                .run(context -> {
                    var registry = new TaskRegistry(context.getBeansOfType(TaskRegistration.class).values().stream()
                            .map(r -> (TaskRegistration<?, ?>) r).toList());
                    assertThat(registry.lookup("evaluate-rule")).isSameAs(own);
                    assertThat(registry.refs()).containsExactlyInAnyOrder("evaluate-rule@0", "evaluate-rule@1");
                });
    }

    @Test
    void theHandlerEvaluatesTheNamedRuleAndLogsTheOutcome() throws Exception {
        runner.withPropertyValues("rules.source=classpath").run(context -> {
            var handler = new RuleTaskHandler(context.getBean(RuleEvaluator.class), context.getBean(FactCoercer.class));
            var logged = new ArrayList<String>();
            var outputs = handler.handle(Map.of("ruleId", "high-value-order", "order.total", "200",
                    "customer.category", "VIP"), context(logged));
            assertThat(outputs).containsEntry("approvalRequired", "true").containsKey("discount");
            assertThat(logged).singleElement().asString().startsWith("Rule high-value-order matched: ")
                    .contains("approvalRequired", "discount").doesNotContain("true", "{", "=");
        });
    }

    @Test
    void aRuleThatCannotBeEvaluatedFailsWithoutRetries() {
        runner.withPropertyValues("rules.source=classpath").run(context -> {
            var handler = new RuleTaskHandler(context.getBean(RuleEvaluator.class), context.getBean(FactCoercer.class));
            assertThatThrownBy(() -> handler.handle(Map.of("nights", "3"), context(new ArrayList<>())))
                    .isInstanceOfSatisfying(TaskFailure.class, f -> assertThat(f.retryable()).isFalse());
            assertThatThrownBy(() -> handler.handle(Map.of("ruleId", "no-such-rule"), context(new ArrayList<>())))
                    .isInstanceOfSatisfying(TaskFailure.class, f -> assertThat(f.retryable()).isFalse());
            // A value this worker has no key for: once it has it, or in another worker, the rule can be evaluated.
            assertThatThrownBy(() -> handler.handle(Map.of("ruleId", "high-value-order", "order.total", "ec:enc:v1:k7:AAAA",
                    "customer.category", "VIP"), context(new ArrayList<>())))
                    .isInstanceOfSatisfying(TaskFailure.class, f -> assertThat(f.retryable()).isTrue())
                    .hasMessageContaining("workflow.encryption.keys.k7");
        });
    }

    private static TaskContext context(List<String> logged) {
        return new TaskContext() {
            public String taskExecutionId() { return "t-1"; }
            public String processId() { return "p-1"; }
            public String workflowDefinitionId() { return "wd"; }
            public String stepId() { return "check"; }
            public boolean isCancelled() { return false; }
            public void progress(String message) { }
            @Override
            public void log(io.mateu.workflow.dtos.MessageType type, String message) { logged.add(message); }
        };
    }
}
