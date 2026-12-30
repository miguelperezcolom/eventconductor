package io.mateu.workflow.application.services;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.cloud.stream.config.BindingProperties;
import org.springframework.cloud.stream.config.BindingServiceProperties;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What the engine says of locks in a sharded fleet, and of an option that has no effect any more. */
@ExtendWith(OutputCaptureExtension.class)
class ShardingNoticesTest {

    private final WorkflowDefinitionRepository definitions = mock(WorkflowDefinitionRepository.class);

    private static WorkflowDefinition definition(String id, String more) throws Exception {
        return new ObjectMapper().findAndRegisterModules().readValue("""
                {"id": "%s", "name": "%s", "version": 1, %s}""".formatted(id, id, more), WorkflowDefinition.class);
    }

    private static final String STEPS = "\"steps\": [{\"id\": \"start\", \"type\": \"START\", \"name\": \"Start\"}%s]";

    private static final ObjectProvider<BindingServiceProperties> NO_KAFKA = provider(null);

    private static ObjectProvider<BindingServiceProperties> provider(BindingServiceProperties properties) {
        return new ObjectProvider<>() {
            @Override
            public BindingServiceProperties getObject() {
                return properties;
            }

            @Override
            public BindingServiceProperties getIfAvailable() {
                return properties;
            }
        };
    }

    private static ObjectProvider<BindingServiceProperties> groups(String outbox, String upstream) {
        var properties = new BindingServiceProperties();
        properties.setBindings(new HashMap<>(Map.of("consumeOutbox-in-0", group(outbox), "consumeUpstream-in-0", group(upstream))));
        return provider(properties);
    }

    private static BindingProperties group(String name) {
        var binding = new BindingProperties();
        binding.setGroup(name);
        return binding;
    }

    @Test
    void aShardInTheSameGroupsAsTheOthersIsTold(CapturedOutput output) {
        new ShardingNotices(definitions, true, false, groups("orchestrator-outbox", "orchestrator-upstream-a")).run(null);
        assertThat(output).contains("default consumer groups [orchestrator-outbox]:");
    }

    @Test
    void aShardWithGroupsOfItsOwnIsNot(CapturedOutput output) {
        new ShardingNotices(definitions, true, false, groups("orchestrator-outbox-a", "orchestrator-upstream-a")).run(null);
        assertThat(output).doesNotContain("consumer groups");
    }

    @Test
    void aShardedFleetIsToldWhichDefinitionsUseLocks(CapturedOutput output) throws Exception {
        var plain = definition("plain", STEPS.formatted(""));
        var step = definition("with-step", STEPS.formatted(
                ", {\"id\": \"l\", \"type\": \"LOCK\", \"name\": \"Lock\", \"preconditionStepId\": \"start\"}"));
        var whole = definition("with-process-lock", "\"processLock\": {\"key\": \"businessKey\"}, " + STEPS.formatted(""));
        when(definitions.findAll()).thenReturn(List.of(plain, step, whole));
        var notices = new ShardingNotices(definitions, true, false, NO_KAFKA);

        notices.run(null);
        assertThat(output).contains("[with-step, with-process-lock] use locks").doesNotContain("filter.enabled");

        notices.imported(plain);
        assertThat(output).doesNotContain("'plain' uses locks");
        notices.imported(whole);
        assertThat(output).contains("'with-process-lock' uses locks");
    }

    @Test
    void withoutShardingOnlyTheOptionWithoutEffectIsSaid(CapturedOutput output) throws Exception {
        var whole = definition("with-process-lock", "\"processLock\": {\"key\": \"businessKey\"}, " + STEPS.formatted(""));
        when(definitions.findAll()).thenReturn(List.of(whole));
        var notices = new ShardingNotices(definitions, false, true, groups("orchestrator-outbox", "orchestrator-upstream"));
        notices.run(null);
        notices.imported(whole);
        assertThat(output).contains("filter.enabled has no effect any more").doesNotContain("use locks", "uses locks", "consumer groups");
    }

    @Test
    void aDatabaseThatIsDownDoesNotStopTheStart(CapturedOutput output) {
        when(definitions.findAll()).thenThrow(new IllegalStateException("down"));
        new ShardingNotices(definitions, true, false, NO_KAFKA).run(null);
        assertThat(output).contains("Could not look for locks");
    }
}
