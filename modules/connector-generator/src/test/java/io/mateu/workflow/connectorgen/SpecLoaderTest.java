package io.mateu.workflow.connectorgen;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SpecLoaderTest {

    static final String SPEC = """
            openapi: 3.0.0
            info: { title: Front Desk, version: "1" }
            paths:
              /guests:
                get:
                  operationId: listGuests
                  responses: { "200": { description: ok } }
            """;

    @TempDir
    Path work;

    HttpServer server;
    final List<String> requests = new CopyOnWriteArrayList<>();
    int port;

    /** "docs.example.com" resolves to a public address (but the test connects to the loopback server). */
    final SpecLoader.Resolver publicDocsHost = host -> switch (host) {
        case "localhost" -> new InetAddress[] {InetAddress.getByName("93.184.215.14")};
        default -> InetAddress.getAllByName(host);
    };

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", exchange -> {
            requests.add(exchange.getRequestURI().toString() + " cookie=" + exchange.getRequestHeaders().getFirst("Cookie"));
            var path = exchange.getRequestURI().getPath();
            switch (path) {
                case "/openapi.yaml" -> respond(exchange, 200, SPEC);
                case "/moved" -> {
                    exchange.getResponseHeaders().add("Location", "/openapi.yaml");
                    respond(exchange, 302, "");
                }
                case "/to-internal" -> {
                    exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + port + "/openapi.yaml");
                    respond(exchange, 301, "");
                }
                case "/loop" -> {
                    exchange.getResponseHeaders().add("Location", "/loop");
                    respond(exchange, 307, "");
                }
                case "/huge" -> {
                    exchange.sendResponseHeaders(200, 0);
                    var chunk = new byte[1024 * 1024];
                    for (int i = 0; i <= SpecLoader.MAX_BYTES / chunk.length; i++) {
                        exchange.getResponseBody().write(chunk);
                    }
                    exchange.close();
                }
                case "/stalled" -> {
                    // A document that could be parsed as it is, of an answer that is not complete.
                    exchange.sendResponseHeaders(200, SPEC.length() + 100);
                    exchange.getResponseBody().write(SPEC.getBytes(StandardCharsets.UTF_8));
                    exchange.getResponseBody().flush();
                }
                default -> respond(exchange, 404, "no");
            }
        });
        server.start();
        port = server.getAddress().getPort();
    }

    static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body) throws IOException {
        var bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    SpecLoader loader(boolean allowHttp, boolean allowInternal) {
        return new SpecLoader(new SpecLoader.FetchPolicy(allowHttp, allowInternal), publicDocsHost,
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build());
    }

    @Test
    @org.junit.jupiter.api.Timeout(value = 20, threadMode = org.junit.jupiter.api.Timeout.ThreadMode.SEPARATE_THREAD)
    void anAnswerThatStallsHalfwayIsGivenUp() {
        var loader = new SpecLoader(new SpecLoader.FetchPolicy(true, true), publicDocsHost, HttpClient.newHttpClient(),
                java.time.Duration.ofSeconds(1));
        assertThatThrownBy(() -> loader.load("http://localhost:" + port + "/stalled"))
                .isInstanceOf(GenerationException.class).hasMessageContaining("no complete answer within 1000 ms");
    }

    @Test
    void readsAFileOrAFileUrlYamlOrJson() throws IOException {
        var yaml = Files.writeString(work.resolve("front-desk.yaml"), SPEC);
        var spec = new SpecLoader(SpecLoader.FetchPolicy.strict()).load(yaml.toString());
        assertThat(spec.source()).isEqualTo("front-desk.yaml");
        assertThat(spec.location()).isNull();
        assertThat(spec.document().path("info").path("title").asText()).isEqualTo("Front Desk");

        var json = Files.writeString(work.resolve("front-desk.json"), "{\"openapi\": \"3.1.0\", \"paths\": {}}");
        assertThat(new SpecLoader(null).load(json.toUri().toString()).document().path("openapi").asText()).isEqualTo("3.1.0");
    }

    @Test
    void refusesMissingTooLargeAndUnparsableFiles() throws IOException {
        var loader = new SpecLoader(SpecLoader.FetchPolicy.strict());
        assertThatThrownBy(() -> loader.load(" ")).hasMessageContaining("Give the OpenAPI document");
        assertThatThrownBy(() -> loader.load(work.resolve("nope.yaml").toString())).hasMessageContaining("No file");
        var broken = Files.writeString(work.resolve("broken.yaml"), "openapi: [unclosed");
        assertThatThrownBy(() -> loader.load(broken.toString())).hasMessageContaining("is neither JSON nor YAML");
        var duplicated = Files.writeString(work.resolve("dup.yaml"), "openapi: 3.0.0\nopenapi: 3.1.0\n");
        assertThatThrownBy(() -> loader.load(duplicated.toString())).hasMessageContaining("is neither JSON nor YAML");
        var huge = work.resolve("huge.yaml");
        try (var out = Files.newOutputStream(huge)) {
            out.write(new byte[SpecLoader.MAX_BYTES + 1]);
        }
        assertThatThrownBy(() -> loader.load(huge.toString())).hasMessageContaining("is larger than");
        assertThatThrownBy(() -> loader.load("https://exa mple.com/x")).hasMessageContaining("is not a valid URL");
    }

    @Test
    void fetchesAUrlFollowingRedirectsByHand() {
        var spec = loader(true, false).load("http://localhost:" + port + "/moved?token=s3cr3t");
        assertThat(spec.document().path("info").path("title").asText()).isEqualTo("Front Desk");
        // The source never carries the query (it may hold a token); the location is where it was read.
        assertThat(spec.source()).isEqualTo("http://localhost:" + port + "/moved");
        assertThat(spec.location()).isEqualTo(URI.create("http://localhost:" + port + "/openapi.yaml"));
        assertThat(requests).allMatch(request -> request.endsWith("cookie=null"));
        // No servers in the document: the base URL is where it was fetched from.
        var connector = OpenApiConnectorGenerator.generate(spec, GenerationOptions.defaults());
        assertThat(connector.document()).containsEntry("baseUrl", "http://localhost:" + port);
    }

    @Test
    void onlyHttpsUnlessAllowed() {
        assertThatThrownBy(() -> loader(false, false).load("http://localhost:" + port + "/openapi.yaml"))
                .hasMessageContaining("only https URLs are fetched (allowHttp fetches plain http)");
        assertThatThrownBy(() -> loader(true, true).load("ftp://localhost/openapi.yaml"))
                .hasMessageContaining("only https URLs are fetched.");
    }

    @Test
    void refusesInternalHostsUnlessAllowed() {
        assertThatThrownBy(() -> loader(true, false).load("http://127.0.0.1:" + port + "/openapi.yaml"))
                .hasMessageContaining("resolves to an internal address (127.0.0.1)")
                .hasMessageContaining("allowInternalHosts");
        assertThat(requests).isEmpty();
        // A redirect is checked again.
        assertThatThrownBy(() -> loader(true, false).load("http://localhost:" + port + "/to-internal"))
                .hasMessageContaining("resolves to an internal address");
        assertThat(requests).hasSize(1);
        // Allowed on purpose.
        assertThat(loader(true, true).load("http://127.0.0.1:" + port + "/openapi.yaml").document().has("paths")).isTrue();
    }

    @Test
    void refusesCredentialsInTheUrlUnresolvableHostsAndEndlessRedirects() {
        assertThatThrownBy(() -> loader(true, true).load("http://user:pw@localhost:" + port + "/openapi.yaml"))
                .hasMessageContaining("Put no credentials in the spec URL");
        var unresolvable = new SpecLoader(SpecLoader.FetchPolicy.strict(), host -> {
            throw new UnknownHostException(host);
        }, HttpClient.newHttpClient());
        assertThatThrownBy(() -> unresolvable.load("https://nowhere.invalid/openapi.yaml"))
                .hasMessageContaining("could not be resolved");
        assertThatThrownBy(() -> loader(true, false).load("http://localhost:" + port + "/loop"))
                .hasMessageContaining("redirects more than " + SpecLoader.MAX_REDIRECTS + " times");
        assertThatThrownBy(() -> loader(true, false).load("http://localhost:" + port + "/missing"))
                .hasMessageContaining("answered 404");
        assertThatThrownBy(() -> loader(true, false).load("http://localhost:" + port + "/huge"))
                .hasMessageContaining("is larger than");
        assertThatThrownBy(() -> loader(true, true).load("http://localhost:1/openapi.yaml"))
                .hasMessageContaining("Could not fetch");
    }

    @Test
    void internalAddressesIncludeTheOnesHiddenInIpv6() throws UnknownHostException {
        for (var internal : List.of("127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.1.1", "169.254.169.254", "0.0.0.0",
                "100.64.0.1", "198.18.0.1", "240.0.0.1", "224.0.0.1", "::1", "fe80::1", "fd00::1",
                "::ffff:10.0.0.1", "64:ff9b::a9fe:a9fe", "2002:0a00:0001::")) {
            assertThat(SpecLoader.isInternal(InetAddress.getByName(internal))).as(internal).isTrue();
        }
        for (var external : List.of("93.184.215.14", "2606:4700::1111", "::ffff:93.184.215.14")) {
            assertThat(SpecLoader.isInternal(InetAddress.getByName(external))).as(external).isFalse();
        }
        assertThat(SpecLoader.isUrl("C:\\specs\\openapi.yaml")).isFalse();
        assertThat(SpecLoader.isUrl("https://x.example/openapi.yaml")).isTrue();
        assertThat(SpecLoader.display(URI.create("https://u:p@x.example:8443/a/b?k=v#f"))).isEqualTo("https://x.example:8443/a/b");
    }
}
