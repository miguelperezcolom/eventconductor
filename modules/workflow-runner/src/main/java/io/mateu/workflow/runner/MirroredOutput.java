package io.mateu.workflow.runner;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/**
 * The console of a debug run, written where it always goes and also handed, a line at a time (or whatever is
 * pending when it is flushed — a prompt waits on the same line), to the debugger as {@code output} events.
 */
final class MirroredOutput extends OutputStream {

    private final OutputStream console;
    private final Consumer<String> mirror;
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream();

    MirroredOutput(OutputStream console, Consumer<String> mirror) {
        this.console = console;
        this.mirror = mirror;
    }

    @Override
    public synchronized void write(int b) throws IOException {
        console.write(b);
        pending.write(b);
        if (b == '\n') {
            emit();
        }
    }

    @Override
    public synchronized void write(byte[] bytes, int offset, int length) throws IOException {
        console.write(bytes, offset, length);
        for (var i = offset; i < offset + length; i++) {
            pending.write(bytes[i]);
            if (bytes[i] == '\n') {
                emit();
            }
        }
    }

    @Override
    public synchronized void flush() throws IOException {
        console.flush();
        emit();
    }

    private void emit() {
        if (pending.size() > 0) {
            mirror.accept(pending.toString(StandardCharsets.UTF_8));
            pending.reset();
        }
    }
}
