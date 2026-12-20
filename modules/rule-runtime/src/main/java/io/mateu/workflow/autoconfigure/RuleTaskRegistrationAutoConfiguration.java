package io.mateu.workflow.autoconfigure;

import io.mateu.workflow.application.out.RuleSource;
import io.mateu.workflow.application.services.FactCoercer;
import io.mateu.workflow.application.services.RuleEvaluator;
import io.mateu.workflow.infra.in.embedded.RuleTaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

import java.util.Map;

/**
 * Serves RULE steps in an embedded app: with the worker SDK on the classpath (worker-embedded brings it), the
 * runtime registers {@code evaluate-rule} as a {@link TaskRegistration}, so the embedded worker's dispatcher runs it
 * next to the application's own handlers. Adding rule-runtime with a rule source (any {@code rules.source}, the
 * rule-engine catalog in the same JVM, or a {@code RuleSource} bean of the app's own) is all it takes; an
 * application does not define an {@code EmbeddedTaskExecutor} of its own (that would replace the dispatcher, and
 * every other handler with it).
 *
 * <p>Never served twice:
 * <ul>
 *   <li>only in embedded mode ({@code workflow.mode} embedded or unset, like worker-embedded) — in Kafka mode the
 *       rule runtime answers {@code evaluate-rule} from the topic ({@code RuleTaskKafkaConsumerConfig}), and a Kafka
 *       worker in the same app must not answer it too;</li>
 *   <li>only with a {@link RuleSource} (this runs after the rule runtime's and the rule engine's auto-configurations,
 *       which define it), so a worker that merely has the runtime on its classpath does not claim RULE tasks it has
 *       no rules for;</li>
 *   <li>an application's own {@code evaluate-rule} registration wins: this one is version 0 (see
 *       {@link RuleTaskHandler#VERSION}); defining a bean named {@code eventconductorRuleTaskRegistration}, or
 *       {@code rules.embedded-worker.enabled=false}, removes it altogether.</li>
 * </ul>
 */
@AutoConfiguration(after = RuleRuntimeAutoConfiguration.class)
@ConditionalOnClass(TaskRegistration.class)
@ConditionalOnProperty(name = "workflow.mode", havingValue = "embedded", matchIfMissing = true)
public class RuleTaskRegistrationAutoConfiguration {

    @Bean("eventconductorRuleTaskRegistration")
    @ConditionalOnMissingBean(name = "eventconductorRuleTaskRegistration")
    @ConditionalOnProperty(name = "rules.embedded-worker.enabled", havingValue = "true", matchIfMissing = true)
    @ConditionalOnBean(RuleSource.class)
    public TaskRegistration<Map<String, Object>, Map<String, Object>> eventconductorRuleTaskRegistration(
            RuleEvaluator ruleEvaluator, FactCoercer factCoercer) {
        return RuleTaskHandler.registration(ruleEvaluator, factCoercer);
    }
}
