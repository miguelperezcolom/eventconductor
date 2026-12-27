package io.mateu.workflow.worker.files;

import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import io.mateu.workflow.worker.sql.NamedDataSources;
import io.mateu.workflow.worker.sql.OverwriteTarget;
import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The configured file jobs, built and checked once at startup — an unknown location or datasource, a
 * missing table or query stops the application rather than failing the first process that runs it.
 */
public class FileJobs implements SmartLifecycle {

    static final Pattern JOB_NAME = Pattern.compile("[a-z0-9][a-z0-9-]*");

    public static final String TASK_PREFIX = "files-";
    public static final int TASK_VERSION = 1;

    /** Where a job's run is recorded: {@code eventconductor.file.jobs{job,outcome}}. */
    @FunctionalInterface
    public interface Metrics {
        Metrics NONE = (job, outcome, nanos) -> { };

        void record(String job, String outcome, long nanos);
    }

    private final FilesWorkerProperties properties;
    private final OverwriteTarget overwrites = new OverwriteTarget();
    private volatile boolean running;
    private final Map<String, TaskHandler<Map<String, Object>, Map<String, Object>>> handlers = new LinkedHashMap<>();

    public FileJobs(FilesWorkerProperties properties, NamedDataSources dataSources, Metrics metrics) {
        this.properties = properties;
        var recorder = metrics == null ? Metrics.NONE : metrics;
        var locations = new FileLocations(properties.getLocations());
        properties.getJobs().forEach((name, job) -> {
            var owner = "workflow.files.jobs." + name;
            if (!JOB_NAME.matcher(name).matches()) {
                throw new IllegalArgumentException(owner
                        + ": a job name is lower case letters, digits and '-' (it becomes task files-" + name + "@1)");
            }
            if (job.getKind() == null) {
                throw new IllegalArgumentException(owner + ".kind is required: import, extract or transfer");
            }
            if (!locations.has(job.getLocation())) {
                throw new IllegalArgumentException(owner + ".location names '" + job.getLocation()
                        + "', which is not under workflow.files.locations");
            }
            FileJob fileJob = switch (job.getKind()) {
                case IMPORT -> {
                    var dataSource = dataSources.get(job.getDatasource(), owner);
                    yield new ImportJob(name, job, locations, new JdbcTemplate(dataSource),
                            new TransactionTemplate(new DataSourceTransactionManager(dataSource)), overwrites);
                }
                case EXTRACT -> {
                    var dataSource = dataSources.get(job.getDatasource(), owner);
                    yield new ExtractJob(name, job, locations, new JdbcTemplate(dataSource),
                            new TransactionTemplate(new DataSourceTransactionManager(dataSource)));
                }
                case TRANSFER -> new TransferJob(name, job, locations);
            };
            handlers.put(name, measured(name, fileJob, recorder));
        });
    }

    public Set<String> names() {
        return handlers.keySet();
    }

    public TaskHandler<Map<String, Object>, Map<String, Object>> handler(String name) {
        return handlers.get(name);
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    public TaskRegistration<Map<String, Object>, Map<String, Object>> registration(String name) {
        var handler = handlers.get(name);
        if (handler == null) {
            throw new IllegalArgumentException("no file job '" + name + "'");
        }
        return new TaskRegistration<>(TASK_PREFIX + name, TASK_VERSION, properties.getTopic(),
                (Class<Map<String, Object>>) (Class) Map.class, (Class<Map<String, Object>>) (Class) Map.class, handler);
    }

    /** Stops before the worker does, so that a job waiting for another one does not hold it up. */
    @Override
    public void stop() {
        running = false;
        overwrites.stop();
    }

    @Override
    public void start() {
        running = true;
        overwrites.start();
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private static TaskHandler<Map<String, Object>, Map<String, Object>> measured(String name, FileJob job, Metrics metrics) {
        return (Map<String, Object> variables, TaskContext context) -> {
            var started = System.nanoTime();
            var outcome = "error";
            try {
                var output = job.run(variables, context);
                outcome = "completed";
                return output;
            } catch (TaskFailure failure) {
                outcome = failure.code().toLowerCase(Locale.ROOT);
                throw failure;
            } finally {
                metrics.record(name, outcome, System.nanoTime() - started);
            }
        };
    }
}
