package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.crypto.VariableEncryption;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * Fails startup when the definitions this engine already holds declare sensitive variables and no
 * encryption key is configured — the case a definition load cannot catch: the keys were removed from a
 * running deployment's configuration. Starting anyway would store the next values of those variables in
 * clear and fail on every sealed one it reads back.
 *
 * <p>Runs before anything of the engine does ({@link BeforeTheEngineRuns}): a relay or a scheduler already going
 * by then would have met the stored rows without their keys. When the database could not be asked, it is asked
 * again once the application has started.
 */
@Component
@lombok.extern.slf4j.Slf4j
@Order(Ordered.HIGHEST_PRECEDENCE)
public class SensitiveVariablesStartupCheck implements ApplicationRunner, InitializingBean {

    private final ObjectProvider<VariableEncryption> encryption;
    private final ObjectProvider<WorkflowDefinitionRepository> definitions;

    public SensitiveVariablesStartupCheck(ObjectProvider<VariableEncryption> encryption,
                                          ObjectProvider<WorkflowDefinitionRepository> definitions) {
        this.encryption = encryption;
        this.definitions = definitions;
    }

    private boolean checked;

    @Override
    public void afterPropertiesSet() {
        check();
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!checked) {
            check();
        }
    }

    /** Makes every bean that starts working by itself wait for this check. */
    @Component
    static class BeforeTheEngineRuns implements BeanFactoryPostProcessor {

        @Override
        public void postProcessBeanFactory(ConfigurableListableBeanFactory beans) {
            var checks = beans.getBeanNamesForType(SensitiveVariablesStartupCheck.class, true, false);
            if (checks.length == 0) {
                return;
            }
            for (var type : java.util.List.of(io.mateu.workflow.infra.out.async.EmbeddedOutboxRelay.class,
                    io.mateu.workflow.infra.out.async.OutboxRelay.class,
                    io.mateu.workflow.infra.out.async.InlineClaimSweeper.class,
                    io.mateu.workflow.infra.out.mongo.MongoOutboxRelay.class,
                    io.mateu.workflow.infra.in.scheduler.SchedulerPass.class)) {
                for (var name : beans.getBeanNamesForType(type, true, false)) {
                    if (!beans.containsBeanDefinition(name)) {
                        continue;
                    }
                    var definition = beans.getBeanDefinition(name);
                    var before = new java.util.LinkedHashSet<String>();
                    if (definition.getDependsOn() != null) {
                        before.addAll(java.util.List.of(definition.getDependsOn()));
                    }
                    before.addAll(java.util.List.of(checks));
                    definition.setDependsOn(before.toArray(String[]::new));
                }
            }
        }
    }

    /** Throws when a stored definition declares sensitive variables and no key is configured. */
    public void check() {
        var configured = encryption.getIfAvailable(() -> VariableEncryption.DISABLED);
        if (configured.enabled()) {
            checked = true;
            return;
        }
        var repository = definitions.getIfAvailable();
        if (repository == null) {
            checked = true;
            return;
        }
        java.util.List<io.mateu.workflow.domain.aggregates.WorkflowDefinition> stored;
        try {
            stored = repository.findAll();
        } catch (RuntimeException unreachable) {
            // The engine boots with its database down (it resumes when it comes back): the check is then
            // skipped, and the repositories still refuse to write a sensitive variable in clear.
            log.warn("Could not check the stored definitions for sensitive variables at startup ({}); writes of"
                    + " sensitive variables without a key are still refused", unreachable.getClass().getSimpleName());
            return;
        }
        checked = true;
        var offending = stored.stream()
                .filter(definition -> definition.declaresSensitiveVariables())
                .map(definition -> definition.id())
                .toList();
        if (!offending.isEmpty()) {
            throw new IllegalStateException("Workflow definitions " + offending + " declare sensitive variables but no"
                    + " encryption key is configured: set workflow.encryption.keys.<id> (and workflow.encryption.active-key)"
                    + " with the keys their processes were sealed with. Without them the engine would store new values"
                    + " in clear and could not open the stored ones.");
        }
    }
}
