package io.mateu.workflow.runner;

import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/** Where the console's answers come from: a line at a time, null at the end. */
interface LineSource {

    String readLine() throws IOException;

    /**
     * Answers from two places at once, for a debug run: the process's stdin (an IDE console) and the debugger's REPL
     * ({@link #feed}). The end of stdin is not the end — an IDE may start the runner with no stdin at all — only
     * {@link #close()} is.
     */
    final class Merged implements LineSource {

        private static final String END = new String("\u0000end");
        private final BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        private volatile boolean waiting;

        Merged(InputStream stdin) {
            var pump = new Thread(() -> {
                try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(stdin,
                        java.nio.charset.StandardCharsets.UTF_8))) {
                    for (String line; (line = reader.readLine()) != null; ) {
                        lines.add(line);
                    }
                } catch (IOException ignored) {
                    // stdin closed: the REPL still answers
                }
            }, "eventconductor-stdin");
            pump.setDaemon(true);
            pump.start();
        }

        @Override
        public String readLine() {
            waiting = true;
            try {
                var line = lines.take();
                return line == END ? null : line;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } finally {
                waiting = false;
            }
        }

        /** Whether the run is blocked waiting for an answer now. */
        boolean waiting() {
            return waiting;
        }

        void feed(String line) {
            lines.add(line);
        }

        void close() {
            lines.add(END);
        }
    }
}
