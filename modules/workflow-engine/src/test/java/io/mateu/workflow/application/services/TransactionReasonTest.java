package io.mateu.workflow.application.services;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class TransactionReasonTest {

    private static final RuntimeException CONNECTION_GONE =
            new RuntimeException("Unable to rollback against JDBC Connection", new SQLException("Connection is closed"));

    private static RuntimeException reason(RuntimeException kept, RuntimeException thrown) {
        return TransactionReason.reasonOr(new AtomicReference<>(kept), thrown);
    }

    @Test
    void whatWasNotFoundOverALostConnectionIsTheConnectionsFault() {
        var missing = new NoSuchElementException("No value present");
        assertThat(reason(missing, CONNECTION_GONE)).isSameAs(CONNECTION_GONE).hasSuppressedException(missing);
        assertThat(EventFailures.isRetryable(reason(missing, CONNECTION_GONE))).isTrue();
    }

    @Test
    void theStatementAtFaultIsStillTheReasonWhenItsConnectionIsClosed() {
        var statement = new RuntimeException("batch", new SQLException("value too long", "22001"));
        assertThat(reason(statement, CONNECTION_GONE)).isSameAs(statement);
    }

    @Test
    void whatWasNotFoundOverAGoodConnectionIsNotThere() {
        var missing = new NoSuchElementException("No value present");
        assertThat(reason(missing, missing)).isSameAs(missing);
        assertThat(reason(missing, new IllegalStateException("another"))).isSameAs(missing);
        assertThat(reason(null, CONNECTION_GONE)).isSameAs(CONNECTION_GONE);
    }
}
