package io.mateu.workflow.integration.connectors;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ConnectorLoaderTest {

    @TempDir
    Path directory;

    @Test
    void loadsTheClasspathAndDirectoriesKeepingEveryVersion() throws IOException {
        Files.createDirectories(directory.resolve("team"));
        Files.writeString(directory.resolve("team/slack-v2.ecconnector"), ConnectorParserTest.fixture("slack.ecconnector")
                .replace("version: 1", "version: 2").replace("title: Slack", "title: Slack (v2)"));
        Files.writeString(directory.resolve("notes.txt"), "not a connector");
        var registry = new ConnectorRegistry();

        int loaded = new ConnectorLoader(registry).load(getClass().getClassLoader(), List.of(directory.toString()));

        assertThat(loaded).isEqualTo(3);
        assertThat(registry.findAll()).extracting(Connector::ref).containsExactly("github@1", "slack@1", "slack@2");
        assertThat(registry.findLatest("slack")).get().extracting(Connector::title).isEqualTo("Slack (v2)");
        assertThat(registry.find("slack", 1)).get().extracting(Connector::title).isEqualTo("Slack");
        assertThat(registry.latest()).extracting(Connector::ref).containsExactly("github@1", "slack@2");
        assertThat(registry.failures()).isEmpty();
    }

    @Test
    void aBrokenFileOrAClashingVersionIsRecordedNotFatal() throws IOException {
        Files.writeString(directory.resolve("broken.ecconnector"), "id: broken\nversion: 1\noperations: {}\n");
        Files.writeString(directory.resolve("slack-clash.ecconnector"), ConnectorParserTest.fixture("slack.ecconnector")
                .replace("title: Slack", "title: Another Slack"));
        Files.writeString(directory.resolve("slack-same.ecconnector"), ConnectorParserTest.fixture("slack.ecconnector"));
        var registry = new ConnectorRegistry();

        new ConnectorLoader(registry).load(getClass().getClassLoader(), List.of(directory.toString(),
                directory.resolve("missing").toString()));

        assertThat(registry.findAll()).extracting(Connector::ref).containsExactly("github@1", "slack@1");
        assertThat(registry.find("slack", 1)).get().extracting(Connector::title).isEqualTo("Slack");
        assertThat(registry.failures()).extracting(ConnectorRegistry.LoadFailure::location)
                .anyMatch(location -> location.endsWith("broken.ecconnector"))
                .anyMatch(location -> location.endsWith("slack-clash.ecconnector"))
                .noneMatch(location -> location.endsWith("slack-same.ecconnector"));
        assertThat(registry.failures().toString()).contains("give this one a new version");
    }

    @Test
    void theYamlSuffixLoadsAndOtherKindsAreLeftAlone() throws IOException {
        Files.writeString(directory.resolve("slack-v3.ecconnector.yaml"), ConnectorParserTest.fixture("slack.ecconnector")
                .replace("version: 1", "version: 3"));
        Files.writeString(directory.resolve("charge.ectask.yaml"), "id: charge\nversion: 1\n");
        Files.writeString(directory.resolve("order.ec.yaml"), "name: Order\nsteps: []\n");
        var registry = new ConnectorRegistry();

        int loaded = new ConnectorLoader(registry).loadDirectory(directory);

        assertThat(loaded).isEqualTo(1);
        assertThat(registry.findAll()).extracting(Connector::ref).containsExactly("slack@3");
        assertThat(ConnectorLoader.isConnectorFile("slack.ecconnector.yml")).isTrue();
        assertThat(ConnectorLoader.isConnectorFile("slack.ecconnector")).isTrue();
        assertThat(ConnectorLoader.isConnectorFile("slack.yaml")).isFalse();
    }
}
