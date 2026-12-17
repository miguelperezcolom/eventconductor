package io.mateu.workflow.infra.config;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * A bean that works on the engine's ports alone — the classpath definition repository, the timeout scan —
 * and serves both {@code workflow.persistence=memory} (the default) and {@code mongo}, whose stores mirror
 * memory mode's semantics.
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Conditional(ConditionalOnMemoryOrMongo.OnMemoryOrMongo.class)
public @interface ConditionalOnMemoryOrMongo {

    class OnMemoryOrMongo implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var persistence = context.getEnvironment().getProperty("workflow.persistence", "memory").trim();
            return persistence.equalsIgnoreCase("memory") || persistence.equalsIgnoreCase("mongo");
        }
    }
}
