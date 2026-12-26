package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.CronScheduleRepository;
import io.mateu.workflow.application.out.SchedulePauseRepository;
import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.infra.in.scheduler.InMemoryCronStartScheduler;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Service;

import java.time.ZonedDateTime;
import java.util.concurrent.TimeUnit;

/**
 * Cron starts in Mongo mode: the memory scheduler's scan, run by one node at a time (a {@link MongoMutex}
 * named {@code cron}) and remembering, in {@code ec_cron_state}, the occurrence each schedule fired last and
 * the business key of the process it started last — so an occurrence is started once however many nodes scan,
 * and a restart goes on from there (occurrences missed meanwhile handled by the schedule's {@code misfire}).
 */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoCronStartScheduler extends InMemoryCronStartScheduler {

    static final String STATE = "ec_cron_state";

    final MongoTemplate mongo;
    final MongoMutex mutex;

    public MongoCronStartScheduler(WorkflowDefinitionRepository workflowDefinitionRepository,
                                   CronScheduleRepository cronScheduleRepository,
                                   SchedulePauseRepository schedulePauseRepository,
                                   io.mateu.workflow.application.services.IngressRouter ingressRouter,
                                   MongoTemplate mongo) {
        super(workflowDefinitionRepository, cronScheduleRepository, schedulePauseRepository, ingressRouter);
        this.mongo = mongo;
        this.mutex = new MongoMutex(mongo, "ec_scheduler_lock", 120_000);
    }

    @Override
    public int runOnce() {
        var held = mutex.tryWith("cron", 0, TimeUnit.MILLISECONDS, () -> {
            load();
            try {
                return super.runOnce();
            } finally {
                store();
            }
        });
        return held == null ? 0 : held.value();
    }

    private void load() {
        lastFireTimes.clear();
        lastBusinessKeys.clear();
        requestedAt.clear();
        var asked = mongo.findById("requestedAt", Document.class, STATE);
        if (asked != null) {
            asked.forEach((key, value) -> {
                if (!"_id".equals(key) && value instanceof String instant) {
                    requestedAt.put(decode(key), java.time.Instant.parse(instant));
                }
            });
        }
        var keys = mongo.findById("lastBusinessKeys", Document.class, STATE);
        if (keys != null) {
            keys.forEach((key, value) -> {
                if (!"_id".equals(key) && value instanceof String businessKey) {
                    lastBusinessKeys.put(decode(key), businessKey);
                }
            });
        }
        var state = mongo.findById("lastFireTimes", Document.class, STATE);
        if (state != null) {
            state.forEach((key, value) -> {
                if (!"_id".equals(key) && value instanceof String time) {
                    lastFireTimes.put(decode(key), ZonedDateTime.parse(time));
                }
            });
        }
    }

    private void store() {
        var state = new Document("_id", "lastFireTimes");
        lastFireTimes.forEach((key, time) -> state.put(encode(key), time.toString()));
        mongo.save(state, STATE);
        var keys = new Document("_id", "lastBusinessKeys");
        lastBusinessKeys.forEach((key, businessKey) -> keys.put(encode(key), businessKey));
        mongo.save(keys, STATE);
        var asked = new Document("_id", "requestedAt");
        requestedAt.forEach((businessKey, instant) -> asked.put(encode(businessKey), instant.toString()));
        mongo.save(asked, STATE);
    }

    /** A schedule id as a BSON field name: no dots, no leading dollar. */
    private static String encode(String key) {
        return java.net.URLEncoder.encode(key, java.nio.charset.StandardCharsets.UTF_8).replace(".", "%2E").replace("$", "%24");
    }

    private static String decode(String key) {
        return java.net.URLDecoder.decode(key, java.nio.charset.StandardCharsets.UTF_8);
    }
}
