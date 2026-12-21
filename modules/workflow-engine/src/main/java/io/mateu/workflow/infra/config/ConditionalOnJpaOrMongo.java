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
 * A bean for the stores that outlive the node and may be shared by several: {@code workflow.persistence=jpa}
 * and {@code mongo}. A job that rescues what a dead node left behind belongs here, not under {@code jpa}
 * alone; memory mode has nothing to rescue, its state dies with its one node.
 */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
@Documented
@Conditional(ConditionalOnJpaOrMongo.OnJpaOrMongo.class)
public @interface ConditionalOnJpaOrMongo {

    class OnJpaOrMongo implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            var persistence = context.getEnvironment().getProperty("workflow.persistence", "memory").trim();
            return persistence.equalsIgnoreCase("jpa") || persistence.equalsIgnoreCase("mongo");
        }
    }
}
