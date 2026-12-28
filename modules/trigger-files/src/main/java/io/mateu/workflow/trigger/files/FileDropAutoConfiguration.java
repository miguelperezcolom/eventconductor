package io.mateu.workflow.trigger.files;

import io.mateu.workflow.application.services.InboundEventService;
import io.mateu.workflow.infra.in.scheduler.SchedulerPass;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Watches the drops under {@code workflow.files.drops} and hands each file to the engine's
 * {@link InboundEventService} — where the engine runs, as {@code inbound-events-kafka} does. No drops
 * configured → nothing watched. {@code workflow.schedulers.background=false} keeps the loop from starting
 * (the {@code workflow-test} kit then drives it through {@link SchedulerPass#runOnce()}).
 */
@AutoConfiguration(after = io.mateu.workflow.autoconfigure.WorkflowEngineAutoConfiguration.class)
@EnableConfigurationProperties(FileDropProperties.class)
public class FileDropAutoConfiguration {

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    @ConditionalOnBean(InboundEventService.class)
    public FileDropPoller fileDropPoller(FileDropProperties properties, InboundEventService inbound,
                                        @Value("${" + SchedulerPass.BACKGROUND_PROPERTY + ":true}") boolean background) {
        var poller = new FileDropPoller(properties.getDrops(), inbound::receive);
        if (background) {
            poller.startWhenReady();
        }
        return poller;
    }
}
