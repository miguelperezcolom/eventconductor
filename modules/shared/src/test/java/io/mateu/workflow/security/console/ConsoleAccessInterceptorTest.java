package io.mateu.workflow.security.console;

import io.mateu.mcp.FakeMcpHandler;
import io.mateu.workflow.infra.in.rest.FakeEngineApiController;
import io.mateu.workflow.infra.in.rest.RuleReadController;
import io.mateu.workflow.infra.in.ui.FakeConsoleController;
import io.mateu.workflow.security.console.app.AppApiController;
import io.mateu.workflow.security.console.app.AppHomeController;
import io.mateu.workflow.security.console.app.AppHomeMateuController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.net.URI;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * The consoles in an application without Spring Security: refused unless allow-anonymous, let in
 * with a filter chain, judged on the handler a request reaches whatever its spelling — and nothing
 * else touched.
 */
class ConsoleAccessInterceptorTest {

    /** Stands in for SecurityFilterChain, which is not on this classpath. */
    public interface FakeFilterChain {
        boolean matches(jakarta.servlet.http.HttpServletRequest request);
    }

    private static ConsoleAccess access(boolean chain, Boolean allowAnonymous) {
        var beans = new StaticListableBeanFactory();
        beans.addBean("console", new FakeConsoleController());
        return access(beans, chain, allowAnonymous);
    }

    private static ConsoleAccess access(StaticListableBeanFactory beans, boolean chain, Boolean allowAnonymous) {
        if (chain) {
            beans.addBean("chain", (FakeFilterChain) request -> !request.getRequestURI().startsWith("/uncovered"));
        }
        var environment = new MockEnvironment();
        if (allowAnonymous != null) {
            environment.setProperty(ConsoleAccess.ALLOW_ANONYMOUS, allowAnonymous.toString());
        }
        var access = new ConsoleAccess(beans, environment, FakeFilterChain.class.getName());
        access.afterSingletonsInstantiated();
        return access;
    }

    private static MockMvc mvc(ConsoleAccess access) {
        return MockMvcBuilders.standaloneSetup(new FakeConsoleController(), new RuleReadController(),
                        new AppHomeController(), new AppHomeMateuController(), new AppApiController())
                .addInterceptors(new ConsoleAccessInterceptor(access))
                .build();
    }

    private static final List<RequestBuilder> CONSOLES = List.of(
            get("/_workflow"),
            post("/_workflow/mateu/v3/sse/processes").content("{}"),
            get("/eventconductor/tasks/billing/module.zip"),
            get("/rules"),
            get("/rules/r1"),
            get("/"),
            post("/mateu/v3/workflow/processes").content("{}"));

    private static MvcResult perform(MockMvc mvc, RequestBuilder request) throws Exception {
        return mvc.perform(request).andReturn();
    }

    @Test
    void withoutAFilterChainTheConsolesAreRefused() throws Exception {
        for (var allowAnonymous : new Boolean[] {null, false}) {
            var mvc = mvc(access(false, allowAnonymous));
            for (var request : CONSOLES) {
                var result = perform(mvc, request);
                assertThat(result.getResponse().getStatus()).as(result.getRequest().getRequestURI()).isEqualTo(403);
                assertThat(result.getResponse().getContentAsString())
                        .contains("Spring Security", ConsoleAccess.ALLOW_ANONYMOUS + "=true",
                                ConsoleAccess.UI_ENABLED + "=false")
                        .doesNotContain("console-", "rules\"", "app-");
            }
        }
    }

    @Test
    void aBrowserGetsAStyledPageAndAnythingElseJson() throws Exception {
        var mvc = mvc(access(false, false));
        var page = perform(mvc, get("/_workflow").header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8"));
        var response = page.getResponse();
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentType()).startsWith("text/html");
        assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        assertThat(response.getHeader("Content-Security-Policy")).startsWith("default-src 'none'");
        assertThat(response.getContentAsString())
                .startsWith("<!doctype html>")
                .contains("403 Forbidden", "You're not allowed to see this console", "refuses anonymous access",
                        "sign in", "no extra role", "Spring Security", ConsoleAccess.ALLOW_ANONYMOUS + "=true",
                        ConsoleAccess.UI_ENABLED + "=false", "prefers-color-scheme: dark",
                        "href=\"" + ConsoleRefusalPage.DOCS_URL + "\"")
                .doesNotContain("{{", "console-", "<script");

        for (var accept : new String[] {null, "application/json", "*/*", "text/event-stream"}) {
            var request = get("/rules");
            if (accept != null) {
                request.header("Accept", accept);
            }
            var api = perform(mvc, request).getResponse();
            assertThat(api.getStatus()).as(accept).isEqualTo(403);
            assertThat(api.getContentType()).as(accept).startsWith("application/json");
            assertThat(api.getContentAsString()).as(accept).startsWith("{\"status\":403").doesNotContain("<html");
        }
    }

    /** The page is static: nothing from the request reaches it. */
    @Test
    void theRefusalPageEchoesNothingFromTheRequest() throws Exception {
        var mvc = mvc(access(false, false));
        var page = perform(mvc, get("/_workflow").param("q", "<script>alert(1)</script>")
                .header("Accept", "text/html").header("X-Forwarded-User", "mallory"));
        assertThat(page.getResponse().getContentAsString())
                .isEqualTo(ConsoleRefusalPage.HTML)
                .doesNotContain("alert(1)", "mallory", "_workflow");
    }

    /** MCP over SSE (/sse) asks for an event stream, not a page: it keeps the plain JSON refusal. */
    @Test
    void anMcpClientKeepsThePlainRefusal() throws Exception {
        var interceptor = new ConsoleAccessInterceptor(access(false, false));
        var request = new org.springframework.mock.web.MockHttpServletRequest("GET", "/sse");
        request.addHeader("Accept", "text/event-stream");
        var response = new org.springframework.mock.web.MockHttpServletResponse();
        assertThat(interceptor.preHandle(request, response, SDK_MCP_HANDLER)).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(response.getContentType()).startsWith("application/json");
        assertThat(response.getContentAsString()).startsWith("{\"status\":403").doesNotContain("<html");
    }

    /** The engine API (/workflow/api/**) answers its own 401, for a browser too: the console page is not its. */
    @Test
    void theEngineApiKeepsItsOwnRefusal() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new FakeEngineApiController())
                .addInterceptors(new ConsoleAccessInterceptor(access(false, false)))
                .build();
        for (var accept : new String[] {"text/html", "application/json"}) {
            var response = perform(mvc, get("/workflow/api/processes").header("Accept", accept)).getResponse();
            assertThat(response.getStatus()).as(accept).isEqualTo(401);
            assertThat(response.getContentAsString()).as(accept).doesNotContain("not allowed to see this console");
        }
    }

    @Test
    void allowAnonymousOrAFilterChainLetsThemIn() throws Exception {
        for (var access : List.of(access(false, true), access(true, null), access(true, false))) {
            var mvc = mvc(access);
            for (var request : CONSOLES) {
                var result = perform(mvc, request);
                assertThat(result.getResponse().getStatus()).as(result.getRequest().getRequestURI()).isEqualTo(200);
            }
        }
    }

    /** A chain protects what it matches; Spring Security lets the rest through, so here it is refused. */
    @Test
    void aFilterChainThatDoesNotMatchTheRequestDoesNotLetItIn() throws Exception {
        var secured = new ConsoleAccessInterceptor(access(true, false));
        for (var path : List.of("/covered", "/uncovered")) {
            var response = new org.springframework.mock.web.MockHttpServletResponse();
            var request = new org.springframework.mock.web.MockHttpServletRequest("GET", path);
            assertThat(secured.preHandle(request, response, SDK_MCP_HANDLER)).as(path).isEqualTo(path.equals("/covered"));
        }
        assertThat(FilterChains.coverCurrentRequest(new StaticListableBeanFactory(), FakeFilterChain.class.getName()))
                .as("no request being served").isFalse();
    }

    @Test
    void theApplicationsOwnEndpointsAndTheHealthProbeAreUntouched() throws Exception {
        var mvc = mvc(access(false, false));
        for (var path : List.of("/api/hello", "/actuator/health", "/OrderController")) {
            assertThat(perform(mvc, get(path)).getResponse().getStatus()).as(path).isEqualTo(200);
        }
    }

    /** Whatever spelling reaches a console's handler is judged as that console: the decision is on the handler. */
    @Test
    void noSpellingOfAConsolePathGetsThrough() throws Exception {
        var mvc = mvc(access(false, false));
        for (var uri : List.of("/_workflow;jsessionid=abc", "/%5Fworkflow", "/_workflow/", "//_workflow",
                "/rules;x=y", "/rules/", "/r%75les", "/rules/r1;a=b", "/rules/%2E%2E/rules", "/./rules",
                "/eventconductor/tasks/billing/module.zip;x=y", "/eventconductor/tasks/billing/module%2Ezip",
                "/mateu/v3/;x=y/workflow")) {
            var result = perform(mvc, get(URI.create(uri)));
            var postResult = perform(mvc, post(URI.create(uri)).content("{}"));
            for (var r : List.of(result, postResult)) {
                assertThat(r.getResponse().getStatus()).as(uri).isIn(403, 404, 405);
                assertThat(r.getResponse().getContentAsString()).as(uri)
                        .doesNotContain("console-", "app-").isNotIn("rules", "rule");
            }
        }
        assertThat(perform(mvc, get(URI.create("/%5Fworkflow"))).getResponse().getStatus())
                .as("decoded by Spring and refused, not served").isEqualTo(403);
        assertThat(perform(mvc, get(URI.create("/_workflow;jsessionid=abc"))).getResponse().getStatus())
                .isEqualTo(403);
    }

    /** Stands in for an MCP SDK / Spring AI transport handler. */
    static final Object SDK_MCP_HANDLER = new io.modelcontextprotocol.FakeSdkHandler();

    @Test
    void mcpHandlersAndMateuInfrastructureAreConsolesWhereTheEngineIs() {
        var withConsoles = new ConsoleAccessInterceptor(access(false, false));
        assertThat(withConsoles.isGuarded(new FakeMcpHandler())).as("Mateu's MCP drives the consoles").isTrue();
        assertThat(withConsoles.isGuarded(SDK_MCP_HANDLER)).isTrue();
        assertThat(withConsoles.isGuarded(new Object())).isFalse();
        assertThat(withConsoles.isGuarded(null)).isFalse();
        assertThat(ConsoleAccessInterceptor.isMateuUi(AppHomeMateuController.class)).isTrue();
        assertThat(ConsoleAccessInterceptor.isMateuUi(AppHomeController.class)).isTrue();
        assertThat(ConsoleAccessInterceptor.isMateuUi(AppApiController.class)).isFalse();

        // the engine's tools without its UI (workflow.ui.enabled=false): an MCP server exposing them is guarded
        var toolsOnly = new StaticListableBeanFactory();
        toolsOnly.addBean("tools", new io.mateu.workflow.mcp.McpTools() { });
        var tools = new ConsoleAccessInterceptor(access(toolsOnly, false, false));
        assertThat(tools.isGuarded(SDK_MCP_HANDLER)).isTrue();
        assertThat(tools.isGuarded(new FakeMcpHandler())).as("no console for Mateu's MCP to drive").isFalse();
    }

    /** A worker with Mateu pages of its own, and no console: its UIs and MCP are none of this rule's business. */
    @Test
    void anApplicationWithoutAConsoleKeepsItsOwnUis() throws Exception {
        var access = access(new StaticListableBeanFactory(), false, false);
        assertThat(access.consolesPresent()).isFalse();
        assertThat(access.engineToolsPresent()).isFalse();
        var mvc = mvc(access);
        assertThat(perform(mvc, get("/")).getResponse().getStatus()).isEqualTo(200);
        assertThat(perform(mvc, post("/mateu/v3/home").content("{}")).getResponse().getStatus()).isEqualTo(200);
        assertThat(new ConsoleAccessInterceptor(access).isGuarded(SDK_MCP_HANDLER)).isFalse();
        assertThat(new ConsoleAccessInterceptor(access).isGuarded(new FakeMcpHandler())).isFalse();
        assertThat(perform(mvc, get("/rules")).getResponse().getStatus())
                .as("the rule-read endpoints are always guarded").isEqualTo(403);
    }

    @Test
    void aRefusedMcpCallIsAnswered403() throws Exception {
        var response = new org.springframework.mock.web.MockHttpServletResponse();
        var interceptor = new ConsoleAccessInterceptor(access(false, false));
        assertThat(interceptor.preHandle(new org.springframework.mock.web.MockHttpServletRequest("POST", "/mateu/mcp"),
                response, new FakeMcpHandler())).isFalse();
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(new ConsoleAccessInterceptor(access(false, true)).preHandle(
                new org.springframework.mock.web.MockHttpServletRequest("POST", "/mateu/mcp"),
                new org.springframework.mock.web.MockHttpServletResponse(), new FakeMcpHandler())).isTrue();
    }

    /**
     * With {@code workflow.security.jwt.*} and no Spring Security, the token the engine verified is the
     * credential at MCP as it is at the REST API. It used to be refused there with 403, whatever it carried.
     */
    @Test
    void anMcpCallWithABearerTokenTheEngineVerifiedComesInAndNothingElseDoes() throws Exception {
        var interceptor = new ConsoleAccessInterceptor(access(false, false));
        var request = new org.springframework.mock.web.MockHttpServletRequest("POST", "/mateu/mcp");
        request.setAttribute(io.mateu.workflow.security.VerifiedBearerCallerResolver.ATTRIBUTE,
                new io.mateu.workflow.security.AuthorizationContext("ana", java.util.List.of(), java.util.List.of("agent")));
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                new org.springframework.web.context.request.ServletRequestAttributes(request));
        try {
            assertThat(interceptor.preHandle(request, new org.springframework.mock.web.MockHttpServletResponse(),
                    new FakeMcpHandler())).isTrue();
            assertThat(interceptor.preHandle(request, new org.springframework.mock.web.MockHttpServletResponse(),
                    SDK_MCP_HANDLER)).isTrue();
            // The admin UI and the rule-read endpoints are not MCP: a token does not open them.
            var rules = mvc(access(false, false)).perform(get("/rules")
                    .requestAttr(io.mateu.workflow.security.VerifiedBearerCallerResolver.ATTRIBUTE,
                            new io.mateu.workflow.security.AuthorizationContext("ana", java.util.List.of(), java.util.List.of())))
                    .andReturn().getResponse();
            assertThat(rules.getStatus()).isEqualTo(403);
        } finally {
            org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
        }
    }

    @Test
    void theStatusSaysWhatIsProtectedAndHow() {
        assertThat(ConsoleAccess.status(true, false, false)).startsWith("Protected by the application's Spring Security");
        assertThat(ConsoleAccess.status(false, true, false)).startsWith("OPEN").contains(ConsoleAccess.ALLOW_ANONYMOUS);
        assertThat(ConsoleAccess.status(false, false, false)).startsWith("Refused (403)")
                .contains("Spring Security", ConsoleAccess.UI_ENABLED + "=false", "MCP", "GET /rules");
        assertThat(ConsoleAccess.status(true, false, true)).as("a filter chain that permits everything protects nothing")
                .startsWith("OPEN").contains(ConsoleAccess.SECURITY_ENABLED + " is false").doesNotContain("Protected");
        assertThat(ConsoleAccess.status(false, false, true)).as("without a filter chain the switch means nothing")
                .startsWith("Refused (403)");
        assertThat(access(true, null).isSecuredByFilterChain()).isTrue();
        assertThat(ConsoleAccess.hasFilterChain(new StaticListableBeanFactory(), ConsoleAccess.SECURITY_FILTER_CHAIN))
                .as("Spring Security not on the classpath").isFalse();
    }
}
