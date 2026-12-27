package io.mateu.workflow.worker.files;

import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Job;
import io.mateu.workflow.worker.sql.ResultReader;
import io.mateu.workflow.worker.sql.SqlParameter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetEncoder;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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

    private final Job job;
    private final FileLocations locations;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final List<SqlParameter> parameters;

    ExtractJob(String name, Job job, FileLocations locations, JdbcTemplate jdbc, TransactionTemplate transactions) {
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
        this.jdbc = jdbc;
        this.transactions = transactions;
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
            // In a transaction, or PostgreSQL reads the whole result into memory. The file is in its place
            // before the commit: a query that also changes data is undone when there is no file.
            rows = transactions.execute(status -> {
                try {
                    var written = write(temporary, bound, context);
                    FileJob.verify(written, job, "extracted");
                    move(temporary, target);
                    return written;
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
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

    private long write(Path file, MapSqlParameterSource bound, TaskContext context) throws IOException {
        var charset = Charset.forName(job.getCharset());
        var raw = Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        var stream = job.isGzip() ? new GZIPOutputStream(raw) : raw;
        try (var out = new BufferedWriter(new OutputStreamWriter(stream, charset))) {
            var encoder = charset.newEncoder();
            return new NamedParameterJdbcTemplate(ResultReader.streaming(jdbc)).query(job.getSql(), bound, (ResultSet rs) -> {
                try {
                    var reader = new ResultReader(rs);
                    var labels = reader.labels();
                    if (job.isHeader()) {
                        for (var label : labels) {
                            writable(label, encoder, "the header", label);
                        }
                        Csv.write(out, labels, job.getDelimiter());
                    }
                    long count = 0;
                    while (reader.next()) {
                        count++;
                        var values = new ArrayList<Object>(labels.size());
                        for (int i = 1; i <= labels.size(); i++) {
                            var value = reader.text(i);
                            writable(value, encoder, "row " + count, labels.get(i - 1));
                            values.add(value);
                        }
                        Csv.write(out, values, job.getDelimiter());
                        if (count % 10_000 == 0 && context != null) {
                            if (context.isCancelled()) {
                                throw new TaskFailure("CANCELLED", "the extract was cancelled after " + count + " rows", false);
                            }
                            context.progress(count + " rows extracted");
                        }
                    }
                    return count;
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
    }

    /** A character the file's charset does not have would be written as a question mark. */
    private void writable(Object value, CharsetEncoder encoder, String where, String column) {
        if (!(value instanceof String text) || encoder.canEncode(text)) {
            return;
        }
        var character = text.codePoints().filter(c -> !encoder.canEncode(Character.toString(c))).findFirst().orElse(0xFFFD);
        throw new TaskFailure("BAD_FILE", where + ", column '" + column + "': the character U+"
                + String.format("%04X", character) + " cannot be written in " + encoder.charset()
                + "; no file was written. UTF-8 has them all", false);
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
