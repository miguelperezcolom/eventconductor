package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class UpgradeFromEarlierVersionsTest {
    @Test void postgres240() throws Exception { check(PostgresTestDatabase.freshDatabase(), "migration", "62"); }
    @Test void postgres252() throws Exception { check(PostgresTestDatabase.freshDatabase(), "migration", "65"); }
    @Test void mariaBaseline() throws Exception { check(MariaDbTestDatabase.freshDatabase(), "vendor/mariadb", "65"); }
    @Test void oracleBaseline() throws Exception { check(OracleTestDatabase.freshDatabase(), "vendor/oracle", "65"); }

    private void check(HikariDataSource ds, String folder, String version) throws Exception {
        try (ds) {
            var config = Flyway.configure().dataSource(ds).locations("classpath:db/" + folder + "/workflow")
                    .table("eventconductor_schema_history");
            if (folder.equals("migration")) {
                config.configuration(java.util.Map.of("flyway.postgresql.transactional.lock", "false"));
            }
            config.target(version).load().migrate();
            try (var connection = ds.getConnection(); var sql = connection.createStatement()) {
                sql.executeUpdate("insert into process_entity (id,status,business_key,variables) values ('p','RUNNING','order7','[]')");
                sql.executeUpdate("insert into step_execution_entity (id,process_id,status,attempt_count,step_id,step_json) "
                        + "values ('s','p','PENDING',2,'work','{\"id\":\"work\",\"type\":\"ACTION\"}')");
            }
            config.target("latest").load().migrate();
            try (var connection = ds.getConnection(); var sql = connection.createStatement();
                 var row = sql.executeQuery("select p.business_key,p.status,s.status,s.attempt_count,s.step_json "
                         + "from process_entity p join step_execution_entity s on p.id=s.process_id where s.id='s'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("order7");
                assertThat(row.getString(2)).isEqualTo("RUNNING");
                assertThat(row.getString(3)).isEqualTo("PENDING");
                assertThat(row.getInt(4)).isEqualTo(2);
                assertThat(row.getString(5)).contains("ACTION");
                assertThat(row.next()).isFalse();
            }
        }
    }
}
