package io.mateu.workflow.e2e;

import io.mateu.workflow.domain.aggregates.ProcessStatus;
import io.mateu.workflow.e2e.support.MongoNodes;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.awaitility.Awaitility.await;

/**
 * MongoDB is away for a moment when the workers of two processes answer. Their answers are kept and told when it is back,
 * and telling one also runs the next worker of that process: the other process does not wait for it.
 */
class MongoLateAnswersOfTwoProcessesTest {

    static final String[] SHORT = {"--workflow.mongo.outbox.inline-grace-ms=1500", "--workflow.mongo.outbox.claim-lease-ms=1500"};
    final List<ConfigurableApplicationContext> nodes = new ArrayList<>();
    final String database = MongoNodes.freshDatabase();

    private ConfigurableApplicationContext node(String name, String... extra) {
        var node = MongoNodes.node(name, database, null, extra);
        nodes.add(node);
        return node;
    }

    @AfterEach
    void down() {
        MongoNodes.mend();
        nodes.forEach(ConfigurableApplicationContext::close);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void theOtherProcessGoesOnWhileTheNextStepOfTheFirstIsAtWork() throws Exception {
        var otherIsOver = new java.util.concurrent.CountDownLatch(1);
        var node = node("a", SHORT);
        var worker = MongoNodes.worker(node);
        var outage = new java.util.concurrent.atomic.AtomicBoolean();
        var both = new java.util.concurrent.CountDownLatch(2);
        worker.on("s2", (request, callback, n) -> {
            both.countDown();
            try {
                both.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            synchronized (outage) {
                if (!outage.getAndSet(true)) {
                    MongoNodes.database("admin").runCommand(new Document("configureFailPoint", "failCommand").append("mode", "alwaysOn")
                            .append("data", new Document("failCommands", List.of("update", "find", "findAndModify", "insert", "delete", "aggregate"))
                                    .append("closeConnection", true).append("appName", "a")));
                    CompletableFuture.runAsync(() -> {
                        sleep(3000);
                        MongoNodes.mend();
                    });
                }
            }
            callback.complete();
        });
        worker.on("s3", (request, callback, n) -> {
            if (n == 1) {
                try {
                    otherIsOver.await(30, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
            callback.complete();
        });
        var starts = List.of("one", "two").stream().map(key -> CompletableFuture.runAsync(() -> {
            try {
                MongoNodes.start(node, "sequential-3", key);
            } catch (RuntimeException e) {
                // goes on by itself
            }
        }, runnable -> new Thread(runnable).start())).toList();
        for (var start : starts) {
            start.get();
        }
        // Whichever was first is at its s3; the other one has nothing to wait for.
        await().atMost(Duration.ofSeconds(15)).ignoreExceptions().until(() -> List.of("one", "two").stream()
                .anyMatch(key -> MongoNodes.process(node, key).getStatus() == ProcessStatus.COMPLETED));
        otherIsOver.countDown();
        await().atMost(Duration.ofSeconds(15)).ignoreExceptions().until(() -> List.of("one", "two").stream()
                .allMatch(key -> MongoNodes.process(node, key).getStatus() == ProcessStatus.COMPLETED));
    }
}
