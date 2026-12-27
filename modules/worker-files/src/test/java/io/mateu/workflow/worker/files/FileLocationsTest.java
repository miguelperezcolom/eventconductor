package io.mateu.workflow.worker.files;

import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Job;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Kind;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Operation;
import io.mateu.workflow.worker.sql.NamedDataSources;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A file is the location's when the file itself is in it, wherever its name leads. */
class FileLocationsTest {

    @TempDir Path dir;
    Path inbox;
    Path archive;
    Path outside;
    DriverManagerDataSource dataSource;

    @BeforeEach
    void setUp() throws Exception {
        inbox = Files.createDirectory(dir.resolve("inbox"));
        archive = Files.createDirectory(dir.resolve("archive"));
        outside = Files.writeString(dir.resolve("outside.csv"), "id\n1\n");
        dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        new JdbcTemplate(dataSource).execute("create table orders (id int)");
    }

    private void run(Kind kind, Operation operation, boolean replace) throws Exception {
        var properties = new FilesWorkerProperties();
        for (var root : List.of(inbox, archive)) {
            var location = new FilesWorkerProperties.Location();
            location.setPath(root.toString());
            properties.getLocations().put(root == inbox ? "inbox" : "archive", location);
        }
        var job = new Job();
        job.setKind(kind);
        job.setLocation("inbox");
        job.setTo("archive");
        job.setOperation(operation);
        job.setReplace(replace);
        job.setTable("orders");
        job.setSql("select id from orders");
        job.setFileName("a.csv");
        properties.getJobs().put("j", job);
        new FileJobs(properties, new NamedDataSources(Map.of(), () -> dataSource), null).handler("j")
                .handle(Map.of("fileName", "a.csv"), null);
    }

    private void refused(Kind kind, Operation operation, boolean replace) {
        assertThatThrownBy(() -> run(kind, operation, replace)).as(kind + " " + operation)
                .isInstanceOfSatisfying(TaskFailure.class, f -> {
                    assertThat(f.code()).isEqualTo("BAD_FILE_NAME");
                    assertThat(f.retryable()).isFalse();
                });
    }

    private int orders() {
        return new JdbcTemplate(dataSource).queryForObject("select count(*) from orders", Integer.class);
    }

    @Test
    void aFileKeptElsewhereIsNotRead() throws Exception {
        Files.createSymbolicLink(inbox.resolve("a.csv"), outside);

        refused(Kind.TRANSFER, Operation.COPY, false);
        refused(Kind.TRANSFER, Operation.MOVE, true);
        refused(Kind.IMPORT, Operation.COPY, false);

        assertThat(Files.exists(archive.resolve("a.csv"), LinkOption.NOFOLLOW_LINKS)).isFalse();
        assertThat(orders()).isZero();
    }

    @Test
    void aFileKeptElsewhereIsNotWritten() throws Exception {
        Files.createSymbolicLink(archive.resolve("a.csv"), outside);
        Files.writeString(inbox.resolve("a.csv"), "id\n2\n");
        refused(Kind.TRANSFER, Operation.COPY, true);
        refused(Kind.TRANSFER, Operation.MOVE, false);
        Files.delete(inbox.resolve("a.csv"));
        refused(Kind.TRANSFER, Operation.MOVE, false);

        Files.createSymbolicLink(inbox.resolve("a.csv"), outside);
        refused(Kind.EXTRACT, Operation.COPY, false);

        assertThat(outside).hasContent("id\n1\n");
    }

    /** A directory beside the location whose name starts with the location's is not inside it. */
    @Test
    void aDirectoryWithALongerNameIsNotTheLocation() throws Exception {
        var beside = Files.createDirectory(dir.resolve("inbox-private"));
        Files.createSymbolicLink(inbox.resolve("a.csv"), Files.writeString(beside.resolve("a.csv"), "id\n1\n"));

        refused(Kind.TRANSFER, Operation.COPY, false);
    }

    /** A mounted volume is often reached through a link, and so are the files Kubernetes mounts. */
    @Test
    void aLocationThatIsALinkAndLinksInsideItWork() throws Exception {
        var volume = Files.createDirectory(dir.resolve("volume"));
        var version = Files.createDirectory(volume.resolve("..2026"));
        Files.writeString(version.resolve("a.csv"), "id\n7\n");
        Files.createSymbolicLink(volume.resolve("a.csv"), Path.of("..2026", "a.csv"));
        inbox = Files.createSymbolicLink(dir.resolve("mounted"), volume);

        run(Kind.IMPORT, Operation.COPY, false);
        run(Kind.TRANSFER, Operation.COPY, false);

        assertThat(orders()).isEqualTo(1);
        assertThat(archive.resolve("a.csv")).isRegularFile().hasContent("id\n7\n");
        run(Kind.EXTRACT, Operation.COPY, false);
        assertThat(volume.resolve("a.csv")).content().contains("7");
    }
}
