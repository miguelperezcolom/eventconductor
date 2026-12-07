package io.mateu.workflow.integration.connectors.console;

import io.mateu.workflow.integration.connectors.ConnectorCatalog;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ConnectorsTest {

    @Test
    void aRowListsTheOperationAStepWrites() {
        var row = Connectors.toRow(new ConnectorCatalog.ConnectorSummary("slack", 1, "slack@1", "Slack", "Post",
                "https://slack.com/api", List.of("bearer"), List.of(),
                List.of(new ConnectorCatalog.OperationSummary("chat.postMessage", "Post a message", "POST",
                        "/chat.postMessage"))));

        assertThat(row.id()).isEqualTo("slack@1");
        assertThat(row.auth()).isEqualTo("bearer");
        assertThat(row.operations()).isEqualTo(1);
        assertThat(row.detail()).isEqualTo(
                "operation: slack/chat.postMessage — Post a message (POST /chat.postMessage)");
    }
}
