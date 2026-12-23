package io.mateu.workflow.infra.out.persistence;

import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import io.mateu.workflow.schema.ManagedSchema;
import org.junit.jupiter.api.Test;
import org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Before 2.53 the advice on MariaDB was {@code ddl-auto=update} with the engine's migrations off. Turning
 * them on over such a schema adopts it: the baseline creates what Hibernate could not — the indexes —
 * and leaves the existing tables alone. Skipped without Docker.
 */
@Execution(ExecutionMode.CONCURRENT)
@ResourceLock("db-mariadb")
class DdlAutoSchemaAdoptionMariaDbTest {

    @Test
    void theBaselineAdoptsASchemaDdlAutoBuilt() throws Exception {
        try (var mariadb = MariaDbTestDatabase.freshDatabase()) {
            var factory = new LocalContainerEntityManagerFactoryBean();
            factory.setDataSource(mariadb);
            factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
            factory.setPackagesToScan(ProcessEntity.class.getPackageName());
            factory.setJpaPropertyMap(Map.of(
                    "hibernate.hbm2ddl.auto", "update",
                    "hibernate.physical_naming_strategy",
                    "org.hibernate.boot.model.naming.CamelCaseToUnderscoresNamingStrategy"));
            factory.afterPropertiesSet();
            factory.destroy();

            new ManagedSchema("workflow", "classpath:db/migration/workflow", "eventconductor_schema_history").migrate(mariadb);

            var indexes = SchemaParity.of(mariadb).indexes();
            assertThat(indexes.get("process_entity")).contains("idx_process_status", "idx_process_status_created");
            assertThat(indexes.get("step_execution_entity")).contains("idx_step_exec_analytics");
        }
    }
}
