package io.mateu.workflow.domain.services;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.domain.aggregates.HttpCall;
import io.mateu.workflow.domain.aggregates.Process;
import io.mateu.workflow.domain.aggregates.Step;
import io.mateu.workflow.domain.aggregates.StepType;
import io.mateu.workflow.domain.aggregates.Variable;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HttpRequestRendererTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Step STEP = new Step("call", "wd", StepType.HTTP_CALL, "Call", null, "start", null, null,
            false, null, null, null, null, null, 0, null, null, null, null, 0, 0, false, null, 0, null);
    private static final Process PROCESS = Process.builder().id("p").businessKey("BK")
            .variables(List.of(new Variable("id", "7"), new Variable("xml", "<a/>"))).build();

    private static HttpCall http(String connection, String url, Object body, String bodyTemplate, Object auth) {
        return new HttpCall(connection, null, url, null, null, null, body, bodyTemplate, List.of(200), Map.of("v", "body.x"), auth, null);
    }

    @Test
    void anAbsoluteUrlWithATextBodyAndInlineAuthRendersWithoutResolvingTheSecret() throws Exception {
        var rendered = JSON.readTree(HttpRequestRenderer.render(STEP.withHttp(http(null, "https://api.x.com/o/${id}",
                null, "<order id=\"${id}\"/>", Map.of("type", "bearer", "token", "${secret:T}"))), PROCESS, "se-1"));
        assertThat(rendered.path("method").asText()).isEqualTo("GET");
        assertThat(rendered.path("url").asText()).isEqualTo("https://api.x.com/o/7");
        assertThat(rendered.path("body").asText()).isEqualTo("<order id=\"7\"/>");
        assertThat(rendered.path("bodyKind").asText()).isEqualTo("text");
        assertThat(rendered.path("auth").path("token").asText()).isEqualTo("${secret:T}");
        assertThat(rendered.path("successStatus").toString()).isEqualTo("[200]");
    }

    /**
     * A variable is data: whatever a caller put in it, it is one segment of the path the definition wrote. Rendered
     * as it was, this id made the worker call another resource, with a query of its own and the connection's
     * credential.
     */
    @Test
    void aVariableInThePathOrTheUrlCannotChangeWhereTheRequestGoes() throws Exception {
        var process = Process.builder().id("p").businessKey("BK").variables(List.of(
                new Variable("bookingId", "../admin/refunds/all?confirm=true&x="), new Variable("tenant", "t 1"))).build();
        var onAConnection = new HttpCall("payments", "POST", null, "/charges/${bookingId}", Map.of("tenant", "${tenant}"),
                null, null, null, null, null, null, null);
        var rendered = JSON.readTree(HttpRequestRenderer.render(STEP.withHttp(onAConnection), process, "se-1"));
        assertThat(rendered.path("path").asText()).isEqualTo("/charges/..%2Fadmin%2Frefunds%2Fall%3Fconfirm%3Dtrue%26x%3D");
        // Query values are the worker's to encode, as before: they travel as they are.
        assertThat(rendered.path("query").path("tenant").asText()).isEqualTo("t 1");

        var absolute = JSON.readTree(HttpRequestRenderer.render(STEP.withHttp(
                http(null, "https://api.x.com/o/${bookingId}", null, null, null)), process, "se-1"));
        assertThat(absolute.path("url").asText()).isEqualTo("https://api.x.com/o/..%2Fadmin%2Frefunds%2Fall%3Fconfirm%3Dtrue%26x%3D");

        var dots = Process.builder().id("p").businessKey("BK").variables(List.of(new Variable("bookingId", ".."))).build();
        assertThatThrownBy(() -> HttpRequestRenderer.render(STEP.withHttp(onAConnection), dots, "se-1"))
                .isInstanceOf(io.mateu.workflow.template.Templates.TemplateException.class);
    }

    @Test
    void problemsCoverStructureTemplatesAndOutputExpressions() {
        assertThat(HttpRequestRenderer.problems(STEP.withHttp(http("c", null, Map.of("a", "${id +}"), null, null))))
                .anyMatch(p -> p.contains("http.body"));
        assertThat(HttpRequestRenderer.problems(STEP.withHttp(new HttpCall("c", null, null, null, null, null, null, null,
                null, Map.of("v", "body.("), null, null)))).anyMatch(p -> p.contains("http.output.v"));
        assertThat(HttpRequestRenderer.problems(STEP)).anyMatch(p -> p.contains("http block"));
        assertThat(HttpRequestRenderer.problems(STEP.withHttp(http(null, "https://x", null, null,
                Map.of("type", "bearer", "token", "${secret:T}"))))).isEmpty();
        assertThatThrownBy(() -> HttpRequestRenderer.render(STEP, PROCESS, "se")).hasMessageContaining("no http block");
    }

    @Test
    void withInputsTheRequestSeesOnlyThemAndAnInputNotGivenIsLeftOut() throws Exception {
        // As a connector operation expands: templates over the inputs; the inputs over the process.
        var process = Process.builder().id("p").businessKey("BK").variables(List.of(new Variable("id", "7"),
                new Variable("thread_ts", "from-the-process"), new Variable("tags", "[\"vip\",\"late\"]"))).build();
        var http = new HttpCall(null, "POST", "https://chat.example.com/rooms/${room}/messages", null,
                Map.of("thread", "${thread_ts}", "lang", "${lang}"), Map.of("X-Room", "${room}"),
                Map.of("text", "${text}", "thread_ts", "${thread_ts}", "tags", "${tags}", "meta", Map.of("by", "${author}")),
                null, null, Map.of("ts", "body.ts"), null, null, "body.ok == false",
                Map.of("gone", new HttpCall.NamedError("status == 410", false)), "chat@1/post", "Chat · Post",
                Map.of("room", "R-${id}", "text", "Booking ${id} confirmed", "tags", "${tags}", "lang", "en"));

        var rendered = JSON.readTree(HttpRequestRenderer.render(STEP.withHttp(http), process, "se-1"));

        assertThat(rendered.path("url").asText()).isEqualTo("https://chat.example.com/rooms/R-7/messages");
        assertThat(rendered.path("query").toString()).isEqualTo("{\"lang\":\"en\"}");
        assertThat(rendered.path("headers").path("X-Room").asText()).isEqualTo("R-7");
        assertThat(JSON.readTree(rendered.path("body").asText()))
                .isEqualTo(JSON.readTree("{\"text\":\"Booking 7 confirmed\",\"tags\":[\"vip\",\"late\"],\"meta\":{}}"));
        assertThat(rendered.path("errorWhen").asText()).isEqualTo("body.ok == false");
        assertThat(rendered.path("errors").path("gone").path("when").asText()).isEqualTo("status == 410");
        assertThat(rendered.path("operation").asText()).isEqualTo("chat@1/post");
        assertThat(rendered.has("input")).isFalse();
    }

    @Test
    void problemsCoverInputsAndErrorRules() {
        var http = new HttpCall(null, null, "https://x", null, null, null, null, null, null, null, null, null,
                "body.ok ==", Map.of("e", new HttpCall.NamedError("status ==", null)), null, null, Map.of("a", "${id +}"));
        assertThat(HttpRequestRenderer.problems(STEP.withHttp(http)))
                .anyMatch(p -> p.contains("http.input.a"))
                .anyMatch(p -> p.contains("http.errorWhen"))
                .anyMatch(p -> p.contains("http.errors.e.when"));
        var unexpanded = new HttpCall(null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, "slack/chat.postMessage", null, Map.of());
        assertThat(HttpRequestRenderer.problems(STEP.withHttp(unexpanded))).anyMatch(p -> p.contains("was not expanded"));
    }
}
