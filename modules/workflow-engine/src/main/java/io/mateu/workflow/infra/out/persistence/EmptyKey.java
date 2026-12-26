package io.mateu.workflow.infra.out.persistence;

/**
 * An empty lock or correlation key on Oracle, which stores {@code ''} as NULL: a lock's key could not be inserted
 * (its column is NOT NULL) and a wait for an empty key read as a wait for none, which no message matches. An empty
 * key works on every other database, and definitions rely on it, so there it is stored as a lone NUL — a character
 * no key can have ({@code InputLimits} refuses it) — and read back as what it was.
 */
final class EmptyKey {

    private static final String STORED = "\u0000";

    private EmptyKey() {
    }

    /** What to write, or compare a column with, for {@code key}. */
    static String toColumn(String key, boolean emptyIsNull) {
        return emptyIsNull && key != null && key.isEmpty() ? STORED : key;
    }

    /** The key a column's value stands for. */
    static String fromColumn(String stored) {
        return STORED.equals(stored) ? "" : stored;
    }
}
