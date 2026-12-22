package io.mateu.workflow.domain.aggregates;

import io.mateu.core.infra.JsonSerializer;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StepBufferTest {

    private static Step start() {
        return new Step("start", "wd-1", StepType.START, "Start", null, null, null, null, false, null, null, null,
                null, null, 0, null, null, null, null, 0, 0, false, null, 0, null);
    }

    private static Step wait(StepType type, String buffer) {
        return new Step("wait", "wd-1", type, "Wait", null, "start", null, null, false, null, null, null,
                null, null, 0, null, "deposit-paid", "businessKey", null, 0, 0, false, null, 0, null)
                .withBuffer(buffer);
    }

    private static WorkflowDefinition definition(Step step) {
        return new WorkflowDefinition("wd-1", "Deposit", 1, null, false, 0, false, null, 0, List.of(start(), step));
    }

    @Test
    void aBufferIsAPositiveIsoDuration() {
        assertThat(wait(StepType.WAIT_FOR_MESSAGE, "PT24H").bufferTtl()).isEqualTo(Duration.ofHours(24));
        assertThat(wait(StepType.WAIT_FOR_MESSAGE, null).bufferTtl()).isNull();
        assertThat(wait(StepType.WAIT_FOR_MESSAGE, "PT0S").bufferTtl()).isNull();
        assertThat(wait(StepType.WAIT_FOR_MESSAGE, "tomorrow").bufferTtl()).isNull();
    }

    @Test
    void onlyAWaitForMessageMayDeclareOneAndItMustParse() {
        assertThatNoException().isThrownBy(() -> definition(wait(StepType.WAIT_FOR_MESSAGE, "P2D")).checkInvariants());
        assertThatThrownBy(() -> definition(wait(StepType.WAIT_FOR_MESSAGE, "2 days")).checkInvariants())
                .hasMessageContaining("not a positive ISO-8601 duration");
        assertThatThrownBy(() -> definition(wait(StepType.SEND_MESSAGE, "PT1H")).checkInvariants())
                .hasMessageContaining("only a WAIT_FOR_MESSAGE has");
    }

    @Test
    void aStepWithoutABufferSerialisesAsBefore() {
        assertThat(JsonSerializer.toJson(wait(StepType.WAIT_FOR_MESSAGE, null))).doesNotContain("buffer");
        assertThat(JsonSerializer.toJson(wait(StepType.WAIT_FOR_MESSAGE, "PT1H"))).contains("\"buffer\"");
    }
}
