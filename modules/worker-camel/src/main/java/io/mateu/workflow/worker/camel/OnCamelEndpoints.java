package io.mateu.workflow.worker.camel;

import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.util.Map;

/** Matches when at least one {@code workflow.camel.endpoints.<name>} is configured. */
class OnCamelEndpoints implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        return !Binder.get(context.getEnvironment())
                .bind("workflow.camel.endpoints", Bindable.mapOf(String.class, Object.class))
                .orElse(Map.of()).isEmpty();
    }
}
