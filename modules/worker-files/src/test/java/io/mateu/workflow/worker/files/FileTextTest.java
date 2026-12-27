package io.mateu.workflow.worker.files;

import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Job;
import io.mateu.workflow.worker.files.FilesWorkerProperties.Kind;
import io.mateu.workflow.worker.sql.NamedDataSources;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The text of a file and of a table is the same, character by character, or the job says where it cannot be. */
class FileTextTest {

    @TempDir Path dir;
    DriverManagerDataSource dataSource;
    JdbcTemplate jdbc;

    @BeforeEach
    void database() {
        dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("create table guests (id varchar(20), name varchar(50))");
    }

    private void run(Job job) throws Exception {
        job.setLocation("files");
        var location = new FilesWorkerProperties.Location();
        location.setPath(dir.toString());
        var properties = new FilesWorkerProperties();
        properties.getLocations().put("files", location);
        properties.getJobs().put("j", job);
        new FileJobs(properties, new NamedDataSources(Map.of(), () -> dataSource), null).handler("j")
                .handle(Map.of("fileName", "guests.csv"), null);
    }

    private void imports(byte[] file, String charset, boolean header) throws Exception {
        Files.write(dir.resolve("guests.csv"), file);
        var job = new Job();
        job.setKind(Kind.IMPORT);
        job.setTable("guests");
        job.setCharset(charset);
        job.setHeader(header);
        if (!header) {
            job.getColumns().put("1", "id");
            job.getColumns().put("2", "name");
        }
        run(job);
    }

    private String extracts(String sql, String charset) throws Exception {
        var job = new Job();
        job.setKind(Kind.EXTRACT);
        job.setSql(sql);
        job.setFileName("out.csv");
        job.setCharset(charset);
        run(job);
        return Files.readString(dir.resolve("out.csv"), Charset.forName(charset));
    }

    private List<String> names() {
        return jdbc.queryForList("select id || '=' || name from guests order by id", String.class);
    }

    @Test
    void aFileInAnotherEncodingIsRefusedWithTheLine() throws Exception {
        var file = "id,name\nA-1,Ann\nA-2,Muñoz\n".getBytes(StandardCharsets.ISO_8859_1);

        assertThatThrownBy(() -> imports(file, "UTF-8", true)).isInstanceOfSatisfying(TaskFailure.class, f -> {
            assertThat(f.code()).isEqualTo("BAD_FILE");
            assertThat(f.retryable()).isFalse();
            assertThat(f.getMessage()).contains("line 3").contains("UTF-8").contains("charset");
        });
        assertThat(names()).isEmpty();

        imports(file, "ISO-8859-1", true);
        assertThat(names()).containsExactly("A-1=Ann", "A-2=Muñoz");
    }

    /** The bad bytes come after several blocks of the file, first on their line. */
    @Test
    void theLineIsRightInALongFile() {
        var text = new StringBuilder("id,name\n");
        for (int i = 0; i < 5_000; i++) text.append(i).append(",東京 Peñíscola 🏨\n");
        var good = text.toString().getBytes(StandardCharsets.UTF_8);
        var file = java.util.Arrays.copyOf(good, good.length + 2);
        file[good.length] = (byte) 0xF1;
        file[good.length + 1] = '\n';

        assertThatThrownBy(() -> imports(file, "UTF-8", true)).hasMessageContaining("line 5002 ");
    }

    @Test
    void aLongFileIsReadWhole() throws Exception {
        var text = new StringBuilder("id,name\n");
        for (int i = 0; i < 5_000; i++) text.append(i).append(",東京 Peñíscola 🏨\n");
        for (var charset : List.of("UTF-8", "UTF-16LE", "UTF-16")) {
            jdbc.update("delete from guests");
            imports(text.toString().getBytes(charset), charset, true);
            assertThat(jdbc.queryForObject("select count(*) from guests where name = '東京 Peñíscola 🏨'", Integer.class))
                    .as(charset).isEqualTo(5_000);
        }
    }

    @Test
    void aFileCutInTheMiddleOfACharacterIsRefused() {
        var file = "id,name\nA-1,Muñ".getBytes(StandardCharsets.UTF_8);

        assertThatThrownBy(() -> imports(java.util.Arrays.copyOf(file, file.length - 1), "UTF-8", true))
                .hasMessageContaining("line 2 ");
    }

    /** Excel's "CSV UTF-8" starts with one, and its "Unicode text" is UTF-16 with another. */
    @Test
    void aByteOrderMarkSaysTheEncodingAndIsNotPartOfTheText() throws Exception {
        for (var encoding : List.of("UTF-8", "UTF-16LE", "UTF-16BE")) {
            for (var configured : List.of("UTF-8", "windows-1252", encoding)) {
                jdbc.update("delete from guests");
                imports("\uFEFFid,name\nA-1,Muñoz\n".getBytes(encoding), configured, true);
                imports("\uFEFFA-2,Muñoz\n".getBytes(encoding), configured, false);
                assertThat(names()).as(encoding + " read as " + configured).containsExactly("A-1=Muñoz", "A-2=Muñoz");
            }
        }
        jdbc.update("delete from guests");
        imports("\uFEFF".getBytes(StandardCharsets.UTF_8), "UTF-8", true);
        assertThat(names()).isEmpty();
    }

    @Test
    void anExtractFailsOnACharacterItsCharsetDoesNotHave() throws Exception {
        jdbc.update("insert into guests values ('A-1', 'Muñoz'), ('A-2', 'Łukasz')");
        assertThatThrownBy(() -> extracts("select id, name from guests order by id", "ISO-8859-1"))
                .isInstanceOfSatisfying(TaskFailure.class, f -> {
                    assertThat(f.code()).isEqualTo("BAD_FILE");
                    assertThat(f.getMessage()).contains("row 2").contains("'name'").contains("U+0141");
                });
        try (var files = Files.list(dir)) {
            assertThat(files).isEmpty();
        }

        assertThat(extracts("select name from guests where id = 'A-1'", "ISO-8859-1")).isEqualTo("name\r\nMuñoz\r\n");
        assertThat(extracts("select name from guests where id = 'A-2'", "UTF-8")).isEqualTo("name\r\nŁukasz\r\n");
    }

    @Test
    void anExtractWritesLongTextBinaryAndZonedTimesWhole() throws Exception {
        assertThat(extracts("select cast('late arrival' as clob) as note, x'cafe01' as token, json '{\"a\":1}' as doc,"
                + " timestamp with time zone '2026-07-01 10:00:00+00' as at, array['a','b'] as tags", "UTF-8"))
                .isEqualTo("note,token,doc,at,tags\r\nlate arrival,yv4B,\"{\"\"a\"\":1}\",2026-07-01T10:00Z,\"[a, b]\"\r\n");
    }

    @Test
    void anExtractWhoseFileIsRejectedUndoesWhatItsQueryDid() {
        jdbc.update("insert into guests values ('A-1', 'Łukasz')");

        assertThatThrownBy(() -> extracts("select id, name from old table (delete from guests)", "ISO-8859-1"))
                .isInstanceOf(TaskFailure.class);

        assertThat(names()).containsExactly("A-1=Łukasz");
    }

    @Test
    void aTimeWithItsOffsetIsReadAsDatabasesWriteIt() {
        var expected = java.time.OffsetDateTime.parse("2026-07-01T10:00:00+02:00");
        int sqlServer = -155;
        for (var text : java.util.List.of("2026-07-01 10:00:00 +02:00", "2026-07-01 10:00:00+02", "2026-07-01T10:00:00+02:00")) {
            assertThat(ImportJob.typed(text, java.sql.Types.TIMESTAMP_WITH_TIMEZONE)).as(text).isEqualTo(expected);
            assertThat(ImportJob.typed(text, sqlServer)).as(text).isEqualTo(expected);
        }
        assertThat(ImportJob.typed("2026-07-01", sqlServer)).as("SQL Server reads it itself").isEqualTo("2026-07-01");
    }

    /** Kubernetes swaps the directory a mounted ConfigMap's files link to, and deletes the one before. */
    @Test
    void aFileReplacedWhileTheImportGetsItsConnectionIsRead(@org.junit.jupiter.api.io.TempDir java.nio.file.Path volume) throws Exception {
        version(volume, "..v1", 1);
        Files.createSymbolicLink(volume.resolve("..data"), java.nio.file.Path.of("..v1"));
        Files.createSymbolicLink(volume.resolve("a.csv"), java.nio.file.Path.of("..data/a.csv"));
        var database = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(database);
        jdbc.execute("create table orders (id int)");
        var updating = new org.springframework.jdbc.datasource.DelegatingDataSource(database) {
            @Override
            public java.sql.Connection getConnection() throws java.sql.SQLException {
                try {
                    if (Files.exists(volume.resolve("..v1"))) {
                        version(volume, "..v2", 2);
                        Files.createSymbolicLink(volume.resolve("..next"), java.nio.file.Path.of("..v2"));
                        Files.move(volume.resolve("..next"), volume.resolve("..data"), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                        Files.delete(volume.resolve("..v1/a.csv"));
                        Files.delete(volume.resolve("..v1"));
                    }
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                return super.getConnection();
            }
        };
        var properties = new FilesWorkerProperties();
        var location = new FilesWorkerProperties.Location();
        location.setPath(volume.toString());
        properties.getLocations().put("l", location);
        var job = new FilesWorkerProperties.Job();
        job.setKind(FilesWorkerProperties.Kind.IMPORT);
        job.setLocation("l");
        job.setTable("orders");
        properties.getJobs().put("load", job);

        new FileJobs(properties, new io.mateu.workflow.worker.sql.NamedDataSources(java.util.Map.of(), () -> updating), null)
                .handler("load").handle(java.util.Map.of("fileName", "a.csv"), null);

        assertThat(jdbc.queryForList("select id from orders", Integer.class)).containsExactly(2);
    }

    private static void version(java.nio.file.Path volume, String name, int id) throws java.io.IOException {
        Files.createDirectory(volume.resolve(name));
        Files.writeString(volume.resolve(name).resolve("a.csv"), "id\n" + id + "\n");
    }
}
