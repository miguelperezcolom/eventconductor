package io.mateu.workflow.worker.sql;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SQL jobs served as tasks. Each entry of {@code jobs} becomes task {@code sql-<name>@1}; a definition
 * runs it with an ordinary {@code ACTION} step ({@code task: sql-<name>@1}, {@code topic: sql-jobs}).
 * The SQL lives here, in the deployment's configuration — never in a definition — and its parameters
 * are read from the process variables by name and always bound, never interpolated.
 *
 * <pre>
 *   workflow:
 *     sql:
 *       datasources:
 *         crm: { url: jdbc:postgresql://db/crm, username: etl, password: "${CRM_DB_PASSWORD}" }
 *       jobs:
 *         build-segment:
 *           datasource: crm
 *           sql: |
 *             insert into segment_vip (customer_id, email)
 *             select id, email from customers where country = :country
 *           parameters: [country]
 *           target: { table: segment_vip, mode: overwrite }
 *           rowCountVariable: vipCount
 *           verify: { minRows: 1 }
 * </pre>
 */
@ConfigurationProperties(prefix = "workflow.sql")
public class SqlWorkerProperties {

    /** The datasource name a job without {@code datasource} uses: the application's own DataSource. */
    public static final String DEFAULT_DATASOURCE = "default";

    /** False leaves every SQL job out. */
    private boolean enabled = true;

    /** The topic the jobs are served on. */
    private String topic = "sql-jobs";

    /** Named datasources; {@code default} is the application's DataSource when it has one. */
    private Map<String, Datasource> datasources = new LinkedHashMap<>();

    /** The jobs, by name; the name must be a valid task id part ({@code [a-z0-9-]}). */
    private Map<String, Job> jobs = new LinkedHashMap<>();

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getTopic() { return topic; }
    public void setTopic(String topic) { this.topic = topic; }
    public Map<String, Datasource> getDatasources() { return datasources; }
    public void setDatasources(Map<String, Datasource> datasources) { this.datasources = datasources; }
    public Map<String, Job> getJobs() { return jobs; }
    public void setJobs(Map<String, Job> jobs) { this.jobs = jobs; }

    public static class Datasource {
        private String url;
        private String username;
        private String password;
        /** Optional; the driver is found from the url otherwise. */
        private String driverClassName;

        public String getUrl() { return url; }
        public void setUrl(String url) { this.url = url; }
        public String getUsername() { return username; }
        public void setUsername(String username) { this.username = username; }
        public String getPassword() { return password; }
        public void setPassword(String password) { this.password = password; }
        public String getDriverClassName() { return driverClassName; }
        public void setDriverClassName(String driverClassName) { this.driverClassName = driverClassName; }
    }

    public enum Result {
        /** Nothing but the row count. */
        NONE,
        /** The first row's columns become process variables (column labels, lower case). */
        FIRST,
        /** The rows, as a JSON array of objects, in {@code resultVariable} (at most {@code maxRows}). */
        ROWS
    }

    public enum TargetMode {
        /** Rows are added to the target table. */
        APPEND,
        /** The target table is emptied first, in the same transaction. */
        OVERWRITE
    }

    public static class Job {
        /** The datasource name; absent means {@code default}. */
        private String datasource = DEFAULT_DATASOURCE;
        /** The statements, separated by a {@code ;} at the end of a line; run in one transaction. */
        private String sql;
        /** Instead of {@code sql}: a resource holding it ({@code classpath:sql/x.sql}, {@code file:/...}). */
        private String file;
        /**
         * The process variables bound as {@code :name}; {@code name:type} to convert first, type one of
         * string (default), integer, number, boolean, date, time, timestamp, binary (base64).
         */
        private List<String> parameters = new ArrayList<>();
        /** Optional table a query writes into ({@code insert into … select …}), emptied first on overwrite. */
        private Target target;
        /** What the last statement returns to the process. A query when not NONE. */
        private Result result = Result.NONE;
        /** For {@code result: rows}: the variable the rows go into. */
        private String resultVariable = "rows";
        /** For {@code result: rows}: more rows than this fails the step (data belongs in tables). */
        private int maxRows = 100;
        /** Optional variable that receives the row count of the last statement. */
        private String rowCountVariable;
        /** Optional bounds on that row count; outside them the transaction rolls back and the step fails. */
        private Verify verify;
        /** Per statement. */
        private Duration queryTimeout = Duration.ofMinutes(30);

        public String getDatasource() { return datasource; }
        public void setDatasource(String datasource) { this.datasource = datasource; }
        public String getSql() { return sql; }
        public void setSql(String sql) { this.sql = sql; }
        public String getFile() { return file; }
        public void setFile(String file) { this.file = file; }
        public List<String> getParameters() { return parameters; }
        public void setParameters(List<String> parameters) { this.parameters = parameters; }
        public Target getTarget() { return target; }
        public void setTarget(Target target) { this.target = target; }
        public Result getResult() { return result; }
        public void setResult(Result result) { this.result = result; }
        public String getResultVariable() { return resultVariable; }
        public void setResultVariable(String resultVariable) { this.resultVariable = resultVariable; }
        public int getMaxRows() { return maxRows; }
        public void setMaxRows(int maxRows) { this.maxRows = maxRows; }
        public String getRowCountVariable() { return rowCountVariable; }
        public void setRowCountVariable(String rowCountVariable) { this.rowCountVariable = rowCountVariable; }
        public Verify getVerify() { return verify; }
        public void setVerify(Verify verify) { this.verify = verify; }
        public Duration getQueryTimeout() { return queryTimeout; }
        public void setQueryTimeout(Duration queryTimeout) { this.queryTimeout = queryTimeout; }
    }

    public static class Target {
        private String table;
        private TargetMode mode = TargetMode.APPEND;

        public String getTable() { return table; }
        public void setTable(String table) { this.table = table; }
        public TargetMode getMode() { return mode; }
        public void setMode(TargetMode mode) { this.mode = mode; }
    }

    public static class Verify {
        private Long minRows;
        private Long maxRows;

        public Long getMinRows() { return minRows; }
        public void setMinRows(Long minRows) { this.minRows = minRows; }
        public Long getMaxRows() { return maxRows; }
        public void setMaxRows(Long maxRows) { this.maxRows = maxRows; }
    }
}
