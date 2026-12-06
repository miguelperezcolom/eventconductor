package io.mateu.workflow.infra.in.rest;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.services.WorkflowDefinitionValidator;
import io.mateu.workflow.application.trystep.TryStepService;
import io.mateu.workflow.infra.config.EventDestinationsProperties;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.CallerResolver;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** POST /workflow/api/try/step: the engine's API access rule, then the try's own — off by default, a role, a budget. */
class TryStepControllerTest {

    static final String DEFINITION = """
            id: welcome
            name: Welcome a guest
            version: 1
            steps:
              - { id: start, type: START, name: Start }
              - id: greet
                type: TRANSFORM
                name: Greeting
                preconditionStepId: start
                set: { greeting: "Welcome, ${guest}" }
              - { id: end, type: END, name: End, preconditionStepId: greet }
            """;

    final AtomicReference<AuthorizationContext> caller = new AtomicReference<>(
            new AuthorizationContext("ana", List.of(), List.of("ADMIN")));

    MockMvc mvc(boolean enabled, String apiKey, int perMinute) {
        var api = new MessageApiProperties();
        api.setApiKey(apiKey);
        var beans = new StaticListableBeanFactory();
        beans.addBean("caller", (CallerResolver) caller::get);
        var service = new TryStepService(new WorkflowDefinitionValidator(), List::of, new EventDestinationsProperties(),
                false, enabled, List.of("ADMIN"), false, perMinute, Clock.systemUTC());
        return MockMvcBuilders.standaloneSetup(new TryStepController(service, api,
                beans.getBeanProvider(CallerResolver.class))).build();
    }

    static String body(String mode) throws Exception {
        return new ObjectMapper().writeValueAsString(Map.of("definition", DEFINITION, "stepId", "greet",
                "variables", Map.of("guest", "Ana"), "mode", mode));
    }

    @Test
    void rendersForAnAdmin() throws Exception {
        mvc(true, "k", 0).perform(post("/workflow/api/try/step").header("X-Api-Key", "k")
                        .contentType(MediaType.APPLICATION_JSON).content(body("execute")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.outcome").value("COMPLETED"))
                .andExpect(jsonPath("$.stepType").value("TRANSFORM"))
                .andExpect(jsonPath("$.variables.greeting").value("Welcome, Ana"));
    }

    @Test
    void isNotThereUnlessEnabled() throws Exception {
        mvc(false, "k", 0).perform(post("/workflow/api/try/step").header("X-Api-Key", "k")
                        .contentType(MediaType.APPLICATION_JSON).content(body("render")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.reason").value("DISABLED"));
    }

    @Test
    void followsTheEngineApiRuleThenTheRoleRule() throws Exception {
        var mvc = mvc(true, "k", 0);
        mvc.perform(post("/workflow/api/try/step").contentType(MediaType.APPLICATION_JSON).content(body("render")))
                .andExpect(status().isUnauthorized());
        caller.set(new AuthorizationContext("bob", List.of(), List.of("viewer")));
        mvc.perform(post("/workflow/api/try/step").header("X-Api-Key", "k")
                        .contentType(MediaType.APPLICATION_JSON).content(body("render")))
                .andExpect(status().isForbidden());
        caller.set(null);
        mvc.perform(post("/workflow/api/try/step").header("X-Api-Key", "k")
                        .contentType(MediaType.APPLICATION_JSON).content(body("render")))
                .andExpect(status().isForbidden());
    }

    @Test
    void answers429WithRetryAfterOnceTheBudgetIsSpent() throws Exception {
        var mvc = mvc(true, "k", 1);
        mvc.perform(post("/workflow/api/try/step").header("X-Api-Key", "k")
                .contentType(MediaType.APPLICATION_JSON).content(body("render"))).andExpect(status().isOk());
        mvc.perform(post("/workflow/api/try/step").header("X-Api-Key", "k")
                        .contentType(MediaType.APPLICATION_JSON).content(body("render")))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"));
    }

    @Test
    void aBadRequestIs400() throws Exception {
        mvc(true, "k", 0).perform(post("/workflow/api/try/step").header("X-Api-Key", "k")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"definition\":\"" + "id: x\\nname: x\\nsteps: []"
                                + "\",\"stepId\":\"greet\"}"))
                .andExpect(status().isBadRequest());
    }
}
