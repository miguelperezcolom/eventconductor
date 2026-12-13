package io.mateu.workflow.runner;

import io.mateu.workflow.test.WaitingTask;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * Asks on the console. An answer is one line:
 *
 * <ul>
 *   <li>empty — complete with no values;</li>
 *   <li>{@code {"approved": true}} — a JSON object;</li>
 *   <li>{@code approved=true comment="looks fine"} — key=value pairs, each value JSON when it reads as JSON;</li>
 *   <li>{@code :fail CODE} — fail the task (retryable), {@code :fail CODE final} — fail it for good;</li>
 *   <li>{@code :abort} — cancel the process and stop.</li>
 * </ul>
 *
 * The end of the input (an IDE console closed, a pipe drained) is no answer: the run stops as with {@code --no-input}.
 */
final class ConsolePrompter implements Prompter {

    private final LineSource in;
    private final PrintStream out;

    ConsolePrompter(BufferedReader in, PrintStream out) {
        this(in::readLine, out);
    }

    ConsolePrompter(LineSource in, PrintStream out) {
        this.in = in;
        this.out = out;
    }

    @Override
    public Answer answerTask(WaitingTask task, String label, String formId) {
        out.println();
        out.println("  ⏸ " + label + (task.isUserTask() ? " is waiting for a person"
                + (formId == null || formId.isBlank() ? "" : " (form '" + formId + "')")
                : " is waiting for its worker" + (task.taskId() == null || task.taskId().isBlank() ? ""
                        : " (task '" + task.taskId() + "')") + ", which is not in this run"));
        var sent = new LinkedHashMap<String, String>();
        task.variables().forEach((name, value) -> {
            if (!name.startsWith("__")) {
                sent.put(name, Json.brief(value, 80));
            }
        });
        if (!sent.isEmpty()) {
            out.println("    it was sent: " + sent);
        }
        return ask(task.isUserTask() ? "the submitted values" : "the task's result", true);
    }

    @Override
    public Answer answerMessage(String label, String messageName, String correlationKey,
                                java.time.LocalDateTime nextDue) {
        out.println();
        out.println("  ⏸ " + label + " is waiting for message '" + messageName + "'"
                + (correlationKey == null ? "" : " (key " + correlationKey + ")"));
        if (nextDue != null) {
            out.println("    or type :wait to let time pass until " + nextDue.toString().replace('T', ' ')
                    + ", when something falls due (a deadline, a timeout)");
        }
        while (true) {
            var answer = ask("the message's variables, to send it", false);
            if (answer instanceof Wait && nextDue == null) {
                out.println("    nothing falls due while it waits: send the message or :abort");
                continue;
            }
            return answer;
        }
    }

    private Answer ask(String what, boolean canFail) {
        while (true) {
            out.println("    enter " + what + " — JSON or key=value pairs, empty for none"
                    + (canFail ? "; :fail CODE [final]" : "; :wait") + "; :abort");
            out.print("    > ");
            out.flush();
            String line;
            try {
                line = in.readLine();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            if (line == null) {
                out.println();
                return null;
            }
            try {
                var answer = parse(line, canFail);
                if (answer != null) {
                    return answer;
                }
            } catch (IllegalArgumentException e) {
                out.println("    " + e.getMessage());
            }
        }
    }

    /** One answer line; null to ask again (help). */
    static Answer parse(String line, boolean canFail) {
        var text = line.strip();
        if (text.equals(":abort")) {
            return new Abort();
        }
        if (text.equals(":wait")) {
            if (canFail) {
                throw new IllegalArgumentException("a task waits for an answer; time does not answer it");
            }
            return new Wait();
        }
        if (text.startsWith(":fail")) {
            if (!canFail) {
                throw new IllegalArgumentException("a message cannot fail; send it or :abort");
            }
            var words = text.substring(5).strip().split("\\s+");
            if (words.length == 0 || words[0].isBlank()) {
                throw new IllegalArgumentException(":fail needs an error code, e.g. :fail CARD_DECLINED");
            }
            return new Fail(words[0], !(words.length > 1 && words[1].equalsIgnoreCase("final")));
        }
        if (text.startsWith(":")) {
            throw new IllegalArgumentException("unknown command " + text.split("\\s+")[0]);
        }
        if (text.startsWith("{")) {
            try {
                return new Complete(Json.object(text, "the answer"));
            } catch (RunOptions.InvalidArguments e) {
                throw new IllegalArgumentException(e.getMessage());
            }
        }
        var values = new LinkedHashMap<String, Object>();
        for (var token : tokens(text)) {
            var equals = token.indexOf('=');
            if (equals <= 0) {
                throw new IllegalArgumentException("'" + token + "' is not key=value");
            }
            values.put(token.substring(0, equals), Json.typed(token.substring(equals + 1)));
        }
        return new Complete(values);
    }

    /** Splits on spaces outside double quotes; {@code k="a b"} is one token, its value keeping its quotes. */
    static List<String> tokens(String text) {
        var tokens = new ArrayList<String>();
        var current = new StringBuilder();
        var quoted = false;
        for (var i = 0; i < text.length(); i++) {
            var c = text.charAt(i);
            if (c == '"' && (i == 0 || text.charAt(i - 1) != '\\')) {
                quoted = !quoted;
                current.append(c);
            } else if (Character.isWhitespace(c) && !quoted) {
                if (!current.isEmpty()) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (quoted) {
            throw new IllegalArgumentException("a quote is not closed");
        }
        if (!current.isEmpty()) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    /** For a test: answers from a list of lines, as if typed. */
    static ConsolePrompter scripted(PrintStream out, String... lines) {
        return new ConsolePrompter(new BufferedReader(new java.io.StringReader(String.join("\n", lines)
                + (lines.length == 0 ? "" : "\n"))), out);
    }
}
