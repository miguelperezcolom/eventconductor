package io.mateu.workflow.connectorgen;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class ConnectorGeneratorCliTest {

    @TempDir
    Path work;

    final ByteArrayOutputStream out = new ByteArrayOutputStream();
    final ByteArrayOutputStream err = new ByteArrayOutputStream();

    int run(String... args) {
        return ConnectorGeneratorCli.run(args, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8), work);
    }

    static String fixture(String name) {
        return Path.of("src/test/resources/openapi", name).toAbsolutePath().toString();
    }

    @Test
    void writesTheConnectorAndPrintsTheNotes() throws Exception {
        var code = run("connector", "import", "--spec", fixture("reservations-oauth2.yaml"), "--id", "acme-reservations",
                "--operations", "createReservation,reservations.addNote");
        assertThat(code).isZero();
        var written = work.resolve("acme-reservations.ecconnector.yaml");
        assertThat(Files.readString(written)).isEqualTo(Files.readString(Path.of("src/test/resources/golden/reservations-write.ecconnector")));
        assertThat(out.toString()).contains("Wrote ").contains("(acme-reservations@1, 2 operations)");

        // An existing file holds the author's edits: refused without --force.
        assertThat(run("import", "--spec", fixture("reservations-oauth2.yaml"), "--id", "acme-reservations")).isEqualTo(1);
        assertThat(err.toString()).contains("exists: it may hold your edits");
        assertThat(run("--spec", fixture("reservations-oauth2.yaml"), "--id", "acme-reservations", "--force",
                "--tags", "availability", "--version", "2", "--title", "Acme", "--max-outputs", "1")).isZero();
        assertThat(Files.readString(written)).contains("version: 2").contains("listAvailability:").doesNotContain("createReservation:");
    }

    @Test
    void printsToStdoutAndWritesWhereAsked() throws Exception {
        assertThat(run("--spec", fixture("messaging-apikey.json"), "--stdout", "--paths", "/messages*",
                "--base-url", "https://eu.messaging.example.net/api/v3", "--include-deprecated")).isZero();
        assertThat(out.toString()).contains("id: guest-messaging").contains("baseUrl: https://eu.messaging.example.net/api/v3")
                .doesNotContain("health:");
        assertThat(err.toString()).contains("note: Operation 'getMessage': cookie parameter 'session' is left out");

        assertThat(run("--spec", fixture("petstore.yaml"), "--out", "connectors/pets.ecconnector")).isZero();
        assertThat(work.resolve("connectors/pets.ecconnector")).exists();
    }

    @Test
    void explainsUsageMistakes() {
        assertThat(run("--help")).isZero();
        assertThat(out.toString()).contains("Usage:");
        assertThat(run()).isEqualTo(2);
        assertThat(err.toString()).contains("--spec is required.");
        assertThat(run("--spec")).isEqualTo(2);
        assertThat(err.toString()).contains("--spec needs a value.");
        assertThat(run("--spec", "x", "--bogus")).isEqualTo(2);
        assertThat(err.toString()).contains("Unknown option --bogus.");
        assertThat(run("--spec", "x", "--version", "two")).isEqualTo(2);
        assertThat(err.toString()).contains("--version takes a whole number");
        assertThat(run("--spec", "x", "--version", "0")).isEqualTo(2);
        assertThat(run("--spec", work.resolve("missing.yaml").toString())).isEqualTo(1);
        assertThat(err.toString()).contains("No file");
        assertThat(run("--spec", "http://127.0.0.1/openapi.yaml")).isEqualTo(1);
        assertThat(err.toString()).contains("only https URLs are fetched");
    }

    @Test
    void writeCreatesDirectoriesAndRefusesWhatItCannotWrite() throws Exception {
        var file = work.resolve("a/b/c.ecconnector");
        ConnectorGeneratorCli.write(file, "id: x\n", false);
        assertThat(file).hasContent("id: x");
        Files.writeString(work.resolve("blocker"), "");
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                ConnectorGeneratorCli.write(work.resolve("blocker/c.ecconnector"), "x", true))
                .isInstanceOf(GenerationException.class).hasMessageContaining("Could not write");
        assertThat(ConnectorGeneratorCli.set(" a, ,b ,a")).containsExactly("a", "b");
        assertThat(ConnectorGeneratorCli.set(null)).isEmpty();
    }
}
