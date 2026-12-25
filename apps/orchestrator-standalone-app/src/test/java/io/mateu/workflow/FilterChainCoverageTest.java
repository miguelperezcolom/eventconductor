package io.mateu.workflow;

import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.infra.in.rest.EngineApiAccess;
import io.mateu.workflow.infra.in.ui.EmbeddedConsoleStandIn;
import io.mateu.workflow.security.console.ConsoleAccessAutoConfiguration;
import io.mateu.workflow.webhook.UnsignedWebhookPolicy;
import jakarta.servlet.Filter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.HttpRequestHandler;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * An application that embeds the engine and whose Spring Security covers only some paths. The engine used to
 * take the existence of any {@code SecurityFilterChain} as protection, so what no chain matched — its API, the
 * consoles, unsigned webhooks — answered anybody. Here with Spring Security itself, which the engine's own
 * modules do not have on their classpath.
 */
class FilterChainCoverageTest {

    // None of these classes carries a stereotype: the application this module tests scans this package.
    @EnableWebMvc
    @EnableWebSecurity
    static class Engine {
        @Bean MessageApiProperties messageApiProperties() {
            return new MessageApiProperties();
        }

        @Bean EngineApiAccess engineApiAccess(MessageApiProperties properties, ListableBeanFactory beans) {
            return new EngineApiAccess(properties, beans);
        }

        @Bean({"/workflow/api/processes", "/private/api/processes"})
        HttpRequestHandler api(MessageApiProperties properties) {
            return (request, response) -> EngineApiAccess.verify(properties, request.getHeader("X-Api-Key"));
        }

        /** Answers whether an unsigned webhook would come in on this path. */
        @Bean({"/workflow/webhooks/github", "/private/webhooks/github"})
        HttpRequestHandler webhook(ListableBeanFactory beans) {
            return (request, response) -> response.getWriter()
                    .write("unsigned=" + UnsignedWebhookPolicy.filterChainCoversRequest(beans));
        }

        @Bean({"/_workflow", "/private/_workflow"})
        EmbeddedConsoleStandIn console() {
            return new EmbeddedConsoleStandIn();
        }
    }

    /** The host protects its own pages and says nothing of the engine's. */
    static class OnlyPrivate {
        @Bean SecurityFilterChain privatePages(HttpSecurity http) throws Exception {
            return http.securityMatcher("/private/**").authorizeHttpRequests(a -> a.anyRequest().permitAll()).build();
        }
    }

    /** One chain for everything. */
    static class Everything {
        @Bean SecurityFilterChain rest(HttpSecurity http) throws Exception {
            return http.authorizeHttpRequests(a -> a.anyRequest().permitAll()).build();
        }
    }

    private static int status(MockMvc mvc, String path) throws Exception {
        return mvc.perform(get(path)).andReturn().getResponse().getStatus();
    }

    private static String body(MockMvc mvc, String path) throws Exception {
        return mvc.perform(get(path)).andReturn().getResponse().getContentAsString();
    }

    private interface Check {
        void on(MockMvc mvc, MessageApiProperties properties) throws Exception;
    }

    private static void with(Check check, Class<?>... chains) throws Exception {
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(Engine.class, ConsoleAccessAutoConfiguration.class);
            context.register(chains);
            context.refresh();
            var mvc = MockMvcBuilders.webAppContextSetup(context)
                    .addFilters(context.getBean("springSecurityFilterChain", Filter.class)).build();
            check.on(mvc, context.getBean(MessageApiProperties.class));
        }
    }

    @Test
    void aChainForOtherPathsDoesNotOpenTheEngine() throws Exception {
        with((mvc, properties) -> {
            assertThat(status(mvc, "/workflow/api/processes")).as("the API").isEqualTo(401);
            assertThat(status(mvc, "/_workflow")).as("the consoles").isEqualTo(403);
            assertThat(body(mvc, "/workflow/webhooks/github")).isEqualTo("unsigned=false");
        }, OnlyPrivate.class);
    }

    @Test
    void whatAChainCoversComesInAsBefore() throws Exception {
        with((mvc, properties) -> {
            assertThat(status(mvc, "/private/api/processes")).isEqualTo(200);
            assertThat(status(mvc, "/private/_workflow")).isEqualTo(200);
            assertThat(body(mvc, "/private/webhooks/github")).isEqualTo("unsigned=true");
        }, OnlyPrivate.class);
        with((mvc, properties) -> {
            assertThat(status(mvc, "/workflow/api/processes")).isEqualTo(200);
            assertThat(status(mvc, "/_workflow")).isEqualTo(200);
            assertThat(body(mvc, "/workflow/webhooks/github")).isEqualTo("unsigned=true");
        }, Everything.class);
    }

    @Test
    void theOtherWaysInStillWorkWhereNoChainReaches() throws Exception {
        with((mvc, properties) -> {
            properties.setApiKey("k3y");
            assertThat(mvc.perform(get("/workflow/api/processes").header("X-Api-Key", "k3y"))
                    .andReturn().getResponse().getStatus()).isEqualTo(200);
            assertThat(status(mvc, "/workflow/api/processes")).isEqualTo(401);
            properties.setApiKey(null);
            properties.setAllowAnonymous(true);
            assertThat(status(mvc, "/workflow/api/processes")).isEqualTo(200);
        }, OnlyPrivate.class);
    }
}
