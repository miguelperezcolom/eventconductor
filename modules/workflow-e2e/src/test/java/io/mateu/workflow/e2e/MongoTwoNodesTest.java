package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.BufferedMessage;
import io.mateu.workflow.application.out.BufferedMessageRepository;
import io.mateu.workflow.application.out.ProcessRepository;
import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.e2e.support.MongoNodes;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Two healthy nodes at once on what must happen once. */
class MongoTwoNodesTest {

    static String database;
    static ConfigurableApplicationContext a;
    static ConfigurableApplicationContext b;

    @BeforeAll
    static void up() {
        database = MongoNodes.freshDatabase();
        a = MongoNodes.node("a", database, null, "--workflow.process-lock-timeout-seconds=30");
        b = MongoNodes.node("b", database, null, "--workflow.process-lock-timeout-seconds=30");
    }

    @AfterAll
    static void down() {
        a.close();
        b.close();
    }

    /** Runs {@code n} of these at the same instant, half on each node; what each gave, or null if it threw. */
    private static <T> List<T> atOnce(int n, java.util.function.Function<ConfigurableApplicationContext, T> what) throws Exception {
        var pool = Executors.newFixedThreadPool(n);
        var go = new CountDownLatch(1);
        var tasks = new ArrayList<java.util.concurrent.Future<T>>();
        for (int i = 0; i < n; i++) {
            var node = i % 2 == 0 ? a : b;
            tasks.add(pool.submit((Callable<T>) () -> {
                go.await();
                return what.apply(node);
            }));
        }
        go.countDown();
        var results = new ArrayList<T>();
        for (var task : tasks) {
            try {
                results.add(task.get(60, TimeUnit.SECONDS));
            } catch (java.util.concurrent.ExecutionException e) {
                results.add(null);
            }
        }
        pool.shutdown();
        return results;
    }

    @Test
    void oneBusinessKeyStartsOneProcess() throws Exception {
        for (int round = 0; round < 10; round++) {
            var key = "same-" + round;
            atOnce(8, node -> {
                MongoNodes.start(node, "sequential-3", key);
                return key;
            });
            assertThat(a.getBean(ProcessRepository.class).findAllByBusinessKey(key)).hasSize(1);
        }
    }

    @Test
    void theStartsThatLostTheBusinessKeyLeaveNothingBehind() throws Exception {
        for (int round = 0; round < 10; round++) {
            var key = "lost-" + round;
            atOnce(8, node -> {
                MongoNodes.start(node, "sequential-3", key);
                return key;
            });
        }
        var known = a.getBean(ProcessRepository.class).findAll().stream().map(p -> p.id()).collect(java.util.stream.Collectors.toSet());
        var orphans = new HashSet<String>();
        for (var step : MongoNodes.database(database).getCollection("ec_step_execution").find()) {
            if (!known.contains(step.getString("processId"))) {
                orphans.add(step.getString("processId"));
            }
        }
        assertThat(orphans).as("processes that do not exist and have steps").hasSize(0);
    }

    private static String take(BufferedMessageRepository messages, String key, Instant now) {
        var taker = java.util.UUID.randomUUID().toString();
        while (true) {
            var found = messages.find(taker, key, now.minusSeconds(60), Instant.now(), m -> "mine".equals(m.payload()));
            if (found.isEmpty()) {
                return "none";
            }
            if (messages.claim(found.get(), taker)) {
                messages.used(found.get());
                return found.get().id();
            }
        }
    }

    @Test
    void aKeptMessageIsTakenOnceAndAStrangersNever() throws Exception {
        for (int round = 0; round < 10; round++) {
            var key = "take-" + round;
            var now = Instant.now();
            for (int i = 0; i < 30; i++) {
                a.getBean(BufferedMessageRepository.class).save(new BufferedMessage(key + "-" + i, key, "m", "k",
                        i % 3 == 2 ? "stranger" : "mine", now.plusNanos(i * 10_000L), now.plusSeconds(600)));
            }
            var taken = atOnce(24, node -> take(node.getBean(BufferedMessageRepository.class), key, now));
            assertThat(taken).doesNotContain((String) null);
            assertThat(taken.stream().filter(id -> !id.equals("none")).toList()).hasSize(20).doesNotHaveDuplicates();
        }
    }
}
