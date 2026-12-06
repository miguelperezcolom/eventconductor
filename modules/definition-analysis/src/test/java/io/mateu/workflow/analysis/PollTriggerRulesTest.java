package io.mateu.workflow.analysis;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PollTriggerRulesTest {

    private static Map<String, Object> poll(Object... pairs) {
        var map = new LinkedHashMap<String, Object>();
        map.put("every", "PT5M");
        map.put("http", Map.of("url", "https://sheets.example.com/rows", "auth", Map.of("credential", "sheets-acme")));
        map.put("itemId", "${item.id}");
        for (int i = 0; i < pairs.length; i += 2) {
            if (pairs[i + 1] == null) {
                map.remove((String) pairs[i]);
            } else {
                map.put((String) pairs[i], pairs[i + 1]);
            }
        }
        return map;
    }

    @Test
    void aCompletePollIsValid() {
        assertThat(PollTriggerRules.violations("new-rows", null, null,
                poll("items", "body.values", "cursor", "${max(items, i -> i.row)}", "initial", "start", "maxItems", 50),
                "triggers[0]")).isEmpty();
    }

    @Test
    void anIdIsRequiredAndNoDestinationOrType() {
        assertThat(PollTriggerRules.violations(null, null, null, poll(), "t"))
                .anyMatch(v -> v.contains("needs an id"));
        assertThat(PollTriggerRules.violations("bad id!", null, null, poll(), "t"))
                .anyMatch(v -> v.contains("not a valid trigger id"));
        assertThat(PollTriggerRules.violations("rows", "bookings", "com.acme.x", poll(), "t"))
                .anyMatch(v -> v.contains("takes no destination or type"));
    }

    @Test
    void everyIsARequiredDurationOfAtLeastTenSeconds() {
        assertThat(PollTriggerRules.violations("rows", null, null, poll("every", null), "t"))
                .anyMatch(v -> v.contains("poll.every is required"));
        assertThat(PollTriggerRules.violations("rows", null, null, poll("every", "5 minutes"), "t"))
                .anyMatch(v -> v.contains("not an ISO-8601 duration"));
        assertThat(PollTriggerRules.violations("rows", null, null, poll("every", "PT2S"), "t"))
                .anyMatch(v -> v.contains("shorter than"));
        assertThat(PollTriggerRules.duration("PT10S")).isEqualTo(Duration.ofSeconds(10));
        assertThat(PollTriggerRules.duration("nope")).isNull();
    }

    @Test
    void theHttpBlockFollowsTheHttpCallRulesWithoutOutputOrRetryOn() {
        assertThat(PollTriggerRules.violations("rows", null, null, poll("http", null), "t"))
                .anyMatch(v -> v.contains("poll.http is required"));
        assertThat(PollTriggerRules.violations("rows", null, null,
                poll("http", Map.of("url", "https://a.b/c", "connection", "sheets")), "t"))
                .anyMatch(v -> v.contains("exactly one of connection and url"));
        assertThat(PollTriggerRules.violations("rows", null, null,
                poll("http", Map.of("url", "https://a.b/c", "output", Map.of("x", "body"), "retryOn", List.of("5xx"))), "t"))
                .anyMatch(v -> v.contains("output is not read by a poll"))
                .anyMatch(v -> v.contains("retryOn does not apply"));
        assertThat(PollTriggerRules.violations("rows", null, null,
                poll("http", Map.of("url", "https://a.b/c", "auth", Map.of("type", "bearer", "token", "literal"))), "t"))
                .anyMatch(v -> v.contains("${secret:NAME}"));
    }

    @Test
    void aConnectorOperationIsValidAsWrittenAndMustBeExpandedByTheTimeTheEngineRunsIt() {
        var operation = poll("http", Map.of("operation", "google-sheets/values.get",
                "auth", Map.of("credential", "partner-sheet"),
                "input", Map.of("spreadsheetId", "abc", "range", "Bookings!A2:C")));
        assertThat(PollTriggerRules.violations("rows", null, null, operation, "t", true)).isEmpty();
        assertThat(PollTriggerRules.violations("rows", null, null, operation, "t"))
                .anyMatch(v -> v.contains("which was not expanded"));
        assertThat(PollTriggerRules.violations("rows", null, null,
                poll("http", Map.of("operation", "google-sheets/values.get", "query", Map.of("q", "x"))), "t", true))
                .anyMatch(v -> v.contains("which defines query"));
    }

    @Test
    void itemIdIsRequiredInitialIsSkipOrStartAndMaxItemsIsBounded() {
        assertThat(PollTriggerRules.violations("rows", null, null, poll("itemId", null), "t"))
                .anyMatch(v -> v.contains("poll.itemId is required"));
        assertThat(PollTriggerRules.violations("rows", null, null, poll("initial", "all"), "t"))
                .anyMatch(v -> v.contains("not skip or start"));
        assertThat(PollTriggerRules.violations("rows", null, null, poll("maxItems", 0), "t"))
                .anyMatch(v -> v.contains("between 1 and"));
        assertThat(PollTriggerRules.violations("rows", null, null, poll("maxItems", "lots"), "t"))
                .anyMatch(v -> v.contains("between 1 and"));
        assertThat(PollTriggerRules.violations("rows", null, null, poll("since", "x"), "t"))
                .anyMatch(v -> v.contains("poll.since is not a poll field"));
        assertThat(PollTriggerRules.violations("rows", null, null, null, "t"))
                .anyMatch(v -> v.contains("poll must be a block"));
    }
}
