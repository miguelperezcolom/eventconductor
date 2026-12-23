package io.mateu.workflow.e2e.crosssite;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalServerPort;

/**
 * An application that embeds the engine with {@code allow-anonymous}, on a real Tomcat: a cross-site POST to the
 * engine's API is refused however its path is written — {@code ;} parameters in any segment, encoded letters,
 * doubled slashes, dot segments — under each mapping, and an honest call reaches the handler.
 */
abstract class EmbeddedCrossSitePaths {

    @LocalServerPort int port;
    final HttpClient http = HttpClient.newHttpClient();

    /** The context path and the servlet path of the subclass's mapping ("" for none). */
    abstract String context();

    abstract String servlet();

    int post(String rawPath, boolean crossSite) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + rawPath))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString("x=1"));
        if (crossSite) request.header("Sec-Fetch-Site", "cross-site").header("Origin", "https://evil.example");
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    List<String> variants() {
        var c = context();
        var s = servlet();
        var engine = "/workflow/api/processes/0/cancel";
        var out = new ArrayList<String>(List.of(
                c + s + engine,
                c + s + "/workflow;a=b/api/processes/0/cancel",
                c + s + "/%77orkflow/api/processes/0/cancel",
                c + s + "/" + engine,
                c + s + "/x/../workflow/api/processes/0/cancel",
                c + s + "/workflow/%2e/api/processes/0/cancel",
                c + s + engine + ";x=/mateu/v3/"));
        if (!c.isEmpty()) {
            out.add(c + ";a=b" + s + engine);
            out.add(c + ";" + s + engine);
            out.add("/%61" + c.substring(2) + ";x" + s + engine);
        }
        if (!s.isEmpty()) {
            out.add(c + s + ";a=b" + engine);
            out.add(c + "/%" + Integer.toHexString(s.charAt(1)) + s.substring(2) + engine);
        }
        return out;
    }

    @Test
    void aCrossSitePostIsRefusedHoweverThePathIsWritten() throws Exception {
        for (var path : variants()) {
            assertThat(post(path, true)).as(path).isEqualTo(403);
        }
    }

    @Test
    void anHonestCallStillReachesTheEngine() throws Exception {
        var plain = context() + servlet() + "/workflow/api/processes/0/cancel";
        assertThat(post(plain, false)).as(plain).isNotEqualTo(403).isNotEqualTo(401);
    }
}
