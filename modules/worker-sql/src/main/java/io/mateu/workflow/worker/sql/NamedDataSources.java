package io.mateu.workflow.worker.sql;

import org.springframework.jdbc.datasource.DriverManagerDataSource;

import javax.sql.DataSource;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * The datasources jobs name: those under {@code workflow.sql.datasources}, plus {@code default} — the
 * application's own DataSource — when it has one. Shared by every module that runs jobs against a
 * database (worker-sql, worker-files), so a datasource is configured once.
 */
public class NamedDataSources {

    private final Map<String, DataSource> configured = new LinkedHashMap<>();
    private final Supplier<DataSource> applicationDataSource;

    public NamedDataSources(Map<String, SqlWorkerProperties.Datasource> datasources,
                            Supplier<DataSource> applicationDataSource) {
        this.applicationDataSource = applicationDataSource;
        if (datasources != null) {
            datasources.forEach((name, config) -> configured.put(name, create(name, config)));
        }
    }

    /**
     * The datasource of that name ({@code null} or blank means {@code default}).
     *
     * @param owner the configuration key of whoever asks, for the error message
     * @throws IllegalArgumentException when there is none
     */
    public synchronized DataSource get(String name, String owner) {
        var key = name == null || name.isBlank() ? SqlWorkerProperties.DEFAULT_DATASOURCE : name;
        var dataSource = configured.get(key);
        if (dataSource == null && SqlWorkerProperties.DEFAULT_DATASOURCE.equals(key) && applicationDataSource != null) {
            dataSource = applicationDataSource.get();
            if (dataSource != null) {
                configured.put(key, dataSource);
            }
        }
        if (dataSource == null) {
            throw new IllegalArgumentException(owner + " uses datasource '" + key
                    + "', which is not configured under workflow.sql.datasources"
                    + (SqlWorkerProperties.DEFAULT_DATASOURCE.equals(key) ? " and the application has no DataSource" : ""));
        }
        return dataSource;
    }

    private static DataSource create(String name, SqlWorkerProperties.Datasource config) {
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
