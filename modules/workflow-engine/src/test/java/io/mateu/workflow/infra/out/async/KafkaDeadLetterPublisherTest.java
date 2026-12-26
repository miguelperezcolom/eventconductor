package io.mateu.workflow.infra.out.async;

import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.ddd.DomainEvent;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageHeaders;
import org.springframework.util.MimeTypeUtils;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * What a dead letter looks like on the wire. The body has to stay the original, replayable as it is;
 * everything about the failure travels in headers; and the record keeps its process's partition key,
 * so a replay reaches the pod that owns the process.
 */
@org.junit.jupiter.api.extension.ExtendWith(org.springframework.boot.test.system.OutputCaptureExtension.class)
class KafkaDeadLetterPublisherTest {

    @Test
    void theLogTellsWhatWasParkedAndNotTheWholeOfIt(org.springframework.boot.test.system.CapturedOutput output) {
        var event = new io.mateu.workflow.dtos.events.integration.MessageReceived("paid", "order-7",
                java.util.List.of(new io.mateu.workflow.dtos.Variable("document", "x".repeat(1_500_000))));

        publisher.park(event, new IllegalStateException("too large"), "upstream");

        assertThat(output.getAll()).contains("MessageReceived", "order-7", "too large");
        assertThat(output.getAll().lines().mapToInt(String::length).max().orElse(0)).isLessThan(10_000);
        assertThat(sent().getPayload()).isSameAs(event);
    }

    private final StreamBridge streamBridge = mock(StreamBridge.class);

    {
        // The broker takes it, as it does when nothing is wrong.
        org.mockito.Mockito.when(streamBridge.send(any(), any())).thenReturn(true);
    }
    private final WorkflowMetrics metrics = mock(WorkflowMetrics.class);
    private final KafkaDeadLetterPublisher publisher = new KafkaDeadLetterPublisher(streamBridge, metrics);

    record Keyed(String processId) implements DomainEvent {
        @Override
        public String partitionKey() {
            return processId;
        }
    }

    record Unkeyed(String payload) implements DomainEvent {
    }

    private Message<?> sent() {
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Message<?>> captor = (ArgumentCaptor) ArgumentCaptor.forClass(Message.class);
        verify(streamBridge).send(eq(KafkaDeadLetterPublisher.BINDING), captor.capture());
        return captor.getValue();
    }

    @Test
    void anEventIsParkedUntouchedWithTheFailureInHeadersAndItsProcessKey() {
        var event = new Keyed("process-7");

        publisher.park(event, new IllegalStateException("step not found"), "upstream");

        var message = sent();
        assertThat(KafkaDeadLetterPublisher.BINDING).isEqualTo("deadLetter");
        assertThat(message.getPayload()).isSameAs(event);
        var headers = message.getHeaders();
        assertThat(headers.get("x-dead-letter-source")).isEqualTo("upstream");
        assertThat(headers.get("x-dead-letter-reason")).isEqualTo(IllegalStateException.class.getName());
        assertThat(headers.get("x-dead-letter-message")).isEqualTo("step not found");
        assertThat(headers.get("x-dead-letter-process")).isEqualTo("process-7");
        assertThat(headers.get(KafkaHeaders.KEY)).isEqualTo("process-7".getBytes(StandardCharsets.UTF_8));
        assertThat(headers).doesNotContainKey("x-dead-letter-unreadable");
        verify(metrics).eventDeadLettered("upstream");
    }

    @Test
    void anEventWithoutAProcessGoesWithoutAKey() {
        publisher.park(new Unkeyed("x"), new RuntimeException(), "outbox");

        var headers = sent().getHeaders();
        assertThat(headers).doesNotContainKey(KafkaHeaders.KEY);
        assertThat(headers.get("x-dead-letter-process")).isEqualTo("null");
        // A cause with no message still says so, rather than dropping the header.
        assertThat(headers.get("x-dead-letter-message")).isEqualTo("null");
        verify(metrics).eventDeadLettered("outbox");
    }

    @Test
    void aBlankProcessKeyIsNotAKey() {
        publisher.park(new Keyed("  "), new RuntimeException("boom"), "upstream");

        assertThat(sent().getHeaders()).doesNotContainKey(KafkaHeaders.KEY);
    }

    @Test
    void anUnreadableRecordIsParkedAsTheOriginalBytes() {
        var bytes = "{not json".getBytes(StandardCharsets.UTF_8);

        publisher.parkUnreadable(bytes, new IllegalArgumentException("Unexpected character"), "upstream");

        var message = sent();
        assertThat(message.getPayload()).isSameAs(bytes);
        var headers = message.getHeaders();
        // Octet stream, or the JSON converter would re-encode the bytes and the letter would not replay.
        assertThat(headers.get(MessageHeaders.CONTENT_TYPE)).isEqualTo(MimeTypeUtils.APPLICATION_OCTET_STREAM_VALUE);
        assertThat(headers.get("x-dead-letter-source")).isEqualTo("upstream");
        assertThat(headers.get("x-dead-letter-reason")).isEqualTo(IllegalArgumentException.class.getName());
        assertThat(headers.get("x-dead-letter-message")).isEqualTo("Unexpected character");
        assertThat(headers.get("x-dead-letter-unreadable")).isEqualTo("true");
        // Nobody could parse it, so it belongs to no process: no key, no process header.
        assertThat(headers).doesNotContainKeys(KafkaHeaders.KEY, "x-dead-letter-process");
        verify(metrics).eventDeadLettered("upstream");
    }

    @Test
    void anUnreadableRecordWithNoCauseStillSaysWhy() {
        publisher.parkUnreadable(new byte[]{1, 2, 3}, null, "outbox");

        var headers = sent().getHeaders();
        assertThat(headers.get("x-dead-letter-reason")).isEqualTo("unreadable");
        assertThat(headers.get("x-dead-letter-message")).isEqualTo("the record could not be converted to an event");
        verify(metrics).eventDeadLettered("outbox");
        verify(streamBridge).send(eq("deadLetter"), any(Message.class));
    }

    @Test
    void aDeadLetterTheBrokerRefusesIsAnExceptionSoTheRecordIsNotCommitted() {
        org.mockito.Mockito.when(streamBridge.send(any(), any())).thenReturn(false);
        var publisher = new KafkaDeadLetterPublisher(streamBridge, metrics);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> publisher.parkUnreadable(
                        "not json".getBytes(java.nio.charset.StandardCharsets.UTF_8), new IllegalStateException("x"), "upstream"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("did not accept a dead letter");
    }

    /** Refused for its size, it would be redelivered for ever and hold back every record behind it. */
    @Test
    void aDeadLetterTheBrokerWillNeverTakeIsReplacedByAnOutline() {
        org.mockito.Mockito.when(streamBridge.send(any(), any())).thenThrow(new org.springframework.messaging.MessageHandlingException(
                org.springframework.messaging.support.MessageBuilder.withPayload("x").build(),
                new org.apache.kafka.common.errors.RecordTooLargeException("too large"))).thenReturn(true);

        publisher.park(new Keyed("process-7"), new IllegalStateException("x".repeat(5_000)), "upstream");

        var outline = lastSent();
        assertThat(new String((byte[]) outline.getPayload(), StandardCharsets.UTF_8))
                .contains(Keyed.class.getName()).contains("upstream").contains("process-7");
        assertThat(outline.getHeaders().get("x-dead-letter-truncated")).isEqualTo("true");
        assertThat(outline.getHeaders().get("x-dead-letter-process")).isEqualTo("process-7");
        assertThat((String) outline.getHeaders().get("x-dead-letter-message")).hasSizeLessThan(2_100);
    }

    @Test
    void anUnreadableRecordTheBrokerWillNeverTakeIsReplacedByAnOutlineToo() {
        org.mockito.Mockito.when(streamBridge.send(any(), any())).thenThrow(new org.springframework.messaging.MessageHandlingException(
                org.springframework.messaging.support.MessageBuilder.withPayload("x").build(),
                new org.apache.kafka.common.errors.RecordTooLargeException("too large"))).thenReturn(true);

        publisher.parkUnreadable(new byte[]{1, 2, 3}, null, "outbox");

        assertThat(new String((byte[]) lastSent().getPayload(), StandardCharsets.UTF_8)).contains("3 bytes");
    }

    @Test
    void aBrokerThatIsAwayStillThrows() {
        org.mockito.Mockito.when(streamBridge.send(any(), any())).thenThrow(new IllegalStateException("away"));

        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> publisher.park(new Keyed("p"), new RuntimeException("boom"), "upstream")).hasMessage("away");
    }

    private Message<?> lastSent() {
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<Message<?>> captor = (ArgumentCaptor) ArgumentCaptor.forClass(Message.class);
        verify(streamBridge, org.mockito.Mockito.times(2)).send(eq(KafkaDeadLetterPublisher.BINDING), captor.capture());
        return captor.getValue();
    }
}
