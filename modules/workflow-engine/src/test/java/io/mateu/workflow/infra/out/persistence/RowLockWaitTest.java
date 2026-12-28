package io.mateu.workflow.infra.out.persistence;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.sql.Connection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

class RowLockWaitTest {

    private static Connection of(String product) throws Exception {
        var con = Mockito.mock(Connection.class, Mockito.RETURNS_DEEP_STUBS);
        when(con.getMetaData().getDatabaseProductName()).thenReturn(product);
        return con;
    }

    @Test
    void onOracleTheDatabaseGivesUpBeforeTheDriverDoes() throws Exception {
        var wait = new RowLockWait();
        var con = of("Oracle");
        assertThat(wait.clause(con, 10)).isEqualTo(" WAIT 10");
        assertThat(wait.queryTimeout(con, 10)).isGreaterThan(10);
        assertThat(wait.clause(con, 0)).isEqualTo(" WAIT 1");
        assertThat(wait.queryTimeout(con, 0)).isGreaterThan(1);
    }

    @Test
    void elsewhereTheQueryTimeoutIsTheWait() throws Exception {
        var wait = new RowLockWait();
        var con = of("PostgreSQL");
        assertThat(wait.clause(con, 10)).isEmpty();
        assertThat(wait.queryTimeout(con, 10)).isEqualTo(10);
    }
}
