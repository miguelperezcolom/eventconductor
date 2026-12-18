package io.mateu.workflow;

import io.mateu.workflow.infra.security.WorkerTokenExchange;
import io.mateu.workflow.security.signing.TokenExchanger;
import io.mateu.workflow.worker.api.TaskTokens;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Token exchange for the built-in workers (HTTP_CALL, LLM, PUBLISH_EVENT) that run in this orchestrator's JVM.
 *
 * <p>They are hosted by worker-kafka, whose dispatcher takes its tokens from
 * {@code eventconductor.worker.token-exchange.*}. That setting is meant for a separate worker process. Here it was
 * unset, so an {@code HTTP_CALL} with {@code auth: { type: on-behalf-of }} failed every time with "No token
 * exchange is configured for this worker", even though the engine beside it had its own exchange configured
 * ({@code workflow.security.token-exchange.*}). Workers embedded in the engine use the engine's exchange in process.
 * These now do the same: they present the task's assertion to the engine's {@link WorkerTokenExchange}, as
 * {@code POST /workflow/api/workers/token-exchange} does, without the HTTP hop.
 *
 * <p>Only when {@code eventconductor.worker.token-exchange.mode} is unset: a deployment that configured the workers'
 * own exchange keeps it. With neither configured, a call says what to set, as before.
 */
@Configuration(proxyBeanMethods = false)
public class BuiltinWorkerTokensConfiguration {

    @Bean
    @ConditionalOnMissingBean(TaskTokens.class)
    @ConditionalOnExpression("'${eventconductor.worker.token-exchange.mode:}' == ''")
    TaskTokens builtinWorkersUseTheEnginesTokenExchange(ObjectProvider<WorkerTokenExchange> engineExchange) {
        return (task, audience, scopes) -> {
            var exchange = engineExchange.getIfAvailable();
            if (exchange == null) {
                throw new IllegalStateException("No token exchange is configured: set workflow.security.token-exchange.*"
                        + " (the engine's, which the built-in workers use) or eventconductor.worker.token-exchange.mode");
            }
            TaskTokens.requireUser(task);
            try {
                return exchange.exchange(task.assertion(), audience, scopes).accessToken();
            } catch (WorkerTokenExchange.Refused e) {
                if ("NO_INITIATOR".equals(e.code())) throw new TaskTokens.NoInitiatorException(task);
                throw new TokenExchanger.TokenExchangeException(e.status(), e.getMessage());
            }
        };
    }
}
