package io.mateu.workflow.application.services;

import io.mateu.workflow.application.out.CommandPublisher;
import io.mateu.workflow.application.out.ConcurrentProcessAccessException;
import io.mateu.workflow.application.out.UpstreamEventPublisher;
import io.mateu.workflow.dtos.events.integration.RetryProcessRequested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * The command routing switch. Off (single cluster) → this shard's own {@code upstream}, where Kafka
 * partitioning already reaches the owning pod. On (sharded) → the {@link CommandPublisher}, which sends
 * it to the shard that owns the process. Exactly one publisher is touched.
 */
@ExtendWith(MockitoExtension.class)
class CommandDispatcherTest {

    @Mock UpstreamEventPublisher upstreamEventPublisher;
    @Mock CommandPublisher commandPublisher;

    private final RetryProcessRequested command = new RetryProcessRequested("p-1");

    @Test
    void routesToUpstreamWhenShardingOff() {
        new CommandDispatcher(upstreamEventPublisher, commandPublisher, false).dispatch(command);

        verify(upstreamEventPublisher).publish(command);
        verifyNoInteractions(commandPublisher);
    }

    @Test
    void routesToCommandPublisherWhenShardingOn() {
        new CommandDispatcher(upstreamEventPublisher, commandPublisher, true).dispatch(command);

        verify(commandPublisher).publish(command);
        verifyNoInteractions(upstreamEventPublisher);
    }

    /** Embedded mode: the engine was moving the same process. The operator's command waits its turn. */
    @Test
    void aBusyProcessIsTriedAgain() {
        doThrow(new ConcurrentProcessAccessException("p-1", null)).doNothing()
                .when(upstreamEventPublisher).publish(command);

        new CommandDispatcher(upstreamEventPublisher, commandPublisher, false).dispatch(command);

        verify(upstreamEventPublisher, times(2)).publish(command);
    }

    @Test
    void aProcessThatStaysBusyIsReported() {
        doThrow(new ConcurrentProcessAccessException("p-1", null)).when(upstreamEventPublisher).publish(command);
        var dispatcher = new CommandDispatcher(upstreamEventPublisher, commandPublisher, false);

        assertThatThrownBy(() -> dispatcher.dispatch(command)).isInstanceOf(ConcurrentProcessAccessException.class);

        verify(upstreamEventPublisher, times(CommandDispatcher.MAX_ATTEMPTS)).publish(command);
    }

    /** The refusal may have marked the caller's transaction for rollback: only the caller can start over. */
    @Test
    void insideACallersTransactionItIsNotTriedAgain() {
        doThrow(new ConcurrentProcessAccessException("p-1", null)).when(upstreamEventPublisher).publish(command);
        var dispatcher = new CommandDispatcher(upstreamEventPublisher, commandPublisher, false);

        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> dispatcher.dispatch(command)).isInstanceOf(ConcurrentProcessAccessException.class);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }

        verify(upstreamEventPublisher).publish(command);
    }

    /** The same lost race, told by the database instead of the engine's own version check. */
    @Test
    void aRaceTheDatabaseSettledIsTriedAgainToo() {
        doThrow(new org.springframework.jdbc.UncategorizedSQLException("update", null,
                new java.sql.SQLException("Record has changed since last read", "HY000", 1020))).doNothing()
                .when(upstreamEventPublisher).publish(command);

        new CommandDispatcher(upstreamEventPublisher, commandPublisher, false).dispatch(command);

        verify(upstreamEventPublisher, times(2)).publish(command);
    }

    @Test
    void aDefectiveCommandIsNotTriedAgain() {
        doThrow(new IllegalArgumentException("no")).when(upstreamEventPublisher).publish(command);
        var dispatcher = new CommandDispatcher(upstreamEventPublisher, commandPublisher, false);

        assertThatThrownBy(() -> dispatcher.dispatch(command)).isInstanceOf(IllegalArgumentException.class);

        verify(upstreamEventPublisher).publish(command);
    }
}
