package io.mateu.workflow.worker.files;

import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Job;
import io.mateu.workflow.worker.sql.SqlJobHandler;
import io.mateu.workflow.worker.sql.SqlParameter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;

/**
 * Data Extract: a query's rows streamed into a CSV file in a location. Written to a hidden temporary file
 * and moved into place at the end, so a reader (or a file trigger) never sees half a file, and a failed or
 * rejected extract leaves nothing behind.
 */
final class ExtractJob implements FileJob {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");
    private static final int FETCH_SIZE = 1000;

    private final Job job;
    private final FileLocations locations;
    private final NamedParameterJdbcTemplate named;
    private final List<SqlParameter> parameters;

    ExtractJob(String name, Job job, FileLocations locations, JdbcTemplate jdbc) {
        this.job = job;
        this.locations = locations;
        var owner = "workflow.files.jobs." + name;
        if (job.getSql() == null || job.getSql().isBlank()) {
            throw new IllegalArgumentException(owner + ".sql is required for an extract");
        }
        if (job.getFileName() == null || job.getFileName().isBlank()) {
            throw new IllegalArgumentException(owner + ".fileName is required for an extract");
        }
        this.parameters = SqlParameter.parseAll(owner, job.getParameters());
        var streaming = new JdbcTemplate(jdbc.getDataSource());
        streaming.setFetchSize(FETCH_SIZE);
        this.named = new NamedParameterJdbcTemplate(streaming);
    }

    @Override
    public Map<String, Object> run(Map<String, Object> variables, TaskContext context) throws IOException {
        var fileName = render(job.getFileName(), variables);
        if (job.isGzip() && !fileName.endsWith(".gz")) {
            fileName = fileName + ".gz";
        }
        var target = locations.resolve(job.getLocation(), fileName);
        var bound = SqlParameter.bind(parameters, variables);
        var temporary = FileJob.partFor(target);
        long rows;
        try {
            rows = write(temporary, bound, context);
            FileJob.verify(rows, job, "extracted");
            move(temporary, target);
        } finally {
            Files.deleteIfExists(temporary);
        }
        var output = new LinkedHashMap<String, Object>();
        output.put(job.getOutputFileVariable(), fileName);
        if (job.getRowCountVariable() != null) {
            output.put(job.getRowCountVariable(), rows);
        }
        return output;
    }

    private long write(Path file, org.springframework.jdbc.core.namedparam.MapSqlParameterSource bound,
                       TaskContext context) throws IOException {
        var charset = Charset.forName(job.getCharset());
        var raw = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        var stream = job.isGzip() ? new GZIPOutputStream(raw) : raw;
        try (var out = new BufferedWriter(new OutputStreamWriter(stream, charset))) {
            var count = new long[1];
            try {
                named.query(job.getSql(), bound, rs -> {
                    try {
                        var meta = rs.getMetaData();
                        var columns = meta.getColumnCount();
                        if (count[0] == 0 && job.isHeader()) {
                            var header = new ArrayList<String>(columns);
                            for (int i = 1; i <= columns; i++) {
                                header.add(meta.getColumnLabel(i).toLowerCase(Locale.ROOT));
                            }
                            Csv.write(out, header, job.getDelimiter());
                        }
                        var values = new ArrayList<Object>(columns);
                        for (int i = 1; i <= columns; i++) {
                            values.add(text(rs.getObject(i)));
                        }
                        Csv.write(out, values, job.getDelimiter());
                        if (++count[0] % 10_000 == 0 && context != null) {
                            if (context.isCancelled()) {
                                throw new TaskFailure("CANCELLED", "the extract was cancelled after " + count[0] + " rows", false);
                            }
                            context.progress(count[0] + " rows extracted");
                        }
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
            } catch (UncheckedIOException e) {
                throw e.getCause();
            }
            if (count[0] == 0 && job.isHeader()) {
                writeEmptyHeader(out, bound);
            }
            return count[0];
        }
    }

    /** No rows: still a header, from the query's own metadata. */
    private void writeEmptyHeader(BufferedWriter out,
                                  org.springframework.jdbc.core.namedparam.MapSqlParameterSource bound) throws IOException {
        List<String> header = named.query(job.getSql(), bound, rs -> {
            var meta = rs.getMetaData();
            var names = new ArrayList<String>();
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                names.add(meta.getColumnLabel(i).toLowerCase(Locale.ROOT));
            }
            return names;
        });
        Csv.write(out, header, job.getDelimiter());
    }

    private static Object text(Object value) {
        var plain = SqlJobHandler.plain(value);
        return plain instanceof BigDecimal decimal ? decimal.toPlainString() : plain;
    }

    private static void move(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** {@code ${var}} → the variable's value; a missing variable is a non-retryable failure. */
    static String render(String template, Map<String, Object> variables) {
        var matcher = PLACEHOLDER.matcher(template);
        var out = new StringBuilder();
        while (matcher.find()) {
            var value = variables == null ? null : variables.get(matcher.group(1));
            if (value == null) {
                throw new TaskFailure("MISSING_PARAMETER", "the process has no variable '" + matcher.group(1)
                        + "' for the file name", false);
            }
            matcher.appendReplacement(out, Matcher.quoteReplacement(String.valueOf(value)));
        }
        matcher.appendTail(out);
        return out.toString();
    }
}
