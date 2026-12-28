package io.mateu.workflow.e2e.generated;

import io.mateu.workflow.e2e.support.E2eTestApplication;
import io.mateu.workflow.e2e.support.JpaNodes;
import io.mateu.workflow.e2e.support.MongoNodes;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.util.ArrayList;
import java.util.List;

/** The engine a case runs on: in memory, on SQL or on MongoDB, and the same database again after a restart. */
final class EngineAtWork {

    final String store;
    private List<String> database;
    ConfigurableApplicationContext context;

    EngineAtWork(String store) {
        this.store = store;
        fresh();
    }

    void fresh() {
        close();
        database = switch (store) {
            case "memory" -> List.of("--workflow.persistence=memory");
            case "mongo" -> {
                var name = MongoNodes.freshDatabase();
                var uri = MongoNodes.uri();
                yield List.of("--workflow.persistence=mongo", "--spring.mongodb.uri=" + uri + "/" + name,
                        "--spring.mongodb.database=" + name);
            }
            default -> {
                var args = new ArrayList<>(JpaNodes.freshDatabase());
                args.add("--workflow.persistence=jpa");
                args.add("--workflow.outbox-poll-interval-ms=20");
                yield args;
            }
        };
        up();
    }

    void restart() {
        close();
        up();
    }

    private void up() {
        var args = new ArrayList<>(database);
        args.add("--workflow.schedulers.background=false");
        args.add("--logging.level.root=ERROR");
        args.add("--logging.level.io.mateu.workflow=" + System.getProperty("generated.log", "OFF"));
        args.add("--spring.main.banner-mode=off");
        Class<?> application = store.equals("jpa") ? io.mateu.e2ejpa.durability.JpaE2eTestApplication.class : E2eTestApplication.class;
        context = new SpringApplicationBuilder(application, WorkerAndClock.class).web(WebApplicationType.NONE)
                .run(args.toArray(String[]::new));
    }

    void close() {
        if (context != null) {
            context.close();
            context = null;
        }
    }

    <T> T get(Class<T> type) {
        return context.getBean(type);
    }

    private Object relay;

    /** Waits until the engine has done all it can do at this moment. */
    void settle() {
        switch (store) {
            case "memory" -> { }
            case "mongo" -> {
                var relay = context.getBean(io.mateu.workflow.infra.out.mongo.MongoOutboxRelay.class);
                var template = context.getBean(org.springframework.data.mongodb.core.MongoTemplate.class);
                for (int i = 0; i < 4000; i++) {
                    relay.runOnce();
                    if (template.getCollection("ec_outbox").countDocuments(new org.bson.Document("status",
                            new org.bson.Document("$ne", "Error"))) == 0) {
                        return;
                    }
                    pause();
                }
                throw new IllegalStateException("the outbox does not empty");
            }
            default -> {
                var jdbc = context.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
                for (long until = System.nanoTime() + 20_000_000_000L; System.nanoTime() < until; ) {
                    if (jdbc.queryForObject("select count(*) from outbox_message_entity where status = 'Pending'", Integer.class) == 0) {
                        return;
                    }
                    pause();
                }
                throw new IllegalStateException("the outbox does not empty");
            }
        }
    }

    int parkedEvents() {
        return switch (store) {
            case "memory" -> 0;
            case "mongo" -> (int) context.getBean(org.springframework.data.mongodb.core.MongoTemplate.class)
                    .getCollection("ec_outbox").countDocuments(new org.bson.Document("status", "Error"));
            default -> context.getBean(org.springframework.jdbc.core.JdbcTemplate.class)
                    .queryForObject("select count(*) from outbox_message_entity where status = 'Error'", Integer.class);
        };
    }

    private static void pause() {
        java.util.concurrent.locks.LockSupport.parkNanos(300_000);
    }
}
