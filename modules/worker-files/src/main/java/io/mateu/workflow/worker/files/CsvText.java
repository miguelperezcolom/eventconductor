package io.mateu.workflow.worker.files;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CoderResult;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * The text of a file, exactly: bytes that are not text in its charset are a
 * {@link java.nio.charset.CharacterCodingException}, thrown only once everything before them has been read,
 * so whoever reads knows on which line they are. A byte order mark says the charset, whatever the job is
 * configured with, and is not part of the text.
 */
final class CsvText extends Reader {

    private final InputStream in;
    private final CharsetDecoder decoder;
    private final ByteBuffer bytes = ByteBuffer.allocate(8192).flip();
    private final CharBuffer chars = CharBuffer.allocate(8192).flip();
    private CoderResult broken;
    private boolean lastBytes;
    private boolean finished;

    private CsvText(InputStream in, Charset charset) {
        this.in = in;
        this.decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT);
    }

    static CsvText of(InputStream raw, Charset charset) throws IOException {
        var in = new BufferedInputStream(raw);
        if (charset.name().startsWith("UTF-32")) {
            return new CsvText(in, charset); // its mark starts as UTF-16's does, and its decoder reads it
        }
        in.mark(3);
        var start = in.readNBytes(3);
        in.reset();
        if (start.length == 3 && start[0] == (byte) 0xEF && start[1] == (byte) 0xBB && start[2] == (byte) 0xBF) {
            in.skipNBytes(3);
            return new CsvText(in, StandardCharsets.UTF_8);
        }
        if (start.length >= 2 && start[0] == (byte) 0xFF && start[1] == (byte) 0xFE) {
            in.skipNBytes(2);
            return new CsvText(in, StandardCharsets.UTF_16LE);
        }
        if (start.length >= 2 && start[0] == (byte) 0xFE && start[1] == (byte) 0xFF) {
            in.skipNBytes(2);
            return new CsvText(in, StandardCharsets.UTF_16BE);
        }
        return new CsvText(in, charset);
    }

    Charset charset() {
        return decoder.charset();
    }

    @Override
    public int read() throws IOException {
        return chars.hasRemaining() || fill() ? chars.get() : -1;
    }

    @Override
    public int read(char[] target, int offset, int length) throws IOException {
        if (length == 0) return 0;
        if (!chars.hasRemaining() && !fill()) return -1;
        var n = Math.min(length, chars.remaining());
        chars.get(target, offset, n);
        return n;
    }

    private boolean fill() throws IOException {
        if (broken != null) {
            broken.throwException();
        }
        chars.clear();
        while (!finished && chars.position() == 0) {
            var result = decoder.decode(bytes, chars, lastBytes);
            if (result.isError()) {
                broken = result;
                if (chars.position() == 0) {
                    result.throwException();
                }
            } else if (result.isUnderflow()) {
                if (lastBytes) {
                    decoder.flush(chars);
                    finished = true;
                } else if (chars.position() == 0) {
                    bytes.compact();
                    var n = in.read(bytes.array(), bytes.position(), bytes.remaining());
                    lastBytes = n < 0;
                    bytes.position(bytes.position() + Math.max(0, n)).flip();
                }
            }
        }
        chars.flip();
        return chars.hasRemaining();
    }

    @Override
    public void close() throws IOException {
        in.close();
    }
}
