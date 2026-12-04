package io.mateu.workflow.worker.files;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.util.ArrayList;
import java.util.List;

/**
 * RFC 4180 CSV: fields optionally quoted with {@code "}, a quote inside a quoted field doubled, line
 * breaks inside quotes kept. Streaming — one record at a time, so a large file never sits in memory.
 */
final class Csv {

    private Csv() {
    }

    static final class CsvReader implements AutoCloseable {
        private final Reader in;
        private final char delimiter;
        private int pushedBack = -2;
        private long line = 1;

        CsvReader(Reader in, char delimiter) {
            this.in = in;
            this.delimiter = delimiter;
        }

        /** The line the next record starts on (1-based), for error messages. */
        long line() {
            return line;
        }

        /** The next record, or null at the end. A blank line is skipped. */
        List<String> next() throws IOException {
            while (true) {
                var c = read();
                if (c == -1) {
                    return null;
                }
                if (c == '\r' || c == '\n') {
                    if (c == '\r') {
                        var n = read();
                        if (n != '\n') unread(n);
                    }
                    line++;
                    continue; // blank line
                }
                unread(c);
                return record();
            }
        }

        private List<String> record() throws IOException {
            var fields = new ArrayList<String>();
            var field = new StringBuilder();
            var quoted = false;
            var inQuotes = false;
            while (true) {
                var c = read();
                if (inQuotes) {
                    if (c == -1) {
                        throw new IOException("unterminated quoted field starting before line " + line);
                    }
                    if (c == '"') {
                        var n = read();
                        if (n == '"') {
                            field.append('"');
                        } else {
                            inQuotes = false;
                            unread(n);
                        }
                    } else {
                        if (c == '\n') line++;
                        field.append((char) c);
                    }
                    continue;
                }
                if (c == '"' && field.isEmpty() && !quoted) {
                    inQuotes = true;
                    quoted = true;
                } else if (c == delimiter) {
                    fields.add(field.toString());
                    field.setLength(0);
                    quoted = false;
                } else if (c == '\r' || c == '\n' || c == -1) {
                    if (c == '\r') {
                        var n = read();
                        if (n != '\n') unread(n);
                    }
                    if (c != -1) line++;
                    fields.add(field.toString());
                    return fields;
                } else {
                    field.append((char) c);
                }
            }
        }

        private int read() throws IOException {
            if (pushedBack != -2) {
                var c = pushedBack;
                pushedBack = -2;
                return c;
            }
            return in.read();
        }

        private void unread(int c) {
            pushedBack = c;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    /** Writes one record, quoting a field only when it needs it. */
    static void write(Writer out, List<?> fields, char delimiter) throws IOException {
        for (int i = 0; i < fields.size(); i++) {
            if (i > 0) out.write(delimiter);
            var value = fields.get(i);
            if (value == null) continue;
            var text = String.valueOf(value);
            if (text.indexOf(delimiter) >= 0 || text.indexOf('"') >= 0 || text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) {
                out.write('"');
                out.write(text.replace("\"", "\"\""));
                out.write('"');
            } else {
                out.write(text);
            }
        }
        out.write("\r\n");
    }
}
