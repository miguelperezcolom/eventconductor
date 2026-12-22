package io.mateu.workflow.infra.out.mongo;

import com.fasterxml.jackson.core.type.TypeReference;
import io.mateu.workflow.application.out.CronScheduleRepository;
import io.mateu.workflow.domain.aggregates.CronFileSchedule;
import io.mateu.workflow.domain.aggregates.Schedule;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/** Cron schedules by the source that declared them, in MongoDB ({@code ec_cron_schedule}): one document per source. */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoCronScheduleRepository implements CronScheduleRepository {

    static final String COLLECTION = "ec_cron_schedule";
    private static final TypeReference<List<CronFileSchedule>> LIST = new TypeReference<>() {
    };

    final MongoTemplate mongo;
    // The engine's schedules are one document, read and written back: between nodes too, one at a time.
    private final MongoMutex mutex;

    public MongoCronScheduleRepository(MongoTemplate mongo) {
        this.mongo = mongo;
        this.mutex = new MongoMutex(mongo, "ec_scheduler_lock", 60_000);
    }

    @Override
    public List<CronFileSchedule> findAll() {
        return mongo.find(new Query().with(Sort.by("_id")), Document.class, COLLECTION).stream()
                .flatMap(d -> MongoDocuments.fromJson(d.getString(MongoDocuments.JSON), LIST).stream()).toList();
    }

    @Override
    public void replace(String source, List<CronFileSchedule> schedules) {
        if (Schedule.API_SOURCE.equals(source)) {
            throw new IllegalArgumentException("'" + source + "' holds the schedules created through the engine; no import replaces it");
        }
        write(source, schedules);
    }

    @Override
    public void save(CronFileSchedule schedule) {
        var id = schedule.schedule().id();
        changeApiSchedules(api -> {
            api.removeIf(s -> s.schedule().id().equals(id));
            return api.add(schedule);
        });
    }

    private void changeApiSchedules(java.util.function.Predicate<List<CronFileSchedule>> change) {
        mutex.with("schedules:" + Schedule.API_SOURCE, () -> {
            var api = new ArrayList<>(source(Schedule.API_SOURCE));
            if (change.test(api)) {
                write(Schedule.API_SOURCE, api);
            }
            return null;
        });
    }

    @Override
    public void deleteApiSchedules(Collection<String> scheduleIds) {
        changeApiSchedules(api -> api.removeIf(s -> scheduleIds.contains(s.schedule().id())));
    }

    private List<CronFileSchedule> source(String source) {
        var document = mongo.findById(source, Document.class, COLLECTION);
        return document == null ? List.of() : MongoDocuments.fromJson(document.getString(MongoDocuments.JSON), LIST);
    }

    private void write(String source, List<CronFileSchedule> schedules) {
        if (schedules == null || schedules.isEmpty()) {
            mongo.remove(MongoDocuments.byId(source), COLLECTION);
        } else {
            mongo.save(MongoDocuments.of(source, List.copyOf(schedules)), COLLECTION);
        }
    }
}
