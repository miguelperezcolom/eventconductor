package io.mateu.workflow.application.services;

import io.mateu.workflow.crypto.UnknownEncryptionKeyException;
import io.mateu.workflow.crypto.VariableDecryptionException;
import org.slf4j.Logger;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Says which stored rows cannot be opened, once each and not on every pass that comes across them: a deadline
 * scan or an outbox relay meets the same row several times a second for as long as its key is missing. Per
 * reason it names the first {@value #NAMED} and then says that there are more; an hour later it starts over.
 */
public final class MissingKeyWarnings {

    static final int NAMED = 20;
    private static final int MAX_REASONS = 100;
    private static final long AGAIN_AFTER_NANOS = 3_600_000_000_000L;

    private static final class Said {
        final long since = System.nanoTime();
        final Set<String> named = new HashSet<>();
        boolean more;
    }

    private static final Map<String, Said> SAID = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Said> eldest) {
            return size() > MAX_REASONS;
        }
    };

    private MissingKeyWarnings() {
    }

    /** @param what the row, as a log line names it: {@code "Process 4f…"} */
    public static void warn(Logger log, String what, VariableDecryptionException failure) {
        var missing = failure instanceof UnknownEncryptionKeyException;
        boolean name;
        boolean more = false;
        synchronized (SAID) {
            var said = SAID.get(failure.getMessage());
            if (said == null || System.nanoTime() - said.since > AGAIN_AFTER_NANOS) {
                said = new Said();
                SAID.put(failure.getMessage(), said);
            }
            name = said.named.size() < NAMED && said.named.add(what);
            if (!name && !said.more && !said.named.contains(what)) {
                said.more = more = true;
            }
        }
        if (name) {
            log.warn("{} cannot be read and is left as it is{}. {}", what,
                    missing ? " until its key is back, when it goes on by itself" : "", failure.getMessage());
        } else if (more) {
            log.warn("More than {} rows cannot be read for the same reason; the rest are not named. {}", NAMED,
                    failure.getMessage());
        }
    }

    /** Forgets what was said, for tests. */
    static void reset() {
        synchronized (SAID) {
            SAID.clear();
        }
    }
}
