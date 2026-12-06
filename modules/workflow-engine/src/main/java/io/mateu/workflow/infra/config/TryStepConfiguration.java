package io.mateu.workflow.infra.config;

import io.mateu.workflow.application.out.WorkflowDefinitionExpander;
import io.mateu.workflow.application.services.WorkflowDefinitionValidator;
import io.mateu.workflow.application.trystep.TryStepService;
import io.mateu.workflow.trial.TaskTrialRunner;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.util.List;

/**
 * "Try a step" ({@link TryStepService}): off unless {@code workflow.try.enabled}. The handlers it executes
 * through are whatever {@link TaskTrialRunner}s this JVM offers — the registered task handlers
 * ({@code worker-api}), the rules runtime — looked up at each try; the definition is expanded by the same
 * {@link WorkflowDefinitionExpander}s an import runs (connector operations).
 */
@Configuration(proxyBeanMethods = false)
public class TryStepConfiguration {

    @Bean
    TryStepService tryStepService(WorkflowDefinitionValidator validator,
                                  ObjectProvider<TaskTrialRunner> runners,
                                  ObjectProvider<WorkflowDefinitionExpander> expanders,
                                  ObjectProvider<EventDestinationsProperties> destinations,
                                  @Value("${workflow.mode:embedded}") String mode,
                                  @Value("${workflow.try.enabled:false}") boolean enabled,
                                  @Value("${workflow.try.required-roles:${workflow.security.operations.required-roles:}}")
                                  List<String> requiredRoles,
                                  @Value("${workflow.try.allow-unidentified:false}") boolean allowUnidentified,
                                  @Value("${workflow.try.rate-limit-per-minute:30}") int rateLimitPerMinute) {
        return new TryStepService(validator, () -> runners.orderedStream().toList(),
                () -> expanders.orderedStream().toList(), destinations.getIfAvailable(),
                "kafka".equals(mode), enabled, requiredRoles, allowUnidentified, rateLimitPerMinute, Clock.systemUTC());
    }
}
