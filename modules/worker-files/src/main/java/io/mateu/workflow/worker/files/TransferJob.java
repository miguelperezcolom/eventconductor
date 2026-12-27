package io.mateu.workflow.worker.files;

import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Job;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Operation;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Map;

/**
 * File Transfer: move or copy a file from one location to another (inbox → archive). Idempotent for a
 * redelivered task: a move whose source is gone but whose target is there has already happened, and so has a
 * copy whose target holds the same content as its source. A move with both files there, and equal, was cut
 * between its copy and its delete: it is finished.
 */
final class TransferJob implements FileJob {

    private final Job job;
    private final FileLocations locations;

    TransferJob(String name, Job job, FileLocations locations) {
        this.job = job;
        this.locations = locations;
        if (!locations.has(job.getTo())) {
            throw new IllegalArgumentException("workflow.files.jobs." + name + ".to names location '" + job.getTo()
                    + "', which is not under workflow.files.locations");
        }
    }

    @Override
    public Map<String, Object> run(Map<String, Object> variables, TaskContext context) throws IOException {
        var name = FileJob.fileName(variables, job.getFileVariable());
        var source = locations.resolve(job.getLocation(), name);
        var content = locations.readable(job.getLocation(), name);
        var target = locations.resolve(job.getTo(), name);
        if (!Files.exists(source)) {
            if (job.getOperation() == Operation.MOVE && Files.exists(target)) {
                return Map.of(); // a redelivery: the move already happened
            }
            throw new TaskFailure("FILE_NOT_FOUND", "no file '" + name + "' in location '" + job.getLocation() + "'", false);
        }
        if (Files.exists(target) && !job.isReplace()) {
            if (sameContent(content, target)) {
                if (job.getOperation() == Operation.COPY) {
                    return Map.of(); // a redelivery: the copy already happened
                }
                if (!Files.isSameFile(source, target)) { // never the only one there is
                    Files.deleteIfExists(source);
                    return Map.of();
                }
            }
            throw new TaskFailure("FILE_EXISTS", "location '" + job.getTo() + "' already has a file '" + name
                    + "' (set replace: true to overwrite it)", false);
        }
        var options = new ArrayList<CopyOption>();
        if (job.isReplace()) {
            options.add(StandardCopyOption.REPLACE_EXISTING);
        }
        if (job.getOperation() == Operation.COPY) {
            copy(content, target, options);
        } else {
            move(source, content, target, options);
        }
        return Map.of();
    }

    private static boolean sameContent(Path source, Path target) throws IOException {
        return Files.isRegularFile(target) && Files.mismatch(source, target) == -1;
    }

    private static void move(Path source, Path content, Path target, ArrayList<CopyOption> options) throws IOException {
        var atomic = new ArrayList<>(options);
        atomic.add(StandardCopyOption.ATOMIC_MOVE);
        try {
            Files.move(source, target, atomic.toArray(CopyOption[]::new));
        } catch (AtomicMoveNotSupportedException e) {
            // Another filesystem: copy through a hidden part file, then drop the source.
            copy(content, target, options);
            Files.delete(source);
        }
    }

    private static void copy(Path source, Path target, ArrayList<CopyOption> options) throws IOException {
        var part = FileJob.partFor(target);
        try {
            Files.copy(source, part, LinkOption.NOFOLLOW_LINKS);
            if (Files.isSymbolicLink(part)) {
                throw new IOException("'" + target.getFileName() + "' was replaced while it was being copied");
            }
            Files.move(part, target, options.toArray(CopyOption[]::new));
        } finally {
            Files.deleteIfExists(part);
        }
    }
}
