package io.mateu.workflow.infra.out.persistence;

import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The MariaDB migrations build the schema the PostgreSQL ones build: the same tables, columns,
 * nullability and indexes. A migration added for one database and not the other fails here.
 * Skipped without Docker.
 */
@Execution(ExecutionMode.CONCURRENT)
@ResourceLock("db-mariadb")
class SchemaParityMariaDbTest {

    @Test
    void theMariaDbSchemaIsThePostgresSchema() throws Exception {
        try (var postgres = PostgresTestDatabase.freshMigratedDatabase();
             var mariadb = MariaDbTestDatabase.freshMigratedDatabase()) {
            var expected = SchemaParity.of(postgres);
            var actual = SchemaParity.of(mariadb);
            assertThat(expected.columns()).hasSizeGreaterThan(30);
            assertThat(expected.indexes().values().stream().mapToInt(java.util.Set::size).sum()).isGreaterThan(40);
            assertThat(actual.columns()).isEqualTo(expected.columns());
            assertThat(actual.indexes()).isEqualTo(expected.indexes());
        }
    }
}
