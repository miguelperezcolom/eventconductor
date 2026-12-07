package io.mateu.workflow.integration.connectors;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.mateu.workflow.domain.aggregates.HttpCall;
import io.mateu.workflow.domain.aggregates.WorkflowDefinition;
import io.mateu.workflow.domain.services.HttpRequestRenderer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConnectorResolverTest {

    static final YAMLMapper YAML = new YAMLMapper();

    ConnectorRegistry registry = new ConnectorRegistry();
    ConnectorResolver resolver = new ConnectorResolver(registry);

    @BeforeEach
    void setUp() throws IOException {
        registry.register(ConnectorParser.parse(ConnectorParserTest.fixture("slack.ecconnector"), "slack"));
        registry.register(ConnectorParser.parse(ConnectorParserTest.fixture("github.ecconnector"), "github"));
    }

    static WorkflowDefinition definition(String httpBlock) throws IOException {
        var indented = httpBlock.strip().indent(6);
        return YAML.readValue("""
                id: notify-team
                name: Notify the team
                version: 1
                steps:
                  - id: start
                    type: START
                    name: Start
                  - id: notify
                    type: HTTP_CALL
                    name: Tell the team
                    preconditionStepId: start
                    http:
                """ + indented, WorkflowDefinition.class);
    }

    HttpCall expandedHttp(String httpBlock) throws IOException {
        return resolver.expand(definition(httpBlock)).steps().get(1).http();
    }

    @Test
    void expandsAnOperationIntoThePlainRequestPinnedToTheLatestVersion() throws IOException {
        var http = expandedHttp("""
                operation: slack/chat.postMessage
                auth: { credential: slack-acme }
                input:
                  channel: "#bookings"
                  text: "New booking ${bookingId} for ${guestName}"
                """);

        assertThat(http.operation()).isEqualTo("slack@1/chat.postMessage");
        assertThat(http.operationTitle()).isEqualTo("Slack · Post a message");
        assertThat(http.method()).isEqualTo("POST");
        assertThat(http.url()).isEqualTo("https://slack.com/api/chat.postMessage");
        assertThat(http.connection()).isNull();
        assertThat(http.body()).isEqualTo(Map.of("channel", "${channel}", "text", "${text}", "thread_ts", "${thread_ts}"));
        assertThat(http.input()).containsEntry("text", "New booking ${bookingId} for ${guestName}");
        assertThat(http.output()).containsEntry("ts", "body.ts").containsEntry("channel", "body.channel");
        assertThat(http.errorWhen()).isEqualTo("body.ok == false");
        assertThat(http.errors()).containsOnlyKeys("channel_not_found", "ratelimited");
        assertThat(http.retryOn()).containsExactly("5xx", "io", "429");
        assertThat(http.auth()).isEqualTo(Map.of("credential", "slack-acme", "accepts", List.of("bearer")));
    }

    @Test
    void theExpansionIsAValidHttpCallAndIdempotent() throws IOException {
        var expanded = resolver.expand(definition("""
                operation: github/issues.create
                auth: { credential: github-ops }
                input: { owner: acme, repo: bookings, title: "Overbooking on ${date}" }
                """));
        assertThat(HttpRequestRenderer.problems(expanded.steps().get(1))).isEmpty();
        assertThat(resolver.expand(expanded)).isEqualTo(expanded);
        var http = expanded.steps().get(1).http();
        assertThat(http.url()).isEqualTo("https://api.github.com/repos/${owner}/${repo}/issues");
        assertThat(http.successStatus()).containsExactly(201);
        assertThat(http.input()).containsEntry("labels", List.of()).containsEntry("owner", "acme");
    }

    @Test
    void aConnectionReplacesTheBaseUrlAndTheStepsOwnSettingsWin() throws IOException {
        var http = expandedHttp("""
                operation: slack@1/chat.postMessage
                connection: slack-proxy
                input: { channel: C1, text: hi }
                output: { messageTs: ts, okFlag: body.ok }
                retryOn: [5xx]
                errors:
                  channel_not_found: { when: "body.error == 'channel_not_found'", retryable: true }
                  archived: { when: "body.error == 'is_archived'" }
                """);

        assertThat(http.connection()).isEqualTo("slack-proxy");
        assertThat(http.url()).isNull();
        assertThat(http.path()).isEqualTo("/chat.postMessage");
        assertThat(http.output()).containsExactly(Map.entry("messageTs", "body.ts"), Map.entry("okFlag", "body.ok"));
        assertThat(http.retryOn()).containsExactly("5xx");
        assertThat(http.errors().keySet()).containsExactly("channel_not_found", "archived", "ratelimited");
        assertThat(http.errors().get("channel_not_found").retryable()).isTrue();
        assertThat(http.auth()).isNull();
    }

    @Test
    void anUnknownConnectorOperationOrInputFailsTheImportNamingTheStep() {
        assertThatThrownBy(() -> resolver.expand(definition("operation: jira/issues.create")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Step 'notify' in workflow 'notify-team'")
                .hasMessageContaining("connector 'jira'");
        assertThatThrownBy(() -> resolver.expand(definition("operation: slack@7/chat.postMessage")))
                .hasMessageContaining("'slack@7'");
        assertThatThrownBy(() -> resolver.expand(definition("operation: slack/chat.delete")))
                .hasMessageContaining("does not define").hasMessageContaining("chat.postMessage");
        assertThatThrownBy(() -> resolver.expand(definition("""
                operation: slack/chat.postMessage
                input: { channel: C1, txt: hi }
                """)))
                .hasMessageContaining("must give input 'text'")
                .hasMessageContaining("gives input 'txt'");
        assertThatThrownBy(() -> resolver.expand(definition("""
                operation: github/issues.comment
                input: { owner: acme, repo: r, number: "twelve", body: hi }
                """)))
                .hasMessageContaining("input 'number': expected integer");
    }

    @Test
    void aStepCannotRedefineTheOperationsRequest() {
        assertThatThrownBy(() -> resolver.expand(definition("""
                operation: slack/chat.postMessage
                method: GET
                body: { text: hi }
                input: { channel: C1, text: hi }
                """)))
                .hasMessageContaining("which defines method").hasMessageContaining("which defines body");
    }

    @Test
    void stepsInsideAnInlineBodyAreExpandedAndOthersLeftAlone() throws IOException {
        var definition = YAML.readValue("""
                id: fan-out
                name: Fan out
                version: 1
                steps:
                  - id: start
                    type: START
                    name: Start
                  - id: plain
                    type: HTTP_CALL
                    name: Plain call
                    preconditionStepId: start
                    http: { url: "https://example.com/ping" }
                  - id: each
                    type: PROCESS
                    name: Each channel
                    preconditionStepId: plain
                    steps:
                      - id: inner-start
                        type: START
                        name: Start
                      - id: post
                        type: HTTP_CALL
                        name: Post
                        preconditionStepId: inner-start
                        http:
                          operation: slack/chat.postMessage
                          input: { channel: C1, text: hi }
                """, WorkflowDefinition.class);

        var expanded = resolver.expand(definition);

        assertThat(expanded.steps().get(1)).isEqualTo(definition.steps().get(1));
        assertThat(expanded.steps().get(2).steps().get(1).http().url()).isEqualTo("https://slack.com/api/chat.postMessage");
        var untouched = resolver.expand(definition.withSteps(definition.steps().subList(0, 2)));
        assertThat(untouched.steps()).isEqualTo(definition.steps().subList(0, 2));
    }

    @Test
    void aPollingTriggerThatNamesAnOperationIsExpandedWithoutOutputOrRetryOn() throws IOException {
        var definition = YAML.readValue("""
                id: new-issues
                name: New issues
                version: 1
                triggers:
                  - id: issues
                    poll:
                      every: PT5M
                      http:
                        operation: github/issues.create
                        auth: { credential: github-ops }
                        input: { owner: acme, repo: ops, title: "${cursor}" }
                      itemId: "${item.id}"
                  - destination: bookings
                    type: com.acme.booking.created
                steps:
                  - id: start
                    type: START
                    name: Start
                """, WorkflowDefinition.class);

        var expanded = resolver.expand(definition);

        var http = expanded.triggers().getFirst().poll().http();
        assertThat(http.operation()).isEqualTo("github@1/issues.create");
        assertThat(http.url()).isEqualTo("https://api.github.com/repos/${owner}/${repo}/issues");
        assertThat(http.input()).containsEntry("title", "${cursor}");
        assertThat(http.output()).as("a poll reads its response with items/itemId/cursor").isNull();
        assertThat(http.retryOn()).as("a failed poll is retried with back-off, not by retryOn").isNull();
        assertThat(http.errors()).containsKeys("repository_not_found", "validation_failed");
        assertThat(http.auth()).isEqualTo(Map.of("credential", "github-ops", "accepts", List.of("bearer")));
        assertThat(expanded.triggers().get(1)).isEqualTo(definition.triggers().get(1));
        assertThat(expanded.steps()).isEqualTo(definition.steps());
        assertThat(resolver.expand(expanded)).as("idempotent").isEqualTo(expanded);
        assertThat(io.mateu.workflow.domain.aggregates.WorkflowDefinition.pollProblems(expanded.triggers().getFirst(), "t"))
                .isEmpty();

        assertThatThrownBy(() -> resolver.expand(definition.withTriggers(List.of(definition.triggers().getFirst()
                .withPoll(definition.triggers().getFirst().poll().withHttp(new HttpCall(null, null, null, null, null,
                        null, null, null, null, null, null, null, null, null, "github/issues.nope", null, Map.of())))))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Polling trigger 'issues' in workflow 'new-issues'")
                .hasMessageContaining("issues.nope");
    }

    @Test
    void materialOfAnOAuth2CredentialIsABearerToken() {
        assertThat(ConnectorResolver.material("oauth2-authorization-code")).isEqualTo("bearer");
        assertThat(ConnectorResolver.material("api-key")).isEqualTo("api-key");
    }
}
