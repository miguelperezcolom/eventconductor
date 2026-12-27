package io.mateu.workflow.infra.out.persistence;

import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.hibernate.Session;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.NonTransientDataAccessResourceException;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;

/**
 * Refuses what MariaDB and MySQL would not take in one statement ({@code max_allowed_packet}) before it is sent.
 *
 * <p>The server answers a larger one by closing the connection, and often does so before its driver has read why. What
 * is left is a lost connection, the same as an outage, and an outage is waited out: the write was tried again, and the
 * task that caused it sent again, for ever.
 *
 * <p>And, on any database, a value the engine could write and never read back: its JSON reader takes no text longer
 * than {@link #LONGEST_TEXT}. A forEach that collects its results can make one, though no worker may return it.
 */
@Component
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "jpa")
@RequiredArgsConstructor
class StatementLimit {

    /** Below this nobody is asked. The setting is 16 MB unless changed, and seldom lowered. */
    private static final int WORTH_ASKING = 1 << 20;

    /** MariaDB's own code for it, which is what the engine knows it by. */
    private static final int PACKET_TOO_LARGE = 1153;

    /** In characters. */
    static final int LONGEST_TEXT = com.fasterxml.jackson.core.StreamReadConstraints.DEFAULT_MAX_STRING_LEN;

    private final EntityManager entityManager;

    /**
     * @param what  what the text is of, for the reason
     * @param value one column of the row about to be written; the statement is larger than it, never smaller
     * @throws NonTransientDataAccessResourceException the server takes no statement that large
     */
    void check(String what, String value) {
        // At most three bytes a char in UTF-8 (a surrogate pair is two chars and four bytes).
        if (value == null || value.length() < WORTH_ASKING / 3) {
            return;
        }
        if (value.length() > LONGEST_TEXT && longestText(value) > LONGEST_TEXT) {
            throw refused(what + ": one value of more than " + LONGEST_TEXT + " characters, which could not be read back");
        }
        long bytes = value.getBytes(StandardCharsets.UTF_8).length;
        if (bytes < WORTH_ASKING) {
            return;
        }
        long limit = entityManager.unwrap(Session.class).doReturningWork(StatementLimit::of);
        if (bytes >= limit) {
            throw refused(what + " takes " + bytes + " bytes, and the server takes no statement larger than"
                    + " max_allowed_packet, " + limit + " bytes");
        }
    }

    private static NonTransientDataAccessResourceException refused(String reason) {
        return new NonTransientDataAccessResourceException(reason, new SQLException(reason, "HY000", PACKET_TOO_LARGE));
    }

    /** The length of the longest text in a JSON document, an escape counting as one character. */
    static int longestText(String json) {
        int longest = 0;
        int length = -1; // outside a text
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '"') {
                longest = Math.max(longest, length);
                length = length < 0 ? 0 : -1;
            } else if (length >= 0) {
                length++;
                if (c == '\\') {
                    i += i + 1 < json.length() && json.charAt(i + 1) == 'u' ? 5 : 1;
                }
            }
        }
        return longest;
    }

    private static long of(Connection connection) throws SQLException {
        var product = connection.getMetaData().getDatabaseProductName();
        if (!"MariaDB".equalsIgnoreCase(product) && !"MySQL".equalsIgnoreCase(product)) {
            return Long.MAX_VALUE;
        }
        try (var statement = connection.createStatement();
             var row = statement.executeQuery("SELECT @@max_allowed_packet")) {
            return row.next() ? row.getLong(1) : Long.MAX_VALUE;
        }
    }
}
