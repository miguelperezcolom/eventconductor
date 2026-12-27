package io.mateu.workflow.infra.out.async;

import io.mateu.core.infra.JsonSerializer;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.application.services.SensitiveFixtures;
import io.mateu.workflow.application.services.SensitiveVariablePolicies;
import io.mateu.workflow.application.services.VariableProtection;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.domain.ProcessCreated;
import io.mateu.workflow.infra.out.persistence.DbLockDialect;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.cloud.stream.function.StreamBridge;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.Message;

import java.sql.Connection;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The two forms in which the relay puts an event on the broker, and that a consumer reads either. */
class OutboxRelaySealedEventsTest {

    private final SensitiveVariablePolicies policies = SensitiveFixtures.policies(SensitiveFixtures.keys(), null, null);
    private final VariableProtection protection = new VariableProtection(policies);

    private static ProcessCreated event(String amount) {
        return new ProcessCreated("p1", List.of(new Variable("cardNumber", SensitiveFixtures.CARD), new Variable("amount", amount)));
    }

    @Test
    void anEventGoesToTheBrokerWithItsSensitiveValuesSealedWhenEveryEngineReadsThem() throws Exception {
        var event = event("120");
        var published = published(event, true);
        assertThat(JsonSerializer.toJson(published)).contains("ec:enc:v1:test-key:").contains("120").doesNotContain(SensitiveFixtures.CARD);
        assertThat(protection.openEvent(published)).isEqualTo(event);
    }

    /** What an engine before 2.60.0 reads, which does not open what comes by its own topic. */
    @Test
    void anEventGoesAsEarlierVersionsReadItUntilThen() throws Exception {
        var event = event("120");
        var published = published(event, false);
        assertThat(published).isEqualTo(event);
        assertThat(protection.openEvent(published)).isEqualTo(event);
    }

    /** A worker may answer with a text that looks sealed and is not: reading it back must not fail for a key nobody has. */
    @Test
    void aTextThatLooksSealedIsReadBackAsItIsInBothForms() throws Exception {
        var event = event("ec:enc:v1:nokey:AAAA");
        assertThat(protection.openEvent(published(event, true))).isEqualTo(event);
        assertThat(protection.openEvent(published(event, false))).isEqualTo(event);
    }

    @SuppressWarnings("unchecked")
    private DomainEvent published(DomainEvent event, boolean sealOutboxTopic) throws Exception {
        policies.of(SensitiveFixtures.process("p1"));
        var drain = mock(OutboxDrain.class);
        drain.protection = protection;
        var once = new AtomicBoolean();
        when(drain.drain(anyInt(), any())).thenAnswer(call -> {
            if (once.compareAndSet(false, true)) {
                call.getArgument(1, Consumer.class).accept(event);
                return new OutboxDrain.Result(1, 1);
            }
            return new OutboxDrain.Result(0, 0);
        });
        var dialect = mock(DbLockDialect.class);
        when(dialect.tryRelayGate(any())).thenReturn(true);
        var jdbc = mock(JdbcTemplate.class);
        when(jdbc.execute(any(ConnectionCallback.class))).thenAnswer(call ->
                ((ConnectionCallback<Object>) call.getArgument(0)).doInConnection(mock(Connection.class)));
        var broker = mock(StreamBridge.class);
        when(broker.send(anyString(), any())).thenReturn(true);
        var relay = new OutboxRelay(drain, new OutboxSignal(), mock(WorkflowMetrics.class), broker, jdbc, dialect,
                mock(io.mateu.workflow.application.services.messagerouting.MessageRouter.class),
                new io.mateu.workflow.infra.config.EventDestinationsProperties());
        relay.pollIntervalMs = 50;
        relay.batchSize = 10;
        relay.sealOutboxTopic = sealOutboxTopic;
        relay.iterate();
        try {
            var sent = ArgumentCaptor.forClass(Object.class);
            verify(broker, timeout(5_000)).send(anyString(), sent.capture());
            var payload = sent.getValue() instanceof Message<?> message ? message.getPayload() : sent.getValue();
            return (DomainEvent) (payload instanceof List<?> batch ? batch.getFirst() : payload);
        } finally {
            relay.stop();
        }
    }
}
