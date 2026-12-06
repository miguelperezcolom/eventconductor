package io.mateu.workflow.integration.connectors;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConnectorParserTest {

    static String fixture(String name) throws IOException {
        try (var in = ConnectorParserTest.class.getResourceAsStream("/connectors/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void readsAConnectorWithItsOperationsInFileOrder() throws IOException {
        var slack = ConnectorParser.parse(fixture("slack.ecconnector"), "slack.ecconnector");

        assertThat(slack.ref()).isEqualTo("slack@1");
        assertThat(slack.displayTitle()).isEqualTo("Slack");
        assertThat(slack.auth().types()).containsExactly("oauth2-authorization-code", "bearer");
        assertThat(slack.operations().keySet()).containsExactly("chat.postMessage", "chat.update");
        var post = slack.operations().get("chat.postMessage");
        assertThat(post.input().get("channel").required()).isTrue();
        assertThat(post.output().get("ts").from()).isEqualTo("body.ts");
        assertThat(post.errors().keySet()).containsExactly("channel_not_found", "ratelimited");
        assertThat(post.errors().get("ratelimited").retryable()).isTrue();
        assertThat(slack.source()).isEqualTo("slack.ecconnector");

        var github = ConnectorParser.parse(fixture("github.ecconnector"), "github.ecconnector");
        assertThat(github.operations().get("issues.create").input().get("labels").defaultValue()).isEqualTo(java.util.List.of());
    }

    @Test
    void refusesAConnectorWithEveryProblemInTheMessage() {
        var broken = """
                id: Bad Id
                version: 0
                baseUrl: ftp://example.com
                operations:
                  send:
                    method: FETCH
                    path: messages/${chanel}
                    input:
                      channel: { type: text }
                    output:
                      id: { type: string }
                    errorWhen: "body.ok =="
                """;
        assertThatThrownBy(() -> ConnectorParser.parse(broken, "bad.ecconnector"))
                .isInstanceOf(ConnectorException.class)
                .satisfies(error -> assertThat(((ConnectorException) error).problems())
                        .anyMatch(p -> p.contains("id must be lower-case"))
                        .anyMatch(p -> p.contains("version must be a whole number"))
                        .anyMatch(p -> p.contains("baseUrl must be an http(s) URL"))
                        .anyMatch(p -> p.contains("method 'FETCH'"))
                        .anyMatch(p -> p.contains("path must start with '/'"))
                        .anyMatch(p -> p.contains("references 'chanel'"))
                        .anyMatch(p -> p.contains("type 'text'"))
                        .anyMatch(p -> p.contains("output 'id' must define from")));
    }

    @Test
    void refusesAnExpressionThatDoesNotParse() {
        var broken = """
                id: chat
                version: 1
                baseUrl: https://chat.example.com
                operations:
                  send:
                    path: /send
                    errorWhen: "body.ok =="
                """;
        assertThatThrownBy(() -> ConnectorParser.parse(broken, "chat.ecconnector"))
                .hasMessageContaining("errorWhen");
    }

    @Test
    void refusesASecretInARequestTemplate() {
        var leaky = """
                id: chat
                version: 1
                baseUrl: https://chat.example.com
                operations:
                  send:
                    path: /send
                    headers: { Authorization: "Bearer ${secret:CHAT_TOKEN}" }
                """;
        assertThatThrownBy(() -> ConnectorParser.parse(leaky, "chat.ecconnector"))
                .hasMessageContaining("may not reference a secret");
    }

    @Test
    void refusesWhatIsNotAConnector() {
        assertThatThrownBy(() -> ConnectorParser.parse("- just a list", "list.ecconnector"))
                .hasMessageContaining("is not a connector");
        assertThatThrownBy(() -> ConnectorParser.parse("id: [unclosed", "broken.ecconnector"))
                .hasMessageContaining("does not parse");
    }
}
