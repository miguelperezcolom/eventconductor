package io.mateu.workflow.kafka;

import org.apache.kafka.common.errors.TopicAuthorizationException;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.MessageDeliveryException;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TopicReachTest {

    private final AtomicLong now = new AtomicLong(1);
    private final List<String> asked = new ArrayList<>();
    private final List<String> sent = new ArrayList<>();
    private String answer;

    private final TopicReach reach = new TopicReach(topic -> {
        asked.add(topic);
        return answer;
    }, binding -> binding, Duration.ofSeconds(5), now::get);

    private void send(String topic) {
        reach.send(topic, () -> sent.add(topic));
    }

    private void after(Duration time) {
        now.addAndGet(time.toNanos());
    }

    @Test
    void aTopicThatIsThereIsAskedForOnce() {
        send("work");
        send("work");
        assertThat(asked).containsExactly("work");
        assertThat(sent).hasSize(2);
    }

    @Test
    void aMissingTopicIsFinalOnlyPastTheGraceAndIsNeverSentTo() {
        answer = "it does not exist";
        assertThatThrownBy(() -> send("gone")).isInstanceOf(TopicReach.NotYetException.class)
                .matches(e -> !PermanentSendFailures.isPermanent(e));
        after(Duration.ofSeconds(6));
        assertThatThrownBy(() -> send("gone")).matches(PermanentSendFailures::isPermanent)
                .hasMessageContaining("gone").hasMessageContaining("it does not exist");
        assertThat(sent).isEmpty();
    }

    @Test
    void theNextOnesFailAtOnceWithoutAsking() {
        answer = "it does not exist";
        assertThatThrownBy(() -> send("gone"));
        after(Duration.ofSeconds(6));
        assertThatThrownBy(() -> send("gone"));
        asked.clear();
        after(Duration.ofSeconds(1));
        assertThatThrownBy(() -> send("gone")).matches(PermanentSendFailures::isPermanent);
        assertThat(asked).isEmpty();
    }

    @Test
    void aTopicCreatedMeanwhileIsSentTo() {
        answer = "it does not exist";
        assertThatThrownBy(() -> send("new"));
        after(Duration.ofSeconds(1));
        answer = null;
        send("new");
        assertThat(sent).containsExactly("new");
    }

    @Test
    void aTopicCreatedAfterItWasFinalIsSentTo() {
        answer = "it does not exist";
        assertThatThrownBy(() -> send("late"));
        after(Duration.ofSeconds(6));
        assertThatThrownBy(() -> send("late")).matches(PermanentSendFailures::isPermanent);
        answer = null;
        after(TopicReach.ASK_AGAIN);
        send("late");
        assertThat(sent).containsExactly("late");
    }

    @Test
    void aDeniedTopicIsFinalPastTheGrace() {
        Runnable denied = () -> {
            throw new MessageDeliveryException(null, "failed", new TopicAuthorizationException("closed"));
        };
        assertThatThrownBy(() -> reach.send("closed", denied)).isInstanceOf(TopicReach.NotYetException.class);
        after(Duration.ofSeconds(6));
        assertThatThrownBy(() -> reach.send("closed", denied)).matches(PermanentSendFailures::isPermanent);
    }

    @Test
    void aBrokerThatIsAwayIsNeverFinal() {
        var away = new MessageDeliveryException("no answer");
        for (int i = 0; i < 5; i++) {
            assertThatThrownBy(() -> reach.send("work", () -> {
                throw away;
            })).isSameAs(away).matches(e -> !PermanentSendFailures.isPermanent(e));
            after(Duration.ofMinutes(1));
        }
    }

    @Test
    void withoutAProbeTheTopicIsLeftToTheBinder() {
        new TopicReach(null, binding -> binding, Duration.ZERO).send("created-on-demand", () -> sent.add("x"));
        assertThat(sent).containsExactly("x");
    }
}
