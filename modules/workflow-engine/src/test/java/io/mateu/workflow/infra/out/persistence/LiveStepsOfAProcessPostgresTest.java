package io.mateu.workflow.infra.out.persistence;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The live steps of one process are found by the process, never by going through every live step of the database.
 * With many finished steps and few live ones the statistics show no live step at all, and PostgreSQL then takes
 * {@code idx_step_exec_status} for the cheaper way in.
 */
@Execution(ExecutionMode.CONCURRENT)
@ResourceLock("db-postgres")
class LiveStepsOfAProcessPostgresTest {

    @Test
    void doesNotReadTheLiveStepsOfTheOtherProcesses() {
        try (var dataSource = (HikariDataSource) PostgresTestDatabase.freshMigratedDatabase();
             var context = AnalyticsJpaTestContext.open(dataSource)) {
            var jdbc = context.getBean(JdbcTemplate.class);
            var steps = context.getBean(StepExecutionEntityRepository.class);
            // finished work, analysed while nothing is live; the live steps arrive after it
            jdbc.execute("ALTER TABLE step_execution_entity SET (autovacuum_enabled = false)");
            jdbc.execute("""
                    INSERT INTO step_execution_entity (id, process_id, status, _order)
                    SELECT gen_random_uuid(), md5((i / 7)::text), 'COMPLETED', i % 7 FROM generate_series(1, 200000) i""");
            jdbc.execute("VACUUM ANALYZE step_execution_entity");
            jdbc.execute("""
                    INSERT INTO step_execution_entity (id, process_id, status, _order, deadline_at)
                    SELECT 'live-' || i, 'p' || i, CASE WHEN i % 2 = 0 THEN 'RUNNING' ELSE 'PENDING' END, 0,
                           TIMESTAMP '2026-01-01 00:00:00' FROM generate_series(1, 500) i""");

            new TransactionTemplate(context.getBean(PlatformTransactionManager.class)).executeWithoutResult(tx -> {
                var live = List.of("PENDING", "RUNNING");
                assertThat(steps.findAllByProcessIdAndStatusIn("p7", live)).extracting(s -> s.getId())
                        .containsExactly("live-7");
                assertThat(steps.findAllByProcessIdAndStatusInAndDeadlineAtLessThanEqual("p8", live,
                        LocalDateTime.of(2026, 1, 2, 0, 0))).extracting(s -> s.getId()).containsExactly("live-8");
                assertThat(steps.findAllByProcessIdAndStatusIn("p7", List.of("ERROR"))).isEmpty();
                assertThat(jdbc.queryForObject(
                        "SELECT pg_stat_get_xact_numscans('idx_step_exec_status'::regclass)", Long.class))
                        .as("scans of the index of live steps").isZero();
            });
        }
    }
}
