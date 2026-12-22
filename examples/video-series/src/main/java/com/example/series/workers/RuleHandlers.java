package com.example.series.workers;

import io.mateu.workflow.application.services.FactCoercer;
import io.mateu.workflow.application.services.RuleEvaluator;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Deep dive 13 (RULE), {@code room-upgrade}. A RULE step is dispatched as the task {@code evaluate-rule}, carrying
 * its {@code ruleId}; in Kafka mode the rule runtime answers it on its own. Embedded, this app hands it to the rule
 * runtime here (rules read from classpath:/rules, {@code rules.source=classpath}) as a task like any other, so the
 * other handlers keep running on the embedded worker. The rule's outputs become process variables.
 */
@Configuration
public class RuleHandlers {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RuleHandlers.class);

    public record Offered(String offeredTo) {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Bean
    TaskRegistration<Map<String, Object>, Map<String, Object>> evaluateRule(RuleEvaluator rules, FactCoercer coercer) {
        Class<Map<String, Object>> map = (Class) Map.class;
        TaskHandler<Map<String, Object>, Map<String, Object>> handler = (input, context) -> {
            var ruleId = String.valueOf(input.get("ruleId"));
            var facts = new HashMap<String, Object>();
            input.forEach((name, value) ->
                    facts.put(name, value instanceof String s ? coercer.coerce(s) : value));
            var result = rules.evaluate(ruleId, facts);
            log.info("Rule {} matched={}: {}", ruleId, result.matched(), result.outputs());
            var outputs = new LinkedHashMap<String, Object>();
            result.outputs().forEach((name, value) ->
                    outputs.put(name, value == null ? null : String.valueOf(value)));
            return outputs;
        };
        return new TaskRegistration<>("evaluate-rule", 1, "rules", map, map, handler);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    @Bean
    TaskRegistration<Map<String, Object>, Offered> offerUpgrade() {
        TaskHandler<Map<String, Object>, Offered> handler = (input, context) -> {
            log.info("Upgrade to {} offered to {} for {} EUR a night; the guest decides", input.get("upgradeTo"),
                    input.get("guest"), input.get("price"));
            return new Offered(String.valueOf(input.get("guest")));
        };
        return new TaskRegistration<>("offer-upgrade", 1, "hotel", (Class) Map.class, Offered.class, handler);
    }
}
