package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.e2e.support.AbstractJpaE2eTest;
import io.mateu.workflow.e2e.support.TestWorker;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * As many starts under a {@code startPolicy} at once as the pool has connections, each in a web request that keeps the
 * connection it has used (Spring's {@code open-in-view}): none may need a second one, or they all wait for each other.
 */
@TestPropertySource(properties = {
        "spring.datasource.hikari.maximum-pool-size=6",
        "spring.datasource.hikari.connection-timeout=8000"})
class StartsUnderAPolicyWithAFullPoolJpaE2eTest extends AbstractJpaE2eTest {

    private static final int POOL = 6;

    @Autowired ProcessOperationsService processes;
    @Autowired WorkflowDefinitionRepository definitions;
    @Autowired EntityManagerFactory entityManagers;

    @Test
    void theyAllStart() throws Exception {
        worker.on("api-export", TestWorker.succeed());
        var together = new CyclicBarrier(POOL);
        List<Callable<Boolean>> requests = new ArrayList<>();
        for (int i = 0; i < POOL; i++) {
            var tenant = "full-pool-" + i;
            requests.add(() -> inARequest(() -> {
                definitions.findById("api-throttled").orElseThrow(); // from here on this request holds a connection
                together.await(60, TimeUnit.SECONDS);
                return processes.start("api-throttled", tenant, List.of(new Variable("tenant", tenant)), null, null)
                        .created();
            }));
        }
        try (var threads = Executors.newFixedThreadPool(POOL)) {
            for (var answer : threads.invokeAll(requests)) {
                assertThat(answer.get()).isTrue();
            }
        }
    }

    /** What Spring's OpenEntityManagerInViewInterceptor does around a request. */
    private <T> T inARequest(Callable<T> request) throws Exception {
        var em = entityManagers.createEntityManager();
        TransactionSynchronizationManager.bindResource(entityManagers, new EntityManagerHolder(em));
        try {
            return request.call();
        } finally {
            TransactionSynchronizationManager.unbindResource(entityManagers);
            EntityManagerFactoryUtils.closeEntityManager(em);
        }
    }
}
