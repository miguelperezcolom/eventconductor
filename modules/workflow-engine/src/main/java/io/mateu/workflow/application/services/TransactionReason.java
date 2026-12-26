package io.mateu.workflow.application.services;

import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs work in a transaction and fails with what the work failed with, also when the rollback fails too. A driver that
 * closed its connection over the failure cannot roll back, and "unable to rollback" would take the place of the reason:
 * a lost connection, retried for ever, where the statement was at fault.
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
        kept.addSuppressed(thrown);
        return kept;
    }
}
