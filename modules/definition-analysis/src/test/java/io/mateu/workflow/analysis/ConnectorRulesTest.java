package io.mateu.workflow.analysis;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ConnectorRulesTest {

    static final Map<String, Object> SLACK = Map.of(
            "id", "slack", "version", 1, "baseUrl", "https://slack.com/api",
            "auth", Map.of("types", List.of("bearer")),
            "operations", Map.of("chat.postMessage", Map.of(
                    "method", "POST", "path", "/chat.postMessage",
                    "input", Map.of("channel", Map.of("type", "string", "required", true),
                            "text", Map.of("type", "string", "required", true),
                            "unfurl", Map.of("type", "boolean")),
                    "body", Map.of("channel", "${channel}", "text", "${text}", "unfurl_links", "${unfurl}"),
                    "output", Map.of("ts", Map.of("from", "body.ts")),
                    "errorWhen", "body.ok == false")));

    @Test
    void parsesReferences() {
        assertThat(ConnectorRules.reference("slack/chat.postMessage"))
                .isEqualTo(new ConnectorRules.Reference("slack", null, "chat.postMessage"));
        assertThat(ConnectorRules.reference("slack@2/chat.postMessage").version()).isEqualTo(2);
        assertThat(ConnectorRules.reference("slack@2/chat.postMessage").pinned(3)).isEqualTo("slack@3/chat.postMessage");
        assertThat(ConnectorRules.reference("slack")).isNull();
        assertThat(ConnectorRules.reference(null)).isNull();
    }

    @Test
    void aWellFormedConnectorHasNoProblems() {
        assertThat(ConnectorRules.documentProblems(SLACK, "c")).isEmpty();
    }

    @Test
    void connectorProblemsAreAllReported() {
        assertThat(ConnectorRules.documentProblems(null, "c")).singleElement().asString().contains("empty");
        var problems = ConnectorRules.documentProblems(Map.of("id", "x", "version", 1.5, "baseUrl", "https://x",
                "auth", Map.of("types", List.of("password")), "extra", true,
                "operations", Map.of("op", Map.of("path", "/a", "bodyTemplate", "x", "body", Map.of(), "colour", "red",
                        "input", Map.of("1st", "text"), "output", "body", "errors", Map.of("e", Map.of())))), "c");
        assertThat(problems)
                .anyMatch(p -> p.contains("unknown field 'extra'"))
                .anyMatch(p -> p.contains("version must be a whole number"))
                .anyMatch(p -> p.contains("auth.types"))
                .anyMatch(p -> p.contains("unknown field 'colour'"))
                .anyMatch(p -> p.contains("both body and bodyTemplate"))
                .anyMatch(p -> p.contains("input '1st' must be an identifier"))
                .anyMatch(p -> p.contains("input '1st' must be { type"))
                .anyMatch(p -> p.contains("output must map"))
                .anyMatch(p -> p.contains("errors.e must define when"));
        assertThat(ConnectorRules.documentProblems(Map.of("id", "x", "version", 1, "baseUrl", "https://x",
                "operations", Map.of()), "c")).anyMatch(p -> p.contains("at least one operation"));
    }

    @Test
    void aStepUseIsCheckedAgainstTheOperation() {
        assertThat(ConnectorRules.useProblems(Map.of("operation", "slack/chat.postMessage",
                "input", Map.of("channel", "C1", "text", "${message}", "unfurl", false)), SLACK, "s")).isEmpty();
        assertThat(ConnectorRules.useProblems(Map.of("operation", "slack/chat.postMessage",
                "input", Map.of("channel", "", "unfurl", "yes", "colour", "red")), SLACK, "s"))
                .anyMatch(p -> p.contains("must give input 'channel'"))
                .anyMatch(p -> p.contains("must give input 'text'"))
                .anyMatch(p -> p.contains("gives input 'colour'"))
                .anyMatch(p -> p.contains("input 'unfurl': expected boolean"));
        assertThat(ConnectorRules.useProblems(Map.of("operation", "slack/chat.delete"), SLACK, "s"))
                .singleElement().asString().contains("does not define");
        assertThat(ConnectorRules.useProblems(Map.of("operation", "slack@3/chat.postMessage"), null, "s"))
                .singleElement().asString().contains("'slack@3', which is not known");
        assertThat(ConnectorRules.useProblems(Map.of("operation", "not a reference"), null, "s")).isEmpty();
    }

    @Test
    void everyMalformedPartOfAConnectorIsNamed() {
        var operations = new java.util.LinkedHashMap<String, Object>();
        operations.put("bad name!", Map.of("path", "/a"));
        operations.put("notAMap", "GET /a");
        operations.put("wrong", Map.of("method", "FETCH", "path", "no-slash/${missing}", "input", "text",
                "headers", Map.of("Authorization", "${secret:T}")));
        operations.put("types", Map.of("path", "/t", "input", Map.of("a", Map.of("type", "date", "required", "yes")),
                "output", Map.of("1st", Map.of("from", "body.x"), "noFrom", Map.of())));
        var problems = ConnectorRules.documentProblems(Map.of("id", "Bad", "version", 1, "baseUrl", "https://x/${secret:K}",
                "auth", "bearer", "operations", operations), "c");
        assertThat(problems)
                .anyMatch(p -> p.contains("id must be lower-case"))
                .anyMatch(p -> p.contains("baseUrl may not reference a secret"))
                .anyMatch(p -> p.contains("auth must be"))
                .anyMatch(p -> p.contains("the name must be letters"))
                .anyMatch(p -> p.contains("must be a map"))
                .anyMatch(p -> p.contains("method 'FETCH'"))
                .anyMatch(p -> p.contains("path must start with '/'"))
                .anyMatch(p -> p.contains("input must map input names"))
                .anyMatch(p -> p.contains("headers may not reference a secret"))
                .anyMatch(p -> p.contains("references 'missing'"))
                .anyMatch(p -> p.contains("type 'date'"))
                .anyMatch(p -> p.contains("required must be true or false"))
                .anyMatch(p -> p.contains("output '1st' must be an identifier"))
                .anyMatch(p -> p.contains("output 'noFrom' must define from"));
        assertThat(ConnectorRules.documentProblems(Map.of("id", "x", "version", 1, "baseUrl", "ftp://x",
                "operations", Map.of("a", Map.of())), "c")).anyMatch(p -> p.contains("must be an http(s) URL"));
    }

    @Test
    void literalInputsAreCheckedAgainstEveryType() {
        var connector = Map.of("id", "t", "version", 1, "baseUrl", "https://t", "operations", Map.of("op", Map.of(
                "input", Map.of("n", Map.of("type", "number"), "o", Map.of("type", "object"),
                        "a", Map.of("type", "array"), "s", Map.of("type", "string")))));
        assertThat(ConnectorRules.useProblems(Map.of("operation", "t/op",
                "input", Map.of("n", 1.5, "o", Map.of(), "a", List.of(), "s", "${x}")), connector, "s")).isEmpty();
        assertThat(ConnectorRules.useProblems(Map.of("operation", "t/op",
                "input", Map.of("n", "one", "o", "x", "a", "y"), "output", Map.of("v", " ")), connector, "s"))
                .anyMatch(p -> p.contains("input 'n'"))
                .anyMatch(p -> p.contains("input 'o'"))
                .anyMatch(p -> p.contains("input 'a'"))
                .anyMatch(p -> p.contains("output must map"));
    }
}
