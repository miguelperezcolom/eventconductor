package io.mateu.workflow.application.out;

import java.util.function.Supplier;

/**
 * What is stored now, for the places that write something and then look at what others did meanwhile.
 *
 * <p>In READ COMMITTED every read sees it. In REPEATABLE READ, MariaDB's default, a transaction sees the database as
 * it was at its first read: two that each write their part and then look for the other's both miss it, and what the
 * second one should have done is left undone for good.
 */
public interface CommittedView {

    /** Whether the running transaction may miss what others have committed since it began. */
    boolean behind();

    /** Runs {@code work} where it sees all that is committed: a transaction of its own if this one is behind. */
    <T> T call(Supplier<T> work);

    /** For the stores in which no read is ever behind. */
    CommittedView ALWAYS = new CommittedView() {
        @Override
        public boolean behind() {
            return false;
        }

        @Override
        public <T> T call(Supplier<T> work) {
            return work.get();
        }
    };
}
