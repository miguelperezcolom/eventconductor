package io.mateu.workflow.infra.out.persistence;

import io.mateu.workflow.infra.in.scheduler.SchedulerLock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * {@link SchedulerLock} on the database's own locks ({@link DbLockDialect}): with several pods on one
 * database, only the one that takes the lock runs the pass.
 *
 * <p>Registered only in {@code workflow.persistence=jpa}, the one mode that has a database — and the
 * one where {@code spring-jdbc} is on the classpath — so a memory-mode application never loads this
 * class. Without a template or a dialect it runs the work unlocked, as the passes always did.
 */
@Component
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "jpa")
public class JdbcSchedulerLock implements SchedulerLock {

    private final ObjectProvider<JdbcTemplate> jdbcTemplate;
    private final ObjectProvider<DbLockDialect> dbLockDialect;

    public JdbcSchedulerLock(ObjectProvider<JdbcTemplate> jdbcTemplate, ObjectProvider<DbLockDialect> dbLockDialect) {
        this.jdbcTemplate = jdbcTemplate;
        this.dbLockDialect = dbLockDialect;
    }

    @Override
    public boolean runExclusively(long lockId, Runnable work) {
        var jdbc = jdbcTemplate.getIfAvailable();
        var dialect = dbLockDialect.getIfAvailable();
        if (jdbc == null || dialect == null) {
            work.run();
            return true;
        }
        Boolean ran = jdbc.execute((ConnectionCallback<Boolean>) con -> {
            if (!dialect.tryLock(con, lockId)) {
                return false; // another pod holds it
            }
            try {
                work.run();
            } finally {
                dialect.unlock(con, lockId);
            }
            return true;
        });
        return Boolean.TRUE.equals(ran);
    }
}
