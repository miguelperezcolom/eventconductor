package io.mateu.workflow.application.services;

import io.mateu.workflow.application.usecases.correlatemessage.CorrelateMessageCommand;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.infra.out.memory.InMemoryBufferedMessageRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MessageBufferTest {

    private static Step wait(String id, String messageName, String buffer) {
        return new Step(id, "wd-1", StepType.WAIT_FOR_MESSAGE, id, null, "start", null, null, false, null, null,
                null, null, null, 0, null, messageName, "businessKey", null, 0, 0, false, null, 0, null)
                .withBuffer(buffer);
    }

    private final MessageBuffer buffer = new MessageBuffer(new InMemoryBufferedMessageRepository(),
            new StaticListableBeanFactory().getBeanProvider(io.mateu.workflow.application.out.WorkflowDefinitionRepository.class),
            new StaticListableBeanFactory().getBeanProvider(VariableProtection.class));

    @Test
    void theLongestBufferDeclaredForANameWins() {
        var a = new WorkflowDefinition("a", "A", 1, null, false, 0, false, null, 0,
                List.of(wait("w1", "deposit-paid", "PT1H"), wait("w2", "other", null)));
        var b = new WorkflowDefinition("b", "B", 1, null, false, 0, false, null, 0,
                List.of(wait("w3", "deposit-paid", "P1D")));

        var ttls = MessageBuffer.ttls(List.of(a, b));

        assertThat(ttls).containsEntry("deposit-paid", Duration.ofDays(1)).doesNotContainKey("other");
    }

    @Test
    void aKeptMessageIsTakenOnceWithItsVariablesOriginAndSender() {
        var origin = new MessageReceived.EventOrigin("payments", "payment.captured", "psp", "evt-1");
        buffer.keep(new CorrelateMessageCommand("deposit-paid", "res-1", List.of(new Variable("amount", "120")), origin),
                Duration.ofHours(1));

        var taken = buffer.find("s1", "deposit-paid", "res-1", Duration.ofHours(1), m -> true).orElseThrow();
        assertThat(buffer.claim(taken, "s1")).isTrue();
        assertThat(buffer.claim(taken, "s2")).as("while s1 is completing with it").isFalse();
        buffer.used(taken);

        assertThat(taken.message().variables()).containsExactly(new Variable("amount", "120"));
        assertThat(taken.message().origin()).isEqualTo(origin);
        assertThat(buffer.find("s2", "deposit-paid", "res-1", Duration.ofHours(1), m -> true)).isEmpty();
    }

    @Test
    void aStepTakesOnlyWhatArrivedWithinItsOwnBuffer() throws InterruptedException {
        buffer.keep(new CorrelateMessageCommand("deposit-paid", "res-2", List.of()), Duration.ofHours(1));
        Thread.sleep(20);

        assertThat(buffer.find("s2", "deposit-paid", "res-2", Duration.ofMillis(5), m -> true)).isEmpty();
        assertThat(buffer.find("s2", "deposit-paid", "res-2", Duration.ofHours(1), m -> true)).isPresent();
    }

    @Test
    void aClaimedMessageThatCompletedNothingIsThereForTheNextStep() {
        buffer.keep(new CorrelateMessageCommand("deposit-paid", "res-4", List.of()), Duration.ofHours(1));
        var kept = buffer.find("s1", "deposit-paid", "res-4", Duration.ofHours(1), m -> true).orElseThrow();
        assertThat(buffer.claim(kept, "s1")).isTrue();
        assertThat(buffer.find("s2", "deposit-paid", "res-4", Duration.ofHours(1), m -> true)).isEmpty();

        buffer.release(kept);

        assertThat(buffer.find("s2", "deposit-paid", "res-4", Duration.ofHours(1), m -> true)).isPresent();
    }

    @Test
    void theListingLeavesThePayloadOut() {
        buffer.keep(new CorrelateMessageCommand("deposit-paid", "res-3", List.of(new Variable("card", "4111"))),
                Duration.ofHours(1));

        assertThat(buffer.recent(10, "deposit-paid")).singleElement()
                .satisfies(m -> assertThat(m.payload()).isNull());
    }
}
