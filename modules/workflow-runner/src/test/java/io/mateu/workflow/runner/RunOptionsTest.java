package io.mateu.workflow.runner;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RunOptionsTest {

    @Test
    void everyOptionIsRead() {
        var options = RunOptions.parse("flows/a.ec.yaml", "--workflow", "a2", "--definitions", "flows/sub",
                "--variables", "{\"x\":1}", "--business-key", "BK", "--scenario", "s.yaml#second", "--offline",
                "--no-input", "--timeout", "PT2M", "--save-scenario", "out.yaml", "--verbose", "--set", "a.b=c",
                "-Dd.e=f", "--config", "eventconductor-dev.properties");

        assertThat(options.file()).isEqualTo(Path.of("flows/a.ec.yaml"));
        assertThat(options.workflow()).isEqualTo("a2");
        assertThat(options.definitions()).containsExactly(Path.of("flows/sub"));
        assertThat(options.variables()).isEqualTo("{\"x\":1}");
        assertThat(options.businessKey()).isEqualTo("BK");
        assertThat(options.scenarioFile()).isEqualTo("s.yaml");
        assertThat(options.scenarioName()).isEqualTo("second");
        assertThat(options.offline()).isTrue();
        assertThat(options.interactive()).isFalse();
        assertThat(options.timeout()).isEqualTo(Duration.ofMinutes(2));
        assertThat(options.saveScenario()).isEqualTo(Path.of("out.yaml"));
        assertThat(options.verbose()).isTrue();
        assertThat(options.properties()).isEqualTo(Map.of("a.b", "c", "d.e", "f"));
        assertThat(options.configs()).containsExactly(Path.of("eventconductor-dev.properties"));
    }

    @Test
    void aScenarioWithoutANameIsItsFilesFirst() {
        var options = RunOptions.parse("--scenario", "s.yaml");
        assertThat(options.scenarioFile()).isEqualTo("s.yaml");
        assertThat(options.scenarioName()).isNull();
        assertThat(RunOptions.parse("a.ec.yaml").scenarioFile()).isNull();
    }

    @Test
    void argumentsThatDoNotMakeARunAreRefusedWithTheReason() {
        assertThatThrownBy(RunOptions::parse).hasMessageContaining("Name the definition to run");
        assertThatThrownBy(() -> RunOptions.parse("a.ec.yaml", "b.ec.yaml")).hasMessageContaining("One definition file");
        assertThatThrownBy(() -> RunOptions.parse("a.ec.yaml", "--timeout", "2m")).hasMessageContaining("ISO-8601");
        assertThatThrownBy(() -> RunOptions.parse("a.ec.yaml", "--set", "novalue")).hasMessageContaining("key=value");
        assertThatThrownBy(() -> RunOptions.parse("a.ec.yaml", "--workflow")).hasMessageContaining("needs a value");
        assertThatThrownBy(() -> RunOptions.parse("--help")).isInstanceOf(RunOptions.HelpRequested.class);
    }

    @Test
    void variablesCanComeFromAFile(@org.junit.jupiter.api.io.TempDir Path directory) throws Exception {
        var yaml = directory.resolve("vars.yaml");
        java.nio.file.Files.writeString(yaml, "guest: Ann\nnights: 3\n");
        assertThat(RunOptions.parse("a.ec.yaml", "--variables-file", yaml.toString()).variables())
                .isEqualTo("{\"guest\":\"Ann\",\"nights\":3}");
        var list = directory.resolve("list.json");
        java.nio.file.Files.writeString(list, "[1]");
        assertThatThrownBy(() -> RunOptions.parse("a.ec.yaml", "--variables-file", list.toString()))
                .hasMessageContaining("does not hold an object");
    }
}
