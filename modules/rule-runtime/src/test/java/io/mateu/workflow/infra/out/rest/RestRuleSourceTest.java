package io.mateu.workflow.infra.out.rest;

import com.sun.net.httpserver.HttpServer;
import io.mateu.workflow.application.services.RuleJsonMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RestRuleSourceTest {

    static final String RULE_JSON = """
            {"id": "r1", "name": "Rule one", "type": "expression", "when": "true",
             "then": [{"name": "out", "expression": "1"}]}
            """;

    static HttpServer server;
    static RestRuleSource source;

    @BeforeAll
    static void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/rules", exchange -> {
            var path = exchange.getRequestURI().getPath();
            var body = switch (path) {
                case "/rules" -> "[" + RULE_JSON + "]";
                case "/rules/r1" -> RULE_JSON;
                case "/rules/boom" -> "oops";
                default -> null;
            };
            var status = body == null ? 404 : "oops".equals(body) ? 500 : 200;
            var bytes = (body == null ? "" : body).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        source = new RestRuleSource("http://localhost:" + server.getAddress().getPort() + "/",
                new RuleJsonMapper());
    }

    @AfterAll
    static void stopServer() {
        server.stop(0);
    }

    @Test
    void fetchesRuleById() {
        assertThat(source.findById("r1")).hasValueSatisfying(rule ->
                assertThat(rule.name()).isEqualTo("Rule one"));
    }

    @Test
    void notFoundIsEmpty() {
        assertThat(source.findById("missing")).isEmpty();
    }

    @Test
    void fetchesAllRules() {
        assertThat(source.findAll()).hasSize(1);
    }

    @Test
    void serverErrorsAreReported() {
        assertThatThrownBy(() -> source.findById("boom"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("500");
    }

    @Test
    void unreachableCatalogIsReported() {
        var unreachable = new RestRuleSource("http://localhost:1", new RuleJsonMapper());
        assertThatThrownBy(unreachable::findAll).isInstanceOf(IllegalStateException.class);
    }

    /** A catalog that asks for {@code user:s3cret} or for the token {@code t0ken}. */
    private static HttpServer protectedCatalog() throws IOException {
        var catalog = HttpServer.create(new InetSocketAddress(0), 0);
        var accepted = java.util.Set.of("Basic " + java.util.Base64.getEncoder().encodeToString("user:s3cret".getBytes(StandardCharsets.UTF_8)),
                "Bearer t0ken");
        catalog.createContext("/rules", exchange -> {
            var known = accepted.contains(String.valueOf(exchange.getRequestHeaders().getFirst("Authorization")));
            var bytes = (known ? "[" + RULE_JSON + "]" : "").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(known ? 200 : 401, known ? bytes.length : -1);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        catalog.start();
        return catalog;
    }

    private static io.mateu.workflow.application.out.RuleSource configured(String... properties) {
        var source = new java.util.concurrent.atomic.AtomicReference<io.mateu.workflow.application.out.RuleSource>();
        new org.springframework.boot.test.context.runner.ApplicationContextRunner()
                .withConfiguration(org.springframework.boot.autoconfigure.AutoConfigurations.of(
                        io.mateu.workflow.autoconfigure.RuleRuntimeAutoConfiguration.class))
                .withPropertyValues("rules.source=rest").withPropertyValues(properties)
                .run(context -> source.set(context.getBean(io.mateu.workflow.application.out.RuleSource.class)));
        return source.get();
    }

    @Test
    void aCatalogThatAsksForAUserOrATokenIsGivenTheConfiguredOnes() throws IOException {
        var catalog = protectedCatalog();
        try {
            var url = "rules.catalog.url=http://localhost:" + catalog.getAddress().getPort();
            assertThat(configured(url, "rules.catalog.username=user", "rules.catalog.password=s3cret").findAll()).hasSize(1);
            assertThat(configured(url, "rules.catalog.token= t0ken ").findAll()).hasSize(1);
            assertThatThrownBy(() -> configured(url).findAll()).hasMessageContaining("401")
                    .hasMessageContaining("rules.catalog.username");
            assertThatThrownBy(() -> configured(url, "rules.catalog.username=user", "rules.catalog.password=wrong-one").findAll())
                    .hasMessageContaining("did not accept").hasStackTraceContaining("401")
                    .satisfies(e -> assertThat(trace(e)).doesNotContain("wrong-one"));
        } finally {
            catalog.stop(0);
        }
    }

    private static String trace(Throwable e) {
        var text = new java.io.StringWriter();
        e.printStackTrace(new java.io.PrintWriter(text));
        return text.toString();
    }

    /** Whatever goes wrong, and wherever a password was written, no error or cause of one repeats it. */
    @Test
    void noErrorShowsAPassword() throws IOException {
        var catalog = protectedCatalog();
        var port = catalog.getAddress().getPort();
        try {
            for (var url : java.util.List.of("http://user:s3cret@localhost:" + port, "http://user:p@s3cret@localhost:" + port,
                    "http://user:s3cret@localhost:1", "http://user:pa/s3cret@localhost:" + port,
                    "http://user:s3cret %@localhost:" + port)) {
                var source = new RestRuleSource(url, new RuleJsonMapper());
                for (org.assertj.core.api.ThrowableAssert.ThrowingCallable call :
                        java.util.List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(source::findAll, () -> source.findById("r1"))) {
                    assertThatThrownBy(call).satisfies(e -> assertThat(trace(e)).as(url).doesNotContain("s3cret"));
                }
            }
            assertThatThrownBy(() -> configured("rules.catalog.url=http://localhost:" + port, "rules.catalog.token=s3\ncret"))
                    .satisfies(e -> assertThat(trace(e)).contains("rules.catalog.token").doesNotContain("cret\n"));
        } finally {
            catalog.stop(0);
        }
    }
}
