package io.mateu.workflow.infra.out.async;

import io.mateu.workflow.application.out.DeadLetterPublisher;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.services.SensitiveFixtures;
import io.mateu.workflow.application.services.UnreadableProcesses;
import io.mateu.workflow.application.services.VariableProtection;
import io.mateu.workflow.crypto.AesGcmVariableCodec;
import io.mateu.workflow.crypto.UnknownEncryptionKeyException;
import io.mateu.workflow.crypto.VariableEncryption;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.ddd.DomainEventHandler;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.domain.ProcessCancellationRequested;
import io.mateu.workflow.dtos.events.domain.ProcessCreated;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.dtos.events.integration.ProcessCreationRequested;
import io.mateu.workflow.dtos.events.integration.TimeoutCheckRequested;
import io.mateu.workflow.infra.in.async.OrchestratorKafkaConsumerConfig;
import io.mateu.workflow.infra.in.async.processdomainevent.ProcessDomainEventUseCase;
import io.mateu.workflow.infra.in.async.processupstreamevent.ProcessUpstreamEventUseCase;
import io.mateu.workflow.infra.in.scheduler.SchedulerLock;
import io.mateu.workflow.infra.out.persistence.OutboxMessageEntity;
import io.mateu.workflow.infra.out.persistence.OutboxMessageEntityRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Kafka mode with an encryption key missing for a while: the events of the processes that need it wait, in their
 * order, the partition goes on with the others, and they are handled by themselves once the key is back.
 */
public class MissingKeyInKafkaModeTest {

    private JdbcTemplate jdbc;
    private TransactionTemplate transactions;
    private final DeadLetterPublisher deadLetters = mock(DeadLetterPublisher.class);
    private final VariableProtection protection =
            new VariableProtection(SensitiveFixtures.policies(SensitiveFixtures.keys(), null, null));

    /** The processes whose own row does not open on this node now, and those whose row is busy. */
    private final Set<String> closed = new HashSet<>();
    private final Set<String> busy = new HashSet<>();
    /** What needs a step that does not open by itself, by the value of the event. */
    private final Set<String> closedStep = new HashSet<>();
    private final List<String> handled = new ArrayList<>();
    private int races;

    private EventsWaitingForTheirKey waiting;
    private OrchestratorKafkaConsumerConfig consumers;
    private WaitingEventsPass pass;

    @BeforeEach
    void engine() {
        jdbc = new JdbcTemplate(database());
        transactions = new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
        waiting = new EventsWaitingForTheirKey(repository(), jdbc, transactions, protection,
                new UnreadableProcesses(processes(), protection));
        DomainEventHandler<DomainEvent> handler = new DomainEventHandler<>() {
            @Override
            public Class<? extends DomainEvent> eventClass() {
                return DomainEvent.class;
            }

            @Override
            public boolean canHandle(DomainEvent event) {
                return true;
            }

            @Override
            public void handle(DomainEvent event) {
                if (closed.contains(event.partitionKey())
                        || event instanceof ProcessCreated needs && closedStep.contains(needs.variables().getFirst().value())) {
                    throw new IllegalStateException(new UnknownEncryptionKeyException("later", "Key 'later' is missing."));
                }
                if (races > 0) {
                    races--;
                    throw new CannotAcquireLockException("somebody else got there first");
                }
                if (busy.contains(event.partitionKey())) {
                    throw new CannotAcquireLockException("busy");
                }
                handled.add(event.partitionKey() + (event instanceof ProcessCreated created
                        ? created.variables().getFirst().value() : " " + event.getClass().getSimpleName()));
            }
        };
        consumers = new OrchestratorKafkaConsumerConfig(new ProcessDomainEventUseCase(List.of(handler), protection),
                new ProcessUpstreamEventUseCase(List.of(handler), protection), transactions, deadLetters);
        ReflectionTestUtils.setField(consumers, "protection", protection);
        ReflectionTestUtils.setField(consumers, "waiting", waiting);
        anotherNode();
    }

    /** A new one for each test, with the outbox table. */
    protected DataSource database() {
        var database = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL;NON_KEYWORDS=TIMESTAMP", "sa", "");
        new JdbcTemplate(database).execute("CREATE TABLE outbox_message_entity (id VARCHAR(255) PRIMARY KEY, timestamp TIMESTAMP(6),"
                + " status VARCHAR(64), message_type VARCHAR(512), payload TEXT, partition_key VARCHAR(255), claimed_by VARCHAR(64))");
        return database;
    }

    /** The pass of a node that has not tried anything yet. */
    private void anotherNode() {
        pass = new WaitingEventsPass(waiting, consumers, SchedulerLock.LOCAL);
    }

    private ProcessRepository processes() {
        var processes = mock(ProcessRepository.class);
        when(processes.findById(any())).thenAnswer(call -> {
            String id = call.getArgument(0);
            if (!EventsWaitingForTheirKey.storable(id)) {
                throw new DataIntegrityViolationException("no column takes it");
            }
            if (busy.contains(id)) {
                throw new CannotAcquireLockException("busy");
            }
            if (closed.contains(id)) {
                throw new UnknownEncryptionKeyException("later", "Key 'later' is missing.");
            }
            return Optional.empty();
        });
        return processes;
    }

    private OutboxMessageEntityRepository repository() {
        var repository = mock(OutboxMessageEntityRepository.class);
        when(repository.existsById(any())).thenAnswer(call -> jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbox_message_entity WHERE id = ?", Integer.class, (Object) call.getArgument(0)) > 0);
        when(repository.save(any())).thenAnswer(call -> {
            OutboxMessageEntity row = call.getArgument(0);
            if (jdbc.update("UPDATE outbox_message_entity SET status = ?, claimed_by = ? WHERE id = ?", row.getStatus(),
                    row.getClaimedBy(), row.getId()) == 0) {
                jdbc.update("INSERT INTO outbox_message_entity (id, timestamp, status, message_type, payload, partition_key, claimed_by)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?)", row.getId(), Timestamp.valueOf(row.getTimestamp()), row.getStatus(),
                        row.getMessageType(), row.getPayload(), row.getPartitionKey(), row.getClaimedBy());
            }
            return row;
        });
        when(repository.findById(any())).thenAnswer(call -> jdbc.query("SELECT * FROM outbox_message_entity WHERE id = ?",
                new BeanPropertyRowMapper<>(OutboxMessageEntity.class), (Object) call.getArgument(0)).stream().findFirst());
        when(repository.findAllById(any())).thenAnswer(call -> {
            var rows = new ArrayList<OutboxMessageEntity>();
            for (Object id : (Iterable<?>) call.getArgument(0)) {
                rows.addAll(jdbc.query("SELECT * FROM outbox_message_entity WHERE id = ?",
                        new BeanPropertyRowMapper<>(OutboxMessageEntity.class), id));
            }
            Collections.reverse(rows); // it promises no order
            return rows;
        });
        return repository;
    }

    private static DomainEvent event(String process, String value) {
        return new ProcessCreated(process, List.of(new Variable("n", value)));
    }

    private static String sealedElsewhere(String keyId) {
        return new VariableEncryption(new AesGcmVariableCodec(keyId, Map.of(keyId, new byte[32]))).seal("x");
    }

    private static Message<List<DomainEvent>> batch(int offset, DomainEvent... events) {
        var n = events.length;
        return MessageBuilder.withPayload(Arrays.asList(events))
                .setHeader(KafkaHeaders.RECEIVED_TOPIC, Collections.nCopies(n, "t"))
                .setHeader(KafkaHeaders.RECEIVED_PARTITION, Collections.nCopies(n, 0))
                .setHeader(KafkaHeaders.OFFSET, java.util.stream.LongStream.range(offset, offset + n).boxed().toList())
                .setHeader(KafkaHeaders.RECEIVED_TIMESTAMP, Collections.nCopies(n, 1L)).build();
    }

    private int waitingRows() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM outbox_message_entity WHERE status = 'WaitingForKey'", Integer.class);
    }

    @Test
    void theProcessWaitsInItsOrderAndTheOthersGoOn() {
        closed.add("P");
        consumers.consumeOutbox().accept(batch(0, event("P", "1"), event("Q", "1"), event("P", "2")));
        consumers.consumeUpstream().accept(batch(0, event("P", "u")));

        assertThat(handled).containsExactly("Q1");
        assertThat(pass.runOnce()).isZero();
        assertThat(waitingRows()).isEqualTo(3);

        // The key comes with another node. What arrives before it has gone through the queue stays behind it.
        closed.clear();
        consumers.consumeOutbox().accept(batch(3, event("P", "3"), event("Q", "2")));
        assertThat(handled).containsExactly("Q1", "Q2");
        anotherNode();
        assertThat(pass.runOnce()).isEqualTo(4);

        assertThat(handled.stream().filter(h -> h.matches("P\\d"))).containsExactly("P1", "P2", "P3");
        assertThat(handled).contains("Pu");
        assertThat(waitingRows()).isZero();
        consumers.consumeOutbox().accept(batch(5, event("P", "4")));
        assertThat(handled).endsWith("P4");
        verify(deadLetters, never()).park(any(), any(), any());
    }

    @Test
    void whatWasHandledBeforeTheEventThatNeedsTheKeyIsNotKept() {
        closedStep.add("2");
        consumers.consumeOutbox().accept(batch(0, event("P", "1"), event("P", "2"), event("P", "3")));

        // Twice: with the others, in a transaction that is undone, and by itself.
        assertThat(handled).containsExactly("P1", "P1");
        assertThat(waitingRows()).isEqualTo(2);
    }

    /** Nothing says that its key will ever come, and the good answers of its process must not wait for it. */
    @ParameterizedTest
    @ValueSource(strings = {"outbox", "upstream", "messages"})
    void anEventThatDoesNotOpenThoughItsProcessDoesIsParkedAndHoldsNothing(String source) {
        var consumer = switch (source) {
            case "outbox" -> consumers.consumeOutbox();
            case "upstream" -> consumers.consumeUpstream();
            default -> consumers.consumeMessages();
        };
        var closedItself = event("P", sealedElsewhere("later"));
        consumer.accept(batch(0, closedItself, event("P", "2"), new TimeoutCheckRequested("P"), CANCEL, event("Q", "1")));
        consumer.accept(batch(5, event("P", "3")));

        verify(deadLetters).park(eq(closedItself), any(), eq(source));
        assertThat(handled).containsExactlyInAnyOrder("P2", "P TimeoutCheckRequested", "P ProcessCancellationRequested", "Q1", "P3")
                .containsSubsequence("P2", "P TimeoutCheckRequested", "P ProcessCancellationRequested", "P3");
        assertThat(waitingRows()).isZero();
    }

    /** There is no process yet whose key could be missing. */
    @Test
    void aStartOrAMessageThatDoesNotOpenIsParkedAndHoldsNothing() {
        var sealed = List.of(new Variable("n", sealedElsewhere("later")));
        var start = new ProcessCreationRequested("wf", "B", sealed);
        var message = new MessageReceived("paid", "B", sealed).withDeliveryId("1");
        consumers.consumeUpstream().accept(batch(0, start, message, new ProcessCancellationRequested("B")));

        verify(deadLetters).park(eq(start), any(), eq("upstream"));
        verify(deadLetters).park(eq(message), any(), eq("upstream"));
        assertThat(handled).containsExactly("B ProcessCancellationRequested");
        assertThat(waitingRows()).isZero();
    }

    @Test
    void anAnswerSealedWithTheKeyItsProcessNeedsTooWaitsStillSealed() {
        closed.add("P");
        consumers.consumeUpstream().accept(batch(0, event("P", sealedElsewhere("later")), event("P", "2")));

        assertThat(waitingRows()).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT payload FROM outbox_message_entity ORDER BY timestamp", String.class).getFirst())
                .contains("ec:enc:v1:later:");
        verify(deadLetters, never()).park(any(), any(), any());
    }

    @Test
    void ifOnlyTheProcessOpensAgainTheAnswerThatDoesNotIsParkedAndTheRestGoesOn() {
        closed.add("P");
        consumers.consumeUpstream().accept(batch(0, event("P", sealedElsewhere("never")), event("P", "2"), CANCEL));
        assertThat(pass.runOnce()).isZero();
        assertThat(waitingRows()).isEqualTo(3);

        closed.clear();
        anotherNode();
        assertThat(pass.runOnce()).isEqualTo(3);
        verify(deadLetters).park(any(), any(), eq("upstream"));
        assertThat(handled).containsExactly("P2", "P ProcessCancellationRequested");
    }

    @Test
    void whetherItsProcessOpensCannotBeAskedNowSoItIsDeliveredAgain() {
        busy.add("P");

        assertThatThrownBy(() -> consumers.consumeUpstream().accept(batch(0, event("P", sealedElsewhere("later")))));
        verify(deadLetters, never()).park(any(), any(), any());
    }

    @Test
    void aBatchDeliveredTwiceIsKeptOnce() {
        closed.add("P");
        consumers.consumeOutbox().accept(batch(0, event("P", "1"), event("P", "2")));
        consumers.consumeOutbox().accept(batch(0, event("P", "1"), event("P", "2"), event("P", "3")));

        assertThat(waitingRows()).isEqualTo(3);
    }

    @Test
    void moreThanOneReadHoldsAreAllTried() {
        for (int i = 0; i < WaitingEventsPass.BATCH + 20; i++) {
            closed.add("P" + i);
            consumers.consumeOutbox().accept(batch(i, event("P" + i, "1")));
        }
        closed.remove("P" + (WaitingEventsPass.BATCH + 19));

        assertThat(pass.runOnce()).as("the one behind a full read of those that cannot go").isEqualTo(1);
    }

    @Test
    void aFailureOfTheMomentLeavesTheRestForTheNextPassInOrder() {
        closed.add("P");
        consumers.consumeOutbox().accept(batch(0, event("P", "1"), event("P", "2")));
        closed.clear();
        busy.add("P");
        assertThat(pass.runOnce()).isZero();
        assertThat(waitingRows()).isEqualTo(2);

        busy.clear();
        assertThat(pass.runOnce()).isEqualTo(2);
        assertThat(handled).containsExactly("P1", "P2");
    }

    @Test
    void losingARaceDoesNotStopThePass() {
        closed.add("P");
        consumers.consumeOutbox().accept(batch(0, event("P", "1"), event("P", "2")));
        closed.clear();
        races = WaitingEventsPass.RACES - 1;

        assertThat(pass.runOnce()).isEqualTo(2);
        assertThat(handled).containsExactly("P1", "P2");
    }

    @Test
    void aRowThatCannotBeReadIsSetAsideAsDefective() {
        closed.add("P");
        consumers.consumeOutbox().accept(batch(0, event("P", "1")));
        jdbc.update("UPDATE outbox_message_entity SET message_type = 'java.lang.String'");

        assertThat(pass.runOnce()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM outbox_message_entity", String.class)).isEqualTo("Error");
    }

    /** With no database to keep it in, or no key configured at all, it is parked as any event that cannot be handled. */
    @Test
    void withNowhereToWaitItIsParked() {
        ReflectionTestUtils.setField(consumers, "waiting", null);
        closed.add("P");
        consumers.consumeOutbox().accept(batch(0, event("P", "1")));

        verify(deadLetters).park(any(), any(), eq("outbox"));
    }

    @Test
    void itCannotBeStoredNowSoItIsDeliveredAgain() {
        closed.add("P");
        doThrow(new CannotAcquireLockException("busy")).when(waiting.repository).save(any());

        assertThatThrownBy(() -> consumers.consumeOutbox().accept(batch(0, event("P", "1"))));
        verify(deadLetters, never()).park(any(), any(), any());
    }

    @Test
    void whatTheDatabaseRefusesToKeepIsParkedByItself() {
        closed.add("P");
        var refused = event("P", "x");
        doThrow(new DataIntegrityViolationException("too long")).when(waiting.repository)
                .save(argThat(row -> row != null && row.getPayload().contains("\"x\"")));
        consumers.consumeOutbox().accept(batch(0, event("P", "1"), refused, event("P", "2"), event("Q", "1")));

        verify(deadLetters).park(eq(refused), any(), eq("outbox"));
        assertThat(waitingRows()).isEqualTo(2);
        assertThat(handled).containsExactly("Q1");
    }

    static List<String> keysNoColumnTakes() {
        return List.of("a\0b", "\0", "k".repeat(256), "k".repeat(100_000), "a\ud800b", "\udc00", "");
    }

    /** Its event is defective, or not, for its handler to say. To look for the key must not stop the partition. */
    @ParameterizedTest
    @MethodSource("keysNoColumnTakes")
    void aKeyNoColumnTakesDoesNotHoldUpTheOthers(String key) {
        closed.add("P");
        consumers.consumeUpstream().accept(batch(0, event("P", "1")));
        consumers.consumeUpstream().accept(batch(1, event("P", "2"), event(key, "1"), event("Q", "1")));

        assertThat(handled).containsExactly(key + "1", "Q1");
        assertThat(waitingRows()).isEqualTo(2);
    }

    @ParameterizedTest
    @MethodSource("keysNoColumnTakes")
    void norWhenItIsSealedWithAMissingKeyToo(String key) {
        consumers.consumeUpstream().accept(batch(0, event(key, sealedElsewhere("later")), event("Q", "1")));

        assertThat(handled).containsExactly("Q1");
        verify(deadLetters).park(any(), any(), eq("upstream"));
        assertThat(waitingRows()).isZero();
    }

    /** Some collations take these for one. */
    @Test
    void keysThatAreAlmostTheSameAreNotMixed() {
        closed.addAll(List.of("Key", "key ", "k\u00e9y"));
        consumers.consumeOutbox().accept(batch(0, event("Key", "1"), event("key ", "1"), event("k\u00e9y", "1")));
        consumers.consumeOutbox().accept(batch(3, event("key", "1")));
        consumers.consumeOutbox().accept(batch(4, event("key ", "2"), event("key", "2"), event("Key", "2")));

        assertThat(handled).containsExactly("key1", "key2");
        assertThat(waitingRows()).isEqualTo(5);
        closed.clear();
        assertThat(pass.runOnce()).isEqualTo(5);
        assertThat(handled).containsSubsequence("Key1", "Key2").containsSubsequence("key 1", "key 2");
    }

    private static final DomainEvent CANCEL = new ProcessCancellationRequested(null, "P");

    @Test
    void whileTheProcessDoesNotOpenItsCancellationWaitsInItsPlaceAndTheChecksAreNotKept() {
        closed.add("P");
        consumers.consumeUpstream().accept(batch(0, event("P", "1"), new TimeoutCheckRequested("P"), CANCEL));
        for (int scan = 0; scan < 50; scan++) {
            consumers.consumeUpstream().accept(batch(3 + scan, new TimeoutCheckRequested("P")));
        }
        assertThat(waitingRows()).isEqualTo(2);
        closed.clear();
        // The answer is in, though not handled yet: its step must not time out.
        consumers.consumeUpstream().accept(batch(60, new TimeoutCheckRequested("P")));
        assertThat(handled).isEmpty();

        assertThat(pass.runOnce()).isEqualTo(2);
        assertThat(handled).containsExactly("P1", "P ProcessCancellationRequested");
    }

    @Test
    void theBackgroundPassGoesOnWithThemAndStops() throws Exception {
        closed.add("P");
        consumers.consumeOutbox().accept(batch(0, event("P", "1")));
        closed.clear();
        pass.start();
        try {
            for (int i = 0; i < 300 && waitingRows() > 0; i++) {
                Thread.sleep(100);
            }
            assertThat(waitingRows()).isZero();
        } finally {
            pass.stop();
        }
    }
}
