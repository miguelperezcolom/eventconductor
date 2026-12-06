package io.mateu.workflow.integration.connectors;

import io.mateu.workflow.infra.config.MessageApiProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ConnectorCatalogTest {

    ConnectorRegistry registry = new ConnectorRegistry();
    ConnectorCatalog catalog = new ConnectorCatalog(registry);
    ConnectorMcpTools tools = new ConnectorMcpTools(catalog);
    MockMvc mvc;

    @BeforeEach
    void setUp() throws IOException {
        new ConnectorLoader(registry).load(getClass().getClassLoader(), List.of());
        var api = new MessageApiProperties();
        api.setApiKey("k");
        mvc = MockMvcBuilders.standaloneSetup(new ConnectorRestController(catalog, api)).build();
    }

    @Test
    void mcpListsConnectorsAndDescribesAnOperationWithAStepThatUsesIt() {
        var connectors = tools.listConnectors(null);
        assertThat(connectors).extracting(ConnectorCatalog.ConnectorSummary::ref).containsExactly("github@1", "slack@1");
        assertThat(connectors.get(1).operations()).extracting(ConnectorCatalog.OperationSummary::name)
                .containsExactly("chat.postMessage", "chat.update");
        assertThat(connectors.get(1).authTypes()).contains("bearer");

        var post = tools.describeConnectorOperation("slack", "chat.postMessage", null);
        assertThat(post.operation()).isEqualTo("slack@1/chat.postMessage");
        assertThat(post.url()).isEqualTo("https://slack.com/api/chat.postMessage");
        assertThat(post.input()).containsKeys("channel", "text", "thread_ts");
        assertThat(post.errors()).containsKey("channel_not_found");
        @SuppressWarnings("unchecked")
        var http = (Map<String, Object>) post.exampleStep().get("http");
        assertThat(http).containsEntry("operation", "slack/chat.postMessage");
        @SuppressWarnings("unchecked") var input = (Map<String, Object>) http.get("input");
        assertThat(input).containsOnlyKeys("channel", "text");

        assertThatThrownBy(() -> tools.describeConnectorOperation("slack", "chat.delete", null))
                .hasMessageContaining("has no operation 'chat.delete'");
        assertThatThrownBy(() -> tools.describeConnectorOperation("jira", "x", null))
                .hasMessageContaining("No connector 'jira'");
    }

    @Test
    void restIsReadOnlyBehindTheEngineApiKey() throws Exception {
        mvc.perform(get("/workflow/api/connectors")).andExpect(status().isUnauthorized());
        var listed = mvc.perform(get("/workflow/api/connectors").header("X-Api-Key", "k"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(listed).contains("\"ref\":\"slack@1\"").contains("chat.postMessage");
        mvc.perform(get("/workflow/api/connectors/slack").header("X-Api-Key", "k")).andExpect(status().isOk());
        mvc.perform(get("/workflow/api/connectors/slack/operations/chat.update").header("X-Api-Key", "k"))
                .andExpect(status().isOk());
        mvc.perform(get("/workflow/api/connectors/jira").header("X-Api-Key", "k")).andExpect(status().isNotFound());
        mvc.perform(get("/workflow/api/connectors/failures").header("X-Api-Key", "k")).andExpect(status().isOk());
    }
}
