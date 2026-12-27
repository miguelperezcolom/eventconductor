package io.mateu.workflow.application.services;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.mateu.workflow.crypto.UnknownEncryptionKeyException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/** The line says what happens to the row it names, and nothing of the others: those behind a batch wait for it. */
class MissingKeyWarningsTest {

    private final Logger log = (Logger) LoggerFactory.getLogger(MissingKeyWarningsTest.class);
    private final ListAppender<ILoggingEvent> said = new ListAppender<>();

    @AfterEach
    void forget() {
        log.detachAppender(said);
        MissingKeyWarnings.reset();
    }

    @Test
    void itSaysThatTheRowWaitsForItsKeyAndPromisesNothingOfTheOthers() {
        MissingKeyWarnings.reset();
        said.start();
        log.addAppender(said);

        MissingKeyWarnings.warn(log, "Batch operation b-1", new UnknownEncryptionKeyException("former", "Key 'former' is missing."));

        assertThat(said.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly("Batch operation b-1 cannot be"
                + " read and is left as it is until its key is back, when it goes on by itself. Key 'former' is missing.");
    }
}
