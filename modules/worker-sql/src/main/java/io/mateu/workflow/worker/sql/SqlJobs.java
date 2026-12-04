package io.mateu.workflow.worker.sql;

import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.core.io.ResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The configured jobs, built and checked once at startup — a job naming an unknown datasource, a missing
 * SQL file or a bad table name stops the application rather than failing the first process that runs it.
 */
public class SqlJobs {

    /** A job name is the middle of a task id: {@code sql-<name>@1}. */
    static final Pattern JOB_NAME = Pattern.compile("[a-z0-9][a-z0-9-]*");

    public static final String TASK_PREFIX = "sql-";
    public static final int TASK_VERSION = 1;

    private final SqlWorkerProperties properties;
    private final Map<String, SqlJobHandler> handlers = new LinkedHashMap<>();

    public SqlJobs(SqlWorkerProperties properties, Supplier<DataSource> applicationDataSource,
                   ResourceLoader resources, SqlJobMetrics metrics) {
        this.properties = properties;
        var dataSources = new LinkedHashMap<String, DataSource>();
        properties.getDatasources().forEach((name, config) -> dataSources.put(name, dataSource(name, config)));
        var templates = new LinkedHashMap<String, JdbcTemplate>();
        var transactions = new LinkedHashMap<String, TransactionTemplate>();
        properties.getJobs().forEach((name, job) -> {
            if (!JOB_NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("workflow.sql.jobs." + name
                        + ": a job name is lower case letters, digits and '-' (it becomes task sql-" + name + "@1)");
            }
            var dsName = job.getDatasource() == null ? SqlWorkerProperties.DEFAULT_DATASOURCE : job.getDatasource();
            var dataSource = dataSources.computeIfAbsent(dsName, missing -> {
                if (!SqlWorkerProperties.DEFAULT_DATASOURCE.equals(missing)) {
                    return null;
                }
                return applicationDataSource == null ? null : applicationDataSource.get();
            });
            if (dataSource == null) {
                throw new IllegalArgumentException("workflow.sql.jobs." + name + " uses datasource '" + dsName
                        + "', which is not configured under workflow.sql.datasources"
                        + (SqlWorkerProperties.DEFAULT_DATASOURCE.equals(dsName) ? " and the application has no DataSource" : ""));
            }
            var jdbc = templates.computeIfAbsent(dsName, n -> new JdbcTemplate(dataSource));
            var tx = transactions.computeIfAbsent(dsName,
                    n -> new TransactionTemplate(new DataSourceTransactionManager(dataSource)));
            var perJob = new JdbcTemplate(jdbc.getDataSource());
            if (job.getQueryTimeout() != null && !job.getQueryTimeout().isZero()) {
                perJob.setQueryTimeout((int) Math.max(1, job.getQueryTimeout().toSeconds()));
            }
            handlers.put(name, new SqlJobHandler(name, job, sqlOf(name, job, resources), perJob, tx, metrics));
        });
    }

    /** The job names, in configuration order. */
    public java.util.Set<String> names() {
        return handlers.keySet();
    }

    public SqlJobHandler handler(String name) {
        return handlers.get(name);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public TaskRegistration<Map<String, Object>, Map<String, Object>> registration(String name) {
        var handler = handlers.get(name);
        if (handler == null) {
            throw new IllegalArgumentException("no SQL job '" + name + "'");
        }
        return new TaskRegistration<>(TASK_PREFIX + name, TASK_VERSION, properties.getTopic(),
                (Class<Map<String, Object>>) (Class) Map.class, (Class<Map<String, Object>>) (Class) Map.class, handler);
    }

    private static String sqlOf(String name, SqlWorkerProperties.Job job, ResourceLoader resources) {
        var hasSql = job.getSql() != null && !job.getSql().isBlank();
        var hasFile = job.getFile() != null && !job.getFile().isBlank();
        if (hasSql == hasFile) {
            throw new IllegalArgumentException("workflow.sql.jobs." + name + " needs exactly one of 'sql' and 'file'");
        }
        if (hasSql) {
            return job.getSql();
        }
        var resource = resources.getResource(job.getFile());
        try (var in = resource.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalArgumentException("workflow.sql.jobs." + name + ".file: cannot read " + job.getFile(), e);
        }
    }

    private static DataSource dataSource(String name, SqlWorkerProperties.Datasource config) {
        if (config.getUrl() == null || config.getUrl().isBlank()) {
            throw new IllegalArgumentException("workflow.sql.datasources." + name + ".url is required");
        }
        var dataSource = new DriverManagerDataSource(config.getUrl(), config.getUsername(), config.getPassword());
        if (config.getDriverClassName() != null && !config.getDriverClassName().isBlank()) {
            dataSource.setDriverClassName(config.getDriverClassName());
        }
        return dataSource;
    }
}
