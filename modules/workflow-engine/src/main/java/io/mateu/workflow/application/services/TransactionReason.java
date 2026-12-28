package io.mateu.workflow.application.services;

import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs work in a transaction and fails with what the work failed with, also when the rollback fails too. A driver that
 * closed its connection over the failure cannot roll back, and "unable to rollback" would take the place of the reason:
 * a lost connection, retried for ever, where the statement was at fault.
 *
 * <p>Only when the database gave that reason. A lookup by id over a connection that has just been lost does not fail:
 * Hibernate answers that there is nothing, so "no such step" may only mean that nobody could read it. With the
 * connection gone, what the work concluded from its reads is worth nothing, and the lost connection is the reason.
 */
public final class TransactionReason {

    private TransactionReason() {
    }

    public static void run(TransactionTemplate transactions, Runnable work) {
        var reason = new AtomicReference<RuntimeException>();
        try {
            transactions.executeWithoutResult(status -> keeping(reason, work));
        } catch (RuntimeException e) {
            throw reasonOr(reason, e);
        }
    }

    /** Runs {@code work} inside a transaction, keeping what it fails with in {@code reason}. */
    public static void keeping(AtomicReference<RuntimeException> reason, Runnable work) {
        try {
            work.run();
        } catch (RuntimeException e) {
            reason.set(e);
            throw e;
        }
    }

    /** What to throw for a transaction that ended in {@code thrown}. */
    public static RuntimeException reasonOr(AtomicReference<RuntimeException> reason, RuntimeException thrown) {
        var kept = reason.get();
        if (kept == null || kept == thrown) {
            return thrown;
        }
        if (!cameFromTheDatabase(kept) && EventFailures.isRetryable(thrown)) {
            thrown.addSuppressed(kept);
            return thrown;
        }
        kept.addSuppressed(thrown);
        return kept;
    }

    private static boolean cameFromTheDatabase(Throwable failure) {
        var depth = 0;
        for (var cause = failure; cause != null && depth++ < 20; cause = cause.getCause()) {
            if (cause instanceof SQLException) {
                return true;
            }
        }
        return false;
    }
}
