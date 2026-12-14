package io.mateu.workflow.worker.remote.http;

/**
 * A minimal Server-Sent Events parser (the WHATWG event-stream format): fed one line at a time, without
 * its line terminator, it returns an event when a blank line ends one. {@code event}, {@code data} (several
 * lines joined with {@code \n}) and {@code id} are read; comments ({@code :…}) and {@code retry} are ignored.
 * Not thread-safe: one per connection.
 */
final class SseEventParser {

    /** A dispatched event; {@code name} is {@code message} when the server named none. */
    record Event(String name, String data, String id) {
    }

    private String name;
    private final StringBuilder data = new StringBuilder();
    private boolean hasData;
    private String id;

    /** @return the event this line completes, or null */
    Event line(String line) {
        if (line == null || line.isEmpty()) {
            return dispatch();
        }
        if (line.charAt(0) == ':') {
            return null;
        }
        var colon = line.indexOf(':');
        var field = colon < 0 ? line : line.substring(0, colon);
        var value = colon < 0 ? "" : line.substring(colon + 1);
        if (value.startsWith(" ")) {
            value = value.substring(1);
        }
        switch (field) {
            case "event" -> name = value;
            case "data" -> {
                if (hasData) {
                    data.append('\n');
                }
                data.append(value);
                hasData = true;
            }
            case "id" -> id = value;
            default -> {
                // retry and unknown fields: ignored
            }
        }
        return null;
    }

    private Event dispatch() {
        if (!hasData && name == null) {
            return null;
        }
        var event = new Event(name == null || name.isEmpty() ? "message" : name, data.toString(), id);
        name = null;
        data.setLength(0);
        hasData = false;
        return event;
    }
}
