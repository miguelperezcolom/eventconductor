package io.mateu.workflowdist.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.application.readmodel.ProcessIndexProjection;
import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.events.domain.ProcessStatusChanged;
import io.mateu.workflow.processindex.JdbcProcessIndexStore;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Two real shards (own database and topics), the shared topics, a fleet database and a projector. */
public final class ShardedFleet implements AutoCloseable {

    public final String p;                       // prefix of this fleet
    public final String[] shards;
    public final JdbcTemplate fleet;
    public final Map<String, ConfigurableApplicationContext> pods = new LinkedHashMap<>();
    private volatile boolean projecting = true;
    private Thread projector;

    public ShardedFleet(String prefix, boolean projector) {
        this.p = prefix;
        this.shards = new String[]{prefix + "a", prefix + "b"};
        DistInfra.ensureStarted();
        DistInfra.createDatabase(p + "fleet");
        fleet = DistInfra.jdbcFor(p + "fleet");
        for (var v : List.of("V1__process_index", "V2__process_placement", "V3__process_index_name",
                "V4__message_subscription", "V5__process_index_search_attribute")) {
            try (var in = ShardedFleet.class.getResourceAsStream("/db/migration/processindex/" + v + ".sql")) {
                fleet.execute(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }
        var topics = new ArrayList<>(List.of("messages-" + p, "process-index-" + p, "work"));
        for (var s : shards) {
            DistInfra.createDatabase(s);
            topics.addAll(List.of("upstream-" + s, "outbox-" + s, "downstream-" + s, "dead-letter-" + s));
        }
        topics.forEach(t -> DistInfra.createTopics(List.of(t)));
        if (projector) startProjector();
    }

    public JdbcTemplate db(int shard) {
        return DistInfra.jdbcFor(shards[shard]);
    }

    public ConfigurableApplicationContext start(int shard, String pod, Map<String, String> extra) {
        var shardId = shards[shard];
        var s = new LinkedHashMap<String, String>();
        s.put("spring.datasource.url", DistInfra.jdbcUrlFor(shardId));
        s.put("spring.datasource.username", DistInfra.postgresUsername());
        s.put("spring.datasource.password", DistInfra.postgresPassword());
        s.put("workflow.sharding.enabled", "true");
        s.put("workflow.sharding.shard-id", shardId);
        s.put("workflow.sharding.active-shards", String.join(",", shards));
        s.put("workflow.sharding.placement.datasource.url", DistInfra.jdbcUrlFor(p + "fleet"));
        s.put("workflow.sharding.placement.datasource.username", DistInfra.postgresUsername());
        s.put("workflow.sharding.placement.datasource.password", DistInfra.postgresPassword());
        s.put("workflow.projection.enabled", "true");
        s.put("workflow.projection.mode", "remote");
        s.put("workflow.projection.datasource.url", DistInfra.jdbcUrlFor(p + "fleet"));
        s.put("workflow.projection.datasource.username", DistInfra.postgresUsername());
        s.put("workflow.projection.datasource.password", DistInfra.postgresPassword());
        s.put("spring.cloud.function.definition", "consumeOutbox;consumeUpstream;consumeMessages");
        var b = "spring.cloud.stream.bindings.";
        for (var in : List.of("Upstream", "Outbox", "Messages")) {
            var low = in.toLowerCase();
            s.put(b + "consume" + in + "-in-0.destination", low + "-" + (in.equals("Messages") ? p : shardId));
            s.put(b + "consume" + in + "-in-0.group", "orchestrator-" + low + "-" + shardId);
            s.put(b + "consume" + in + "-in-0.consumer.batch-mode", "true");
            s.put(b + "consume" + in + "-in-0.consumer.concurrency", "2");
        }
        s.put(b + "upstream.destination", "upstream-" + shardId);
        s.put(b + "outbox.destination", "outbox-" + shardId);
        s.put(b + "downstream.destination", "downstream-" + shardId);
        s.put(b + "deadLetter.destination", "dead-letter-" + shardId);
        s.put(b + "messages.destination", "messages-" + p);
        s.put(b + "processIndex.destination", "process-index-" + p);
        s.putAll(extra);
        s.forEach(System::setProperty);
        try {
            var context = DistInfra.startOrchestrator(new HashMap<>());
            pods.put(pod, context);
            return context;
        } finally {
            s.keySet().forEach(System::clearProperty);
        }
    }

    public void startProjector() {
        projecting = true;
        projector = new Thread(() -> {
            var store = new JdbcProcessIndexStore(fleet.getDataSource());
            var mapper = new ObjectMapper().findAndRegisterModules();
            try (var consumer = new KafkaConsumer<String, String>(Map.of(
                    "bootstrap.servers", DistInfra.bootstrapServers(), "group.id", "projector-" + p,
                    "auto.offset.reset", "earliest"), new StringDeserializer(), new StringDeserializer())) {
                consumer.subscribe(List.of("process-index-" + p));
                while (projecting) {
                    for (var record : consumer.poll(Duration.ofMillis(200))) {
                        try {
                            ProcessIndexProjection.apply(store,
                                    (ProcessStatusChanged) mapper.readValue(record.value(), DomainEvent.class));
                        } catch (Exception e) {
                            System.err.println("Fleet projector: " + e + " on " + record.value());
                        }
                    }
                    consumer.commitSync();
                }
            }
        }, "fleet-projector");
        projector.setDaemon(true);
        projector.start();
    }

    public void stopProjector() throws InterruptedException {
        projecting = false;
        projector.join(10_000);
    }

    public long count(int shard, String sql, Object... args) {
        return db(shard).queryForObject(sql, Long.class, args);
    }

    /** Processes holding, or having held, this business key, per shard. */
    public List<Long> processes(String key) {
        var out = new ArrayList<Long>();
        for (int i = 0; i < shards.length; i++) {
            out.add(count(i, "SELECT count(*) FROM process_entity WHERE business_key = ? OR released_business_key = ?", key, key));
        }
        return out;
    }

    public String status(int shard, String key) {
        return db(shard).queryForList("SELECT status FROM process_entity WHERE business_key = ?", String.class, key)
                .stream().findFirst().orElse(null);
    }

    public boolean waiting(int shard, String key) {
        return count(shard, "SELECT count(*) FROM step_execution_entity s JOIN process_entity p ON p.id = s.process_id"
                + " WHERE p.business_key = ? AND s.step_id = 'wait' AND s.status = 'PENDING' AND s.awaiting_message_name IS NOT NULL", key) == 1;
    }

    public long pendingOutbox(int shard) {
        return count(shard, "SELECT count(*) FROM outbox_message_entity WHERE status = 'Pending'");
    }

    @Override
    public void close() {
        projecting = false;
        pods.values().forEach(ConfigurableApplicationContext::close);
    }
}
