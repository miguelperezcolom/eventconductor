package io.mateu.workflow.worker.files;

import io.mateu.workflow.worker.api.TaskRegistration;
import io.mateu.workflow.worker.sql.SqlWorkerAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class FilesWorkerAutoConfigurationTest {

    @TempDir Path dir;

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SqlWorkerAutoConfiguration.class, FilesWorkerAutoConfiguration.class))
                .withBean(DataSource.class, () -> new DriverManagerDataSource(
                        "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", ""))
                .withPropertyValues("workflow.files.locations.inbox.path=" + dir,
                        "workflow.files.locations.archive.path=" + dir.resolve("archive"));
    }

    @Test
    void fileAndSqlJobsRegisterSideBySide() {
        runner().withPropertyValues(
                        "workflow.files.jobs.archive.kind=transfer",
                        "workflow.files.jobs.archive.location=inbox",
                        "workflow.files.jobs.archive.to=archive",
                        "workflow.sql.jobs.purge.sql=select 1")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var refs = context.getBeansOfType(TaskRegistration.class).values().stream()
                            .map(registration -> registration.ref() + "/" + registration.topic()).toList();
                    assertThat(refs).containsExactlyInAnyOrder("files-archive@1/file-jobs", "sql-purge@1/sql-jobs");
                });
    }

    @Test
    void withoutJobsNothingIsRegisteredAndDisabledLeavesTheModuleOut() {
        runner().run(context -> assertThat(context.getBeansOfType(TaskRegistration.class)).isEmpty());
        runner().withPropertyValues("workflow.files.enabled=false", "workflow.files.jobs.x.kind=transfer")
                .run(context -> assertThat(context).doesNotHaveBean(FileJobs.class));
    }

    @Test
    void aMisconfiguredJobFailsTheStartup() {
        runner().withPropertyValues("workflow.files.jobs.x.kind=import", "workflow.files.jobs.x.location=nowhere")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("'nowhere'"));
    }
}
