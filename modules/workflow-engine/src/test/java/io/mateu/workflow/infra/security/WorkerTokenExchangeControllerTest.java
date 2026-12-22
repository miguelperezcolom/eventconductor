package io.mateu.workflow.infra.security;

import io.mateu.workflow.infra.config.MessageApiProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Engine-mediated token exchange over HTTP: the token, or the refusal with its code; never anonymous. */
class WorkerTokenExchangeControllerTest {

    final WorkerTokenExchange exchange = mock(WorkerTokenExchange.class);

    org.springframework.test.web.servlet.MockMvc mvc(String apiKey) {
        var api = new MessageApiProperties();
        api.setApiKey(apiKey);
        var beans = new StaticListableBeanFactory();
        return MockMvcBuilders.standaloneSetup(new WorkerTokenExchangeController(exchange, api,
                beans.getBeanProvider(io.mateu.workflow.infra.config.HttpWorkersProperties.class))).build();
    }

    @Test
    void aWorkerPresentingATasksAssertionGetsTheTokenOrTheReasonItDoesNot() throws Exception {
        when(exchange.exchange(eq("good"), eq("orders-api"), any())).thenReturn(new WorkerTokenExchange.Token("t-ana", 270));
        when(exchange.exchange(eq("system-task"), any(), any())).thenThrow(new WorkerTokenExchange.Refused(422,
                "NO_INITIATOR", "Task t-2 runs for no user"));
        var mvc = mvc("k");

        mvc.perform(post("/workflow/api/workers/token-exchange").header("X-Api-Key", "k").contentType("application/json")
                        .content("{\"assertion\":\"good\",\"audience\":\"orders-api\",\"scopes\":[\"orders:read\"]}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.accessToken").value("t-ana"))
                .andExpect(jsonPath("$.expiresIn").value(270));
        mvc.perform(post("/workflow/api/workers/token-exchange").header("X-Api-Key", "k").contentType("application/json")
                        .content("{\"assertion\":\"system-task\",\"audience\":\"orders-api\"}"))
                .andExpect(status().is(422)).andExpect(jsonPath("$.code").value("NO_INITIATOR"));
        mvc.perform(post("/workflow/api/workers/token-exchange").contentType("application/json")
                        .content("{\"assertion\":\"good\",\"audience\":\"orders-api\"}"))
                .andExpect(status().isUnauthorized());
    }
}
