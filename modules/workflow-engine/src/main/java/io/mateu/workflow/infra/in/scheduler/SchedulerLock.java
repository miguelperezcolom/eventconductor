package io.mateu.workflow.infra.in.scheduler;

/**
 * Makes a scheduler pass run on one node at a time where there is a shared database, and simply run
 * where there is none.
 *
 * <p>The passes that exist in every persistence mode — the batch-operations runner, the retention
 * purge — used to take the database lock themselves, through an {@code ObjectProvider<JdbcTemplate>}.
 * Asking for that provider is enough to need {@code spring-jdbc} on the classpath: resolving the
 * constructor's generic type fails with {@code TypeNotPresentException} before the provider is ever
 * asked whether a template exists. That made spring-jdbc a hidden requirement of
 * {@code workflow.persistence=memory}, which has no database at all. The lock now lives behind this
 * port: {@link #LOCAL} when nothing else is registered, the JDBC one ({@code JdbcSchedulerLock}) in
 * {@code workflow.persistence=jpa}, a lease document ({@code MongoSchedulerLock}) in {@code mongo}.
 */
public interface SchedulerLock {

    /**
     * Runs {@code work} on the calling thread if this node holds {@code lockId} for the duration, and
     * releases it afterwards.
     *
     * @return whether the work ran; {@code false} when another node holds the lock
     */
    boolean runExclusively(long lockId, Runnable work);

    /** No shared database: this node is the only one, so the work always runs. */
    SchedulerLock LOCAL = (lockId, work) -> {
        work.run();
        return true;
    };
}
