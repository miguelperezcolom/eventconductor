package io.mateu.workflow.analysis;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class HttpCallRulesTest {

    private static Map<String, Object> http(Object... pairs) {
        var map = new HashMap<String, Object>();
        for (int i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return map;
    }

    @Test
    void aConnectionOrAnAbsoluteUrlWithReferencedSecretsIsValid() {
        assertThat(HttpCallRules.problems(http("connection", "payments", "method", "post", "path", "/x"), "s")).isEmpty();
        assertThat(HttpCallRules.problems(http("url", "https://a.b/c", "auth",
                Map.of("type", "bearer", "token", "${secret:PARTNER_TOKEN}"), "retryOn", List.of("5xx", "connect", "429")), "s")).isEmpty();
        assertThat(HttpCallRules.problems(http("url", "https://a.b/c", "auth", "partner-key"), "s")).isEmpty();
    }

    @Test
    void aStoredCredentialIsNamedAndNothingElse() {
        assertThat(HttpCallRules.problems(http("connection", "chat", "auth", Map.of("credential", "slack-acme")), "s")).isEmpty();
        assertThat(HttpCallRules.problems(http("connection", "chat", "auth", Map.of("credential", "no spaces")), "s"))
                .anyMatch(p -> p.contains("credential"));
        assertThat(HttpCallRules.problems(http("connection", "chat", "auth",
                Map.of("credential", "slack-acme", "token", "${secret:T}")), "s")).anyMatch(p -> p.contains("credential"));
    }

    @Test
    void theRulesRefuseWhatCouldNotWorkOrWouldLeakACredential() {
        assertThat(HttpCallRules.problems(null, "s")).singleElement().asString().contains("http block");
        assertThat(HttpCallRules.problems(http(), "s")).anyMatch(p -> p.contains("exactly one of connection and url"));
        assertThat(HttpCallRules.problems(http("connection", "c", "url", "https://x"), "s")).anyMatch(p -> p.contains("exactly one"));
        assertThat(HttpCallRules.problems(http("url", "https://x", "path", "/p"), "s")).anyMatch(p -> p.contains("path is only"));
        assertThat(HttpCallRules.problems(http("connection", "c", "method", "BREW"), "s")).anyMatch(p -> p.contains("method"));
        assertThat(HttpCallRules.problems(http("connection", "c", "body", Map.of(), "bodyTemplate", "x"), "s")).anyMatch(p -> p.contains("both body"));
        assertThat(HttpCallRules.problems(http("connection", "c", "retryOn", List.of("often")), "s")).anyMatch(p -> p.contains("retryOn"));
        assertThat(HttpCallRules.problems(http("url", "https://x", "auth", Map.of("type", "bearer", "token", "abc123")), "s"))
                .anyMatch(p -> p.contains("auth.token must be a ${secret:NAME}"));
        assertThat(HttpCallRules.problems(http("connection", "c", "headers", Map.of("Authorization", "Bearer ${secret:T}")), "s"))
                .anyMatch(p -> p.contains("only allowed in an inline auth"));
        assertThat(HttpCallRules.problems(http("connection", "c", "auth", 42), "s")).anyMatch(p -> p.contains("profile name"));
    }

    @Test
    void namedErrorsAndErrorWhenHaveAShape() {
        assertThat(HttpCallRules.problems(http("url", "https://a.b/c", "errorWhen", "body.ok == false",
                "errors", Map.of("channel_not_found", Map.of("when", "body.error == 'x'", "retryable", false))), "s")).isEmpty();
        assertThat(HttpCallRules.problems(http("url", "https://a.b/c", "errors",
                Map.of("not a name", Map.of("when", "true"), "missing", Map.of("retryable", "yes"))), "s"))
                .anyMatch(p -> p.contains("error name 'not a name'"))
                .anyMatch(p -> p.contains("errors.missing must define when"));
        assertThat(HttpCallRules.problems(http("url", "https://a.b/c", "errorWhen", ""), "s"))
                .anyMatch(p -> p.contains("errorWhen"));
        assertThat(HttpCallRules.problems(http("url", "https://a.b/c", "auth",
                Map.of("credential", "gh", "accepts", List.of("bearer", "oauth2"))), "s"))
                .anyMatch(p -> p.contains("auth.accepts"));
        assertThat(HttpCallRules.problems(http("url", "https://a.b/c", "auth",
                Map.of("credential", "gh", "accepts", List.of("bearer"))), "s")).isEmpty();
    }

    @Test
    void aConnectorOperationIsCheckedAsWrittenAndRefusedUnexpandedAtRunTime() {
        var step = http("operation", "slack/chat.postMessage", "auth", Map.of("credential", "slack-acme"),
                "input", Map.of("channel", "#bookings"));
        assertThat(HttpCallRules.problems(step, "s", true)).isEmpty();
        assertThat(HttpCallRules.problems(step, "s")).singleElement().asString().contains("was not expanded");
        assertThat(HttpCallRules.problems(http("operation", "Slack chat", "url", null), "s", true))
                .anyMatch(p -> p.contains("is not <connector>[@<version>]/<operation>"));
        assertThat(HttpCallRules.problems(http("operation", "slack@2/chat.postMessage", "method", "GET",
                "body", Map.of(), "input", "text"), "s", true))
                .anyMatch(p -> p.contains("which defines method"))
                .anyMatch(p -> p.contains("which defines body"))
                .anyMatch(p -> p.contains("input must be a map"));
        assertThat(HttpCallRules.problems(http("operation", "slack/chat.postMessage",
                "input", Map.of("text", "${secret:T}")), "s", true)).anyMatch(p -> p.contains("${secret:"));
        // Expanded: the operation stays beside the request, which is checked as any other.
        assertThat(HttpCallRules.problems(http("operation", "slack@1/chat.postMessage",
                "url", "https://slack.com/api/chat.postMessage", "method", "POST", "input", Map.of()), "s")).isEmpty();
    }

    @Test
    void malformedInputAndErrorsAreRefused() {
        assertThat(HttpCallRules.problems(http("url", "https://a.b", "input", "x", "errors", "boom"), "s"))
                .anyMatch(p -> p.contains("input must be a map"))
                .anyMatch(p -> p.contains("errors must map"));
        assertThat(HttpCallRules.problems(http("url", "https://a.b", "errors",
                Map.of("e", Map.of("when", "true", "retryable", "maybe"))), "s"))
                .anyMatch(p -> p.contains("retryable must be true or false"));
    }
}
