package io.mateu.workflow.worker.files;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * File jobs served as tasks. Each entry of {@code jobs} becomes task {@code files-<name>@1}, run by an
 * ordinary {@code ACTION} step. Files live in named <b>locations</b> (directories); a job reads the file
 * name from a process variable and resolves it <em>inside</em> its location — a bare name, never a path.
 *
 * <pre>
 *   workflow:
 *     files:
 *       locations:
 *         inbox:   { path: /data/inbox }
 *         archive: { path: /data/archive }
 *         exports: { path: /data/exports }
 *       jobs:
 *         load-orders:      { kind: import,   location: inbox, table: staging_orders, mode: overwrite, rowCountVariable: loaded }
 *         archive-orders:   { kind: transfer, location: inbox, to: archive, operation: move }
 *         export-segment:   { kind: extract,  location: exports, sql: "select * from segment", fileName: "segment-${runDate}.csv" }
 * </pre>
 */
@ConfigurationProperties(prefix = "workflow.files")
public class FilesWorkerProperties {

    /** False leaves every file job out. */
    private boolean enabled = true;

    /** The topic the jobs are served on. */
    private String topic = "file-jobs";

    private Map<String, Location> locations = new LinkedHashMap<>();

    private Map<String, Job> jobs = new LinkedHashMap<>();

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getTopic() { return topic; }
    public void setTopic(String topic) { this.topic = topic; }
    public Map<String, Location> getLocations() { return locations; }
    public void setLocations(Map<String, Location> locations) { this.locations = locations; }
    public Map<String, Job> getJobs() { return jobs; }
    public void setJobs(Map<String, Job> jobs) { this.jobs = jobs; }

    public static class Location {
        /** A directory on this worker's filesystem (a mounted volume in a container). */
        private String path;

        public String getPath() { return path; }
        public void setPath(String path) { this.path = path; }
    }

    public enum Kind { IMPORT, EXTRACT, TRANSFER }

    public enum Mode { APPEND, OVERWRITE }

    public enum Operation { MOVE, COPY }

    public static class Job {
        private Kind kind;
        /** The location the file is read from (import, transfer) or written to (extract). */
        private String location;
        /** Import, transfer: the process variable holding the file name. */
        private String fileVariable = "fileName";

        // --- import & extract: the database side (worker-sql's datasources)
        private String datasource;

        // --- import
        /** The table rows go into. */
        private String table;
        private Mode mode = Mode.APPEND;
        /** CSV header → column, when they differ; a header not mapped is its own column name. */
        private Map<String, String> columns = new LinkedHashMap<>();
        /** Rows that fail to convert or insert that are skipped before the import fails; 0 = none. */
        private int maxErrors = 0;
        private int batchSize = 500;

        // --- extract
        /** The query whose rows are written. */
        private String sql;
        /** Its parameters, as worker-sql's ({@code name} or {@code name:type}). */
        private List<String> parameters = new ArrayList<>();
        /** The file written: {@code ${var}} placeholders over the process variables; must end up a bare name. */
        private String fileName;
        /** Extract: gzip the file (a {@code .gz} is appended to the name if missing). */
        private boolean gzip = false;
        /** Extract: the variable that receives the written file's name. */
        private String outputFileVariable = "fileName";

        // --- CSV, both ways
        private char delimiter = ',';
        private String charset = "UTF-8";
        /** Import: the first line is a header (column names); extract: write one. */
        private boolean header = true;

        // --- transfer
        /** The destination location. */
        private String to;
        private Operation operation = Operation.MOVE;
        /** Transfer: replace a file of the same name at the destination; otherwise the step fails. */
        private boolean replace = false;

        // --- import & extract
        private String rowCountVariable;
        /** Import & extract: bounds on the row count; outside them the step fails (import rolls back). */
        private Long minRows;
        private Long maxRows;

        public Kind getKind() { return kind; }
        public void setKind(Kind kind) { this.kind = kind; }
        public String getLocation() { return location; }
        public void setLocation(String location) { this.location = location; }
        public String getFileVariable() { return fileVariable; }
        public void setFileVariable(String fileVariable) { this.fileVariable = fileVariable; }
        public String getDatasource() { return datasource; }
        public void setDatasource(String datasource) { this.datasource = datasource; }
        public String getTable() { return table; }
        public void setTable(String table) { this.table = table; }
        public Mode getMode() { return mode; }
        public void setMode(Mode mode) { this.mode = mode; }
        public Map<String, String> getColumns() { return columns; }
        public void setColumns(Map<String, String> columns) { this.columns = columns; }
        public int getMaxErrors() { return maxErrors; }
        public void setMaxErrors(int maxErrors) { this.maxErrors = maxErrors; }
        public int getBatchSize() { return batchSize; }
        public void setBatchSize(int batchSize) { this.batchSize = batchSize; }
        public String getSql() { return sql; }
        public void setSql(String sql) { this.sql = sql; }
        public List<String> getParameters() { return parameters; }
        public void setParameters(List<String> parameters) { this.parameters = parameters; }
        public String getFileName() { return fileName; }
        public void setFileName(String fileName) { this.fileName = fileName; }
        public boolean isGzip() { return gzip; }
        public void setGzip(boolean gzip) { this.gzip = gzip; }
        public String getOutputFileVariable() { return outputFileVariable; }
        public void setOutputFileVariable(String outputFileVariable) { this.outputFileVariable = outputFileVariable; }
        public char getDelimiter() { return delimiter; }
        public void setDelimiter(char delimiter) { this.delimiter = delimiter; }
        public String getCharset() { return charset; }
        public void setCharset(String charset) { this.charset = charset; }
        public boolean isHeader() { return header; }
        public void setHeader(boolean header) { this.header = header; }
        public String getTo() { return to; }
        public void setTo(String to) { this.to = to; }
        public Operation getOperation() { return operation; }
        public void setOperation(Operation operation) { this.operation = operation; }
        public boolean isReplace() { return replace; }
        public void setReplace(boolean replace) { this.replace = replace; }
        public String getRowCountVariable() { return rowCountVariable; }
        public void setRowCountVariable(String rowCountVariable) { this.rowCountVariable = rowCountVariable; }
        public Long getMinRows() { return minRows; }
        public void setMinRows(Long minRows) { this.minRows = minRows; }
        public Long getMaxRows() { return maxRows; }
        public void setMaxRows(Long maxRows) { this.maxRows = maxRows; }
    }
}
