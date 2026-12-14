package io.mateu.workflow.worker.remote.http;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SseEventParserTest {

    private static List<SseEventParser.Event> parse(String... lines) {
        var parser = new SseEventParser();
        var events = new ArrayList<SseEventParser.Event>();
        for (var line : lines) {
            var event = parser.line(line);
            if (event != null) {
                events.add(event);
            }
        }
        return events;
    }

    @Test
    void readsNamedEventsWithOrWithoutTheSpaceAfterTheColon() {
        var events = parse("event:task", "id:se-1", "data:{\"id\":\"se-1\"}", "",
                "event: ping", "data: ", "");
        assertThat(events).containsExactly(new SseEventParser.Event("task", "{\"id\":\"se-1\"}", "se-1"),
                new SseEventParser.Event("ping", "", "se-1"));
    }

    @Test
    void joinsDataLinesAndDefaultsTheNameToMessage() {
        assertThat(parse("data: a", "data:b", "data", ""))
                .containsExactly(new SseEventParser.Event("message", "a\nb\n", null));
    }

    @Test
    void ignoresCommentsRetryUnknownFieldsAndEmptyEvents() {
        assertThat(parse(": keep-alive", "", "retry: 1000", "foo: bar", "", null)).isEmpty();
        assertThat(parse("event: open", "")).containsExactly(new SseEventParser.Event("open", "", null));
    }
}
