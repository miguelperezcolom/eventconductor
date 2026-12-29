package io.mateu.workflow.application.services;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.util.List;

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

    @Test
    void aShardedFleetIsToldWhichDefinitionsUseLocks(CapturedOutput output) throws Exception {
        var plain = definition("plain", STEPS.formatted(""));
        var step = definition("with-step", STEPS.formatted(
                ", {\"id\": \"l\", \"type\": \"LOCK\", \"name\": \"Lock\", \"preconditionStepId\": \"start\"}"));
        var whole = definition("with-process-lock", "\"processLock\": {\"key\": \"businessKey\"}, " + STEPS.formatted(""));
        when(definitions.findAll()).thenReturn(List.of(plain, step, whole));
        var notices = new ShardingNotices(definitions, true, false);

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
        var notices = new ShardingNotices(definitions, false, true);
        notices.run(null);
        notices.imported(whole);
        assertThat(output).contains("filter.enabled has no effect any more").doesNotContain("use locks", "uses locks");
    }

    @Test
    void aDatabaseThatIsDownDoesNotStopTheStart(CapturedOutput output) {
        when(definitions.findAll()).thenThrow(new IllegalStateException("down"));
        new ShardingNotices(definitions, true, false).run(null);
        assertThat(output).contains("Could not look for locks");
    }
}
