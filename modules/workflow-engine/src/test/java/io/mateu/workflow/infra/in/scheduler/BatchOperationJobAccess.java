package io.mateu.workflow.infra.in.scheduler;

import io.mateu.workflow.application.services.BatchOperationService;
import io.mateu.workflow.infra.config.BatchOperationProperties;
import io.mateu.workflow.infra.out.persistence.DbLockDialect;
import io.mateu.workflow.infra.out.persistence.JdbcSchedulerLock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/** A {@link BatchOperationJob}'s tick, for tests in other packages. */
public final class BatchOperationJobAccess {

    private final BatchOperationJob job;

    private BatchOperationJobAccess(BatchOperationJob job) {
        this.job = job;
    }

    public static BatchOperationJobAccess of(BatchOperationService service, BatchOperationProperties properties,
                                             ObjectProvider<JdbcTemplate> jdbc, ObjectProvider<DbLockDialect> dialect) {
        var beans = new StaticListableBeanFactory();
        beans.addBean("schedulerLock", new JdbcSchedulerLock(jdbc, dialect));
        return new BatchOperationJobAccess(new BatchOperationJob(service, properties,
                beans.getBeanProvider(SchedulerLock.class)));
    }

    public boolean runOnce() {
        return job.runOnce() > 0;
    }
}
