package io.mateu.workflow.worker.sql;

import io.mateu.workflow.worker.api.TaskRegistration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class SqlWorkerAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SqlWorkerAutoConfiguration.class))
            .withBean(DataSource.class, () -> new DriverManagerDataSource(
                    "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", ""));

    @Test
    void eachJobIsATaskOnTheSqlTopic() {
        runner.withPropertyValues(
                        "workflow.sql.jobs.count-orders.sql=select 1 as n",
                        "workflow.sql.jobs.count-orders.result=first",
                        "workflow.sql.jobs.purge.sql=select 2",
                        "workflow.sql.topic=batch")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var refs = context.getBeansOfType(TaskRegistration.class).values().stream()
                            .map(registration -> registration.ref() + "/" + registration.topic()).toList();
                    assertThat(refs).containsExactlyInAnyOrder("sql-count-orders@1/batch", "sql-purge@1/batch");
                });
    }

    @Test
    void withoutJobsNothingIsRegistered() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBeansOfType(TaskRegistration.class)).isEmpty();
        });
    }

    @Test
    void disabledLeavesTheModuleOut() {
        runner.withPropertyValues("workflow.sql.enabled=false", "workflow.sql.jobs.x.sql=select 1")
                .run(context -> {
                    assertThat(context).doesNotHaveBean(SqlJobs.class);
                    assertThat(context.getBeansOfType(TaskRegistration.class)).isEmpty();
                });
    }

    @Test
    void aMisconfiguredJobFailsTheStartup() {
        runner.withPropertyValues("workflow.sql.jobs.x.sql=select 1", "workflow.sql.jobs.x.datasource=nope")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("datasource 'nope'"));
    }
}
