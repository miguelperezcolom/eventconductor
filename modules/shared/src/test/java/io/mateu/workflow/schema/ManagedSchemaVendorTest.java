package io.mateu.workflow.schema;

import io.mateu.workflow.schema.ManagedSchema.Vendor;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Which migrations a database gets, read from what its JDBC driver says it is. */
class ManagedSchemaVendorTest {

    @Test
    void postgresAndH2AndAnythingElseReadTheDefaultMigrations() {
        assertThat(Vendor.of("PostgreSQL", "16.4")).isEqualTo(Vendor.POSTGRESQL);
        assertThat(Vendor.of("H2", "2.3.232")).isEqualTo(Vendor.POSTGRESQL);
        assertThat(Vendor.of(null, null)).isEqualTo(Vendor.POSTGRESQL);
        assertThat(Vendor.POSTGRESQL.location("classpath:db/migration/workflow")).isEqualTo("classpath:db/migration/workflow");
    }

    @Test
    void mariaDbIsRecognisedThroughEitherDriver() {
        assertThat(Vendor.of("MariaDB", "11.4.5-MariaDB")).isEqualTo(Vendor.MARIADB);
        // MySQL Connector/J on a MariaDB server reports MySQL, with MariaDB in the version.
        assertThat(Vendor.of("MySQL", "5.5.5-11.4.5-MariaDB-ubu2404")).isEqualTo(Vendor.MARIADB);
        assertThat(Vendor.MARIADB.location("classpath:db/migration/forms")).isEqualTo("classpath:db/vendor/mariadb/forms");
    }

    @Test
    void oracleReadsItsOwnMigrations() {
        assertThat(Vendor.of("Oracle", "Oracle Database 23ai Free")).isEqualTo(Vendor.ORACLE);
        assertThat(Vendor.ORACLE.location("classpath:db/migration/workflow")).isEqualTo("classpath:db/vendor/oracle/workflow");
    }

    @Test
    void mySqlIsRefusedWithWhatToDoInstead() {
        assertThatThrownBy(() -> Vendor.of("MySQL", "8.4.3"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MariaDB")
                .hasMessageContaining("schema.enabled=false");
    }
}
