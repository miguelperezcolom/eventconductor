package io.mateu.workflow.integration.connectors;

import io.mateu.workflow.security.console.ConsoleAccess;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ConnectorEditorCatalogueControllerTest {

    @SuppressWarnings("unchecked")
    MockMvc mvc(ConsoleAccess access, MockEnvironment environment) throws Exception {
        var registry = new ConnectorRegistry();
        new ConnectorLoader(registry).load(getClass().getClassLoader(), List.of());
        ObjectProvider<ConsoleAccess> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(access);
        return MockMvcBuilders.standaloneSetup(
                new ConnectorEditorCatalogueController(registry, provider, environment)).build();
    }

    @Test
    void theEditorGetsEachOperationsInputsAndOutputsUnderTheConsoleRule() throws Exception {
        var access = mock(ConsoleAccess.class);
        when(access.allowsCurrentRequest()).thenReturn(true);
        mvc(access, new MockEnvironment()).perform(get("/api/workflow-connectors"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.id=='slack')].authTypes[*]", org.hamcrest.Matchers.hasItem("bearer")))
                .andExpect(jsonPath("$[?(@.id=='slack')].operations[?(@.name=='chat.postMessage')].input.channel.required").value(true))
                .andExpect(jsonPath("$[?(@.id=='slack')].operations[?(@.name=='chat.postMessage')].output").exists())
                .andExpect(jsonPath("$[0].baseUrl").doesNotExist());

        when(access.allowsCurrentRequest()).thenReturn(false);
        mvc(access, new MockEnvironment()).perform(get("/api/workflow-connectors")).andExpect(status().isForbidden());
    }

    @Test
    void withoutTheConsoleGuardOnlyAnAnonymousDeploymentAnswers() throws Exception {
        mvc(null, new MockEnvironment()).perform(get("/api/workflow-connectors")).andExpect(status().isForbidden());
        mvc(null, new MockEnvironment().withProperty(ConsoleAccess.ALLOW_ANONYMOUS, "true"))
                .perform(get("/api/workflow-connectors")).andExpect(status().isOk());
    }
}
