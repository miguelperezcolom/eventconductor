package io.mateu.workflow.infra.out.persistence;

import io.mateu.workflow.application.out.CommittedView;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.function.Supplier;

/**
 * {@link CommittedView} over the engine's database. It takes a second connection only where the first one's
 * transaction reads from a snapshot, and never a third: inside {@link #call} nothing is behind.
 */
@Component
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "jpa")
public class JdbcCommittedView implements CommittedView {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate ownTransaction;
    private final ThreadLocal<Boolean> inside = new ThreadLocal<>();
    /** Null until first asked. The isolation is the pool's: the same for every transaction. */
    private volatile Boolean snapshots;

    public JdbcCommittedView(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.ownTransaction = new TransactionTemplate(transactionManager);
        this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Whether the transactions of this connection keep reading what was there when they began. */
    static boolean readsFromASnapshot(Connection connection) throws SQLException {
        return connection.getTransactionIsolation() >= Connection.TRANSACTION_REPEATABLE_READ;
    }

    @Override
    public boolean behind() {
        if (!TransactionSynchronizationManager.isActualTransactionActive() || inside.get() != null) {
            return false;
        }
        if (snapshots == null) {
            snapshots = jdbc.execute((ConnectionCallback<Boolean>) JdbcCommittedView::readsFromASnapshot);
        }
        return snapshots;
    }

    @Override
    public <T> T call(Supplier<T> work) {
        if (!behind()) {
            return work.get();
        }
        inside.set(true);
        try {
            return ownTransaction.execute(status -> work.get());
        } finally {
            inside.remove();
        }
    }
}
