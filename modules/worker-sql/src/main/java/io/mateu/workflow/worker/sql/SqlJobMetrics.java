package io.mateu.workflow.worker.sql;

/** Where a job's run is recorded: {@code eventconductor.sql.jobs{job,outcome}} when Micrometer is present. */
@FunctionalInterface
public interface SqlJobMetrics {

    SqlJobMetrics NONE = (job, outcome, nanos) -> { };

    void record(String job, String outcome, long nanos);
}
