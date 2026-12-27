package io.mateu.workflow.infra.out.async;

import io.mateu.core.infra.JsonSerializer;
import io.mateu.workflow.application.out.WorkflowMetrics;
import io.mateu.workflow.application.out.WorkflowTracing;
import io.mateu.workflow.application.services.SensitiveFixtures;
import io.mateu.workflow.application.services.VariableProtection;
import io.mateu.workflow.crypto.SensitiveNames;
import io.mateu.workflow.crypto.VariableEncryption;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.domain.ProcessCreated;
import io.mateu.workflow.infra.out.persistence.DbLockDialect;
import io.mateu.workflow.infra.out.persistence.OutboxMessageEntity;
import io.mateu.workflow.infra.out.persistence.OutboxMessageEntityRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Outbox rows sealed with a key this node does not have: they wait for it, in their order, and nobody waits for them. */
class OutboxMissingKeyTest {

    private static final String CLAIM = "SELECT id FROM outbox WHERE status = 'Pending' LIMIT ?";
    private static final LocalDateTime T0 = LocalDateTime.now().minusMinutes(1);

    private final OutboxMessageEntityRepository repository = mock(OutboxMessageEntityRepository.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final DbLockDialect dialect = mock(DbLockDialect.class);
    private final TransactionTemplate transactions = mock(TransactionTemplate.class);
    private final VariableEncryption keys = SensitiveFixtures.keys();
    private final AtomicLong millis = new AtomicLong();
    private OutboxDrain drain;

    @BeforeEach
    void setUp() {
        when(transactions.execute(any())).thenAnswer(call ->
                call.getArgument(0, TransactionCallback.class).doInTransaction(null));
        when(dialect.claimPendingOutboxSql()).thenReturn(CLAIM);
        drain = new OutboxDrain(repository, WorkflowTracing.NOOP, WorkflowMetrics.NOOP, jdbc, dialect, transactions);
        drain.protection = new VariableProtection(SensitiveFixtures.policies(keys, null, null));
    }

    private static OutboxMessageEntity row(String id, String processId, int seconds, VariableEncryption sealedWith) {
        var event = new ProcessCreated(processId, List.of(new Variable("cardNumber", "4111")));
        var json = JsonSerializer.toJson(event);
        if (sealedWith != null) {
            json = new VariableProtection(SensitiveFixtures.policies(sealedWith, null, null))
                    .sealPayload(json, SensitiveNames.of(List.of("cardNumber")));
        }
        var row = new OutboxMessageEntity(id, T0.plusSeconds(seconds), "Pending", event.getClass().getName(), json, null);
        row.setPartitionKey(processId);
        return row;
    }

    private static VariableEncryption otherKey() {
        return new VariableEncryption(new io.mateu.workflow.crypto.AesGcmVariableCodec("former",
                java.util.Map.of("former", new byte[32])));
    }

    @SuppressWarnings("unchecked")
    private void pending(OutboxMessageEntity... rows) {
        var ids = java.util.Arrays.stream(rows).map(OutboxMessageEntity::getId).toList();
        when(jdbc.query(startsWith("SELECT id FROM outbox"), any(PreparedStatementSetter.class), any(RowMapper.class))).thenReturn(ids);
        when(repository.findAllById(any())).thenReturn(new ArrayList<>(List.of(rows)));
        when(jdbc.query(argThat((String sql) -> sql != null && sql.contains("partition_key IN")),
                any(PreparedStatementSetter.class), any(RowMapper.class))).thenReturn((List) java.util.Arrays.stream(rows)
                .map(row -> new OutboxKeyOrder.Row(row.getId(), row.getPartitionKey(), row.getTimestamp())).toList());
    }

    @Test
    void aRowWhoseKeyIsMissingStaysPendingWithWhatFollowsItAndTheOthersGo() {
        var p1 = row("p1", "P", 1, otherKey());
        var p2 = row("p2", "P", 2, null);
        var q1 = row("q1", "Q", 3, keys);
        pending(p1, p2, q1);
        var delivered = new ArrayList<String>();

        var result = drain.drain(10, event -> delivered.add(event.partitionKey()));

        assertThat(delivered).containsExactly("Q");
        assertThat(p1.getStatus()).isEqualTo("Pending");
        assertThat(p2.getStatus()).as("it would overtake p1").isEqualTo("Pending");
        assertThat(q1.getStatus()).isEqualTo("Sent");
        assertThat(result.settled()).isEqualTo(1);
        assertThat(result.heldBack()).isEqualTo(2);
    }

    @Test
    void aRowThatWasAlteredIsDefective() {
        var altered = row("p1", "P", 1, keys);
        // The key is the right one, and what it opens is not what it sealed.
        var at = altered.getPayload().indexOf("ec:enc:v1:test-key:") + "ec:enc:v1:test-key:".length() + 20;
        var other = altered.getPayload().charAt(at) == 'A' ? 'B' : 'A';
        altered.setPayload(altered.getPayload().substring(0, at) + other + altered.getPayload().substring(at + 1));
        pending(altered);

        drain.drain(10, event -> { });

        assertThat(altered.getStatus()).isEqualTo("Error");
    }

    @Test
    void whatIsHeldIsLeftOutOfTheReadsForAWhileThatGrows() {
        var holds = new OutboxHolds(millis::get);
        var missing = org.assertj.core.api.Assertions.catchThrowable(() -> keys.open(otherKey().seal("x")));
        var log = LoggerFactory.getLogger(getClass());
        var row = row("p1", "P", 1, null);
        var alone = row("a", null, 1, null);

        assertThat(holds.holdIfKeyMissing(log, row, new IllegalStateException("another failure"))).isFalse();
        assertThat(holds.excluded().leftOutOf(CLAIM)).isEqualTo(CLAIM);

        assertThat(holds.holdIfKeyMissing(log, row, new IllegalStateException(missing))).isTrue();
        assertThat(holds.holdIfKeyMissing(log, alone, missing)).isTrue();
        assertThat(holds.excluded().leftOutOf(CLAIM)).isEqualTo("SELECT id FROM outbox WHERE status = 'Pending'"
                + " AND (partition_key IS NULL OR (partition_key NOT IN (?))) AND id NOT IN (?) LIMIT ?");
        millis.set(OutboxHolds.FIRST_MS);
        assertThat(holds.holds(row)).isFalse();
        for (int i = 0; i < 10; i++) {
            holds.holdIfKeyMissing(log, row, missing);
        }
        millis.addAndGet(OutboxHolds.MAX_MS - 1);
        assertThat(holds.holds(row)).isTrue();
        millis.addAndGet(1);
        assertThat(holds.holds(row)).isFalse();

        holds.holdIfKeyMissing(log, row, missing);
        holds.delivered(row);
        assertThat(holds.holds(row)).isFalse();
    }
}
