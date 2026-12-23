package io.mateu.workflow.infra.out.persistence;

import org.junit.jupiter.api.parallel.ResourceLock;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.sql.SQLException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The dialect inferred from the url, when the database is not up as the engine starts. */
@ResourceLock("db-h2")
class DbLockDialectFactoryTest {

    @ParameterizedTest
    @CsvSource({
            "jdbc:postgresql://auth2.internal:5432/workflow, PostgresDbLockDialect",
            "jdbc:postgresql://db/oracle_import, PostgresDbLockDialect",
            "jdbc:mariadb://h2o-db/workflow, MariaDbLockDialect",
            "jdbc:oracle:thin:@//db:1521/FREE, OracleDbLockDialect",
            "jdbc:h2:mem:test, H2DbLockDialect"})
    void theDatabaseIsTheOneTheUrlsSchemeNames(String url, String dialect) throws SQLException {
        var dataSource = mock(HikariDataSource.class);
        when(dataSource.getConnection()).thenThrow(new SQLException("Connection refused"));
        when(dataSource.getJdbcUrl()).thenReturn(url);
        assertThat(new DbLockDialectFactory(dataSource).dbLockDialect().getClass().getSimpleName()).isEqualTo(dialect);
    }

    @Test
    void noUrlIsPostgres() {
        assertThat(DbLockDialectFactory.vendorOf(null)).isEmpty();
    }
}
