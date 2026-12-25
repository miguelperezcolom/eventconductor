package io.mateu.workflow.worker.files;

import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;

import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

/** One kind of file job: import, extract or transfer. */
interface FileJob {

    Map<String, Object> run(Map<String, Object> variables, TaskContext context) throws Exception;

    /** The file name a job reads from a process variable; absent is a non-retryable failure. */
    static String fileName(Map<String, Object> variables, String variable) {
        var value = variables == null ? null : variables.get(variable);
        if (value == null || String.valueOf(value).isBlank()) {
            throw new TaskFailure("MISSING_PARAMETER", "the process has no variable '" + variable
                    + "' with the file name", false);
        }
        return String.valueOf(value).strip();
    }

    /**
     * Where a job writes {@code target} before it is moved into place: a hidden name beside it that no other
     * run uses, so two runs for the same file do not write into, or delete, each other's. Open it with
     * {@code CREATE_NEW}: that never follows a symbolic link nor truncates a file already there.
     */
    static Path partFor(Path target) {
        return target.resolveSibling("." + UUID.randomUUID() + ".part");
    }

    /** {@code minRows} / {@code maxRows}: outside them, a non-retryable {@code VERIFICATION_FAILED}. */
    static void verify(long rows, FilesWorkerProperties.Job job, String what) {
        if (job.getMinRows() != null && rows < job.getMinRows()) {
            throw new TaskFailure("VERIFICATION_FAILED", rows + " rows " + what + ", fewer than minRows ("
                    + job.getMinRows() + ")", false);
        }
        if (job.getMaxRows() != null && rows > job.getMaxRows()) {
            throw new TaskFailure("VERIFICATION_FAILED", rows + " rows " + what + ", more than maxRows ("
                    + job.getMaxRows() + ")", false);
        }
    }
}
