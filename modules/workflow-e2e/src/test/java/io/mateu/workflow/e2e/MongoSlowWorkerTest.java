package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.Variable;
import io.mateu.workflow.e2e.support.MongoNodes;
import io.mateu.workflow.security.AuthorizationContext;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

/** In-process workers that take their time, with no fault anywhere: longer than the leases, which are short here. */
class MongoSlowWorkerTest {

    static final AuthorizationContext ANN = new AuthorizationContext("ann", List.of(), List.of());

    /** Two nodes on a database of their own. */
    private record Pair(ConfigurableApplicationContext a, ConfigurableApplicationContext b) implements AutoCloseable {
        static Pair up() {
            var database = MongoNodes.freshDatabase();
            var leases = new String[]{"--workflow.mongo.outbox.inline-grace-ms=1500", "--workflow.mongo.outbox.claim-lease-ms=1500",
                    "--workflow.process-lock-timeout-seconds=1"};
            return new Pair(MongoNodes.node("a", database, null, leases), MongoNodes.node("b", database, null, leases));
        }

        void takes(String stepId, long seconds) {
            for (var node : List.of(a, b)) {
                MongoNodes.worker(node).on(stepId, (request, callback, invocation) -> {
                    try {
                        Thread.sleep(seconds * 1000);
                    } catch (InterruptedException e) {
                        return;
                    }
                    callback.complete();
                });
            }
        }

        int runs(String stepId) {
            return MongoNodes.worker(a).invocationsOf(stepId) + MongoNodes.worker(b).invocationsOf(stepId);
        }

        long running() {
            return a.getBean(ProcessRepository.class).findAll().stream().filter(p -> p.getStatus() == ProcessStatus.RUNNING).count();
        }

        @Override
        public void close() {
            a.close();
            b.close();
        }
    }

    @Test
    void aWorkerThatOutlastsTheClaimOnItsEventRunsOnce() {
        try (var nodes = Pair.up()) {
            nodes.takes("s1", 15);
            MongoNodes.start(nodes.a, "sequential-3", "slow");
            assertThat(MongoNodes.process(nodes.a, "slow").getStatus()).isEqualTo(ProcessStatus.COMPLETED);
            assertThat(nodes.runs("s1")).isEqualTo(1);
        }
    }

    /** What the first start's worker takes is not time the second one waits: it is told at once. */
    @Test
    void aSecondStartOfASingletonIsSkippedWhileTheFirstOnesWorkerIsStillAtIt() throws Exception {
        try (var nodes = Pair.up()) {
            nodes.takes("api-reconcile", 8);
            var first = CompletableFuture.runAsync(() -> nodes.a.getBean(ProcessOperationsService.class)
                    .start("api-singleton", null, List.of(new Variable("account", "A-1")), ANN, null));
            Thread.sleep(2_000);
            assertThat(nodes.running()).isEqualTo(1);
            nodes.b.getBean(ProcessOperationsService.class)
                    .start("api-singleton", null, List.of(new Variable("account", "A-1")), ANN, null);
            assertThat(first.isDone()).as("the second one waited for the first one's worker").isFalse();
            first.join();
            assertThat(nodes.runs("api-reconcile")).isEqualTo(1);
        }
    }
}
