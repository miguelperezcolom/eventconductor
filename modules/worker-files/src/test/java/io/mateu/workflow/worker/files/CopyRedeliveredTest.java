package io.mateu.workflow.worker.files;

import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Job;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Kind;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Operation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Tasks are delivered at least once: the same transfer delivered again after it was done. */
class CopyRedeliveredTest {

    @TempDir Path dir;

    private TransferJob transfer(Operation operation) throws Exception {
        var inbox = Files.createDirectory(dir.resolve("inbox"));
        var archive = Files.createDirectory(dir.resolve("archive"));
        Files.writeString(inbox.resolve("a.csv"), "x");
        var job = new Job();
        job.setKind(Kind.TRANSFER);
        job.setLocation("inbox");
        job.setTo("archive");
        job.setOperation(operation);
        var in = new FilesWorkerProperties.Location();
        in.setPath(inbox.toString());
        var to = new FilesWorkerProperties.Location();
        to.setPath(archive.toString());
        return new TransferJob("t", job, new FileLocations(Map.of("inbox", in, "archive", to)));
    }

    private void deliveredTwice(Operation operation) throws Exception {
        var transfer = transfer(operation);
        var archive = dir.resolve("archive");
        transfer.run(Map.of("fileName", "a.csv"), null);
        assertThat(archive.resolve("a.csv")).hasContent("x");
        assertThatCode(() -> transfer.run(Map.of("fileName", "a.csv"), null))
                .as("the same delivery again, the file already copied").doesNotThrowAnyException();
    }

    @Test
    void controlAMoveDeliveredTwiceSucceeds() throws Exception {
        deliveredTwice(Operation.MOVE);
    }

    @Test
    void aDestinationWithOtherContentStillRefusesTheCopy() throws Exception {
        var transfer = transfer(Operation.COPY);
        var existing = Files.writeString(dir.resolve("archive").resolve("a.csv"), "y");

        assertThatThrownBy(() -> transfer.run(Map.of("fileName", "a.csv"), null))
                .isInstanceOfSatisfying(TaskFailure.class, f -> assertThat(f.code()).isEqualTo("FILE_EXISTS"));
        assertThat(existing).hasContent("y");
    }

    @Test
    void aCopyDeliveredTwiceSucceeds() throws Exception {
        deliveredTwice(Operation.COPY);
    }

    /** Between two filesystems a move is a copy and a delete, and the worker can stop between them. */
    @Test
    void aMoveThatOnlyCopiedIsFinishedByTheNextDelivery() throws Exception {
        var transfer = transfer(Operation.MOVE);
        var archived = Files.writeString(dir.resolve("archive").resolve("a.csv"), "x");

        transfer.run(Map.of("fileName", "a.csv"), null);

        assertThat(dir.resolve("inbox").resolve("a.csv")).doesNotExist();
        assertThat(archived).hasContent("x");
    }

    @Test
    void aDestinationWithOtherContentStillRefusesTheMove() throws Exception {
        var transfer = transfer(Operation.MOVE);
        Files.writeString(dir.resolve("archive").resolve("a.csv"), "y");

        assertThatThrownBy(() -> transfer.run(Map.of("fileName", "a.csv"), null))
                .isInstanceOfSatisfying(TaskFailure.class, f -> assertThat(f.code()).isEqualTo("FILE_EXISTS"));
        assertThat(dir.resolve("inbox").resolve("a.csv")).hasContent("x");
    }

    /** Two locations over one directory: the equal file at the destination is the source itself. */
    @Test
    void aMoveOntoItselfDoesNotDeleteTheFile() throws Exception {
        var transfer = transfer(Operation.MOVE);
        Files.delete(dir.resolve("archive"));
        Files.createSymbolicLink(dir.resolve("archive"), dir.resolve("inbox"));

        assertThatThrownBy(() -> transfer.run(Map.of("fileName", "a.csv"), null)).isInstanceOf(TaskFailure.class);
        assertThat(dir.resolve("inbox").resolve("a.csv")).hasContent("x");
    }
}
