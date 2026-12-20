package io.mateu.workflow.test;

import io.mateu.workflow.worker.api.TaskRegistration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * An embedded app with worker-embedded and rule-runtime ({@code rules.source=classpath}): a RULE step is evaluated by
 * the rule runtime on the embedded worker's dispatcher, with no executor of the app's own, and the app's ordinary
 * handlers still run next to it.
 */
@EventConductorTest(classes = {WorkflowTestApplication.class, RuleStepEmbeddedTest.Handlers.class},
        definitions = "src/test/rule-flows/upgrade.json",
        properties = "rules.source=classpath")
class RuleStepEmbeddedTest {

    static final List<String> offered = new CopyOnWriteArrayList<>();

    record Offer(String guest, String upgradeTo) {
    }

    record Offered(String offeredTo) {
    }

    @TestConfiguration
    static class Handlers {
        @Bean
        TaskRegistration<Offer, Offered> offer() {
            return new TaskRegistration<>("offer", 1, null, Offer.class, Offered.class, (offer, context) -> {
                offered.add(offer.guest() + ":" + offer.upgradeTo());
                return new Offered(offer.guest());
            });
        }
    }

    @Test
    void theRuleIsEvaluatedAndTheAppsOwnHandlerStillRuns(WorkflowTestRuntime runtime) {
        var gold = runtime.start("upgrade", "up-1", Map.of("guest", "Alba", "tier", "gold", "nights", "2"));
        assertThat(gold).isCompleted().hasVariable("upgradeTo", "suite").hasVariable("offeredTo", "Alba");

        var silver = runtime.start("upgrade", "up-2", Map.of("guest", "Tom", "tier", "silver", "nights", "4"));
        assertThat(silver).isCompleted().hasVariable("upgradeTo", "sea view");

        assertThat(offered).contains("Alba:suite", "Tom:sea view");
    }

    @Test
    void aRuleThatIsNotThereFailsTheStep(WorkflowTestRuntime runtime) {
        runtime.deploy("src/test/rule-flows/missing-rule.json");
        assertThat(runtime.start("missing-rule", "up-3", Map.of("guest", "Lena"))).isFailed();
    }
}
