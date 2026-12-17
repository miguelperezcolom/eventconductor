package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.SchedulePauseRepository;
import io.mateu.workflow.domain.aggregates.SchedulePause;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/** Paused cron schedules, in MongoDB ({@code ec_schedule_pause}); pausing twice keeps the first pause. */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoSchedulePauseRepository implements SchedulePauseRepository {

    static final String COLLECTION = "ec_schedule_pause";

    final MongoTemplate mongo;

    public MongoSchedulePauseRepository(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @Override
    public Map<String, SchedulePause> findAll() {
        var result = new LinkedHashMap<String, SchedulePause>();
        mongo.findAll(Document.class, COLLECTION).forEach(d -> {
            var pause = MongoDocuments.read(d, SchedulePause.class);
            result.put(pause.scheduleId(), pause);
        });
        return result;
    }

    @Override
    public void save(SchedulePause pause) {
        try {
            mongo.insert(MongoDocuments.of(pause.scheduleId(), pause), COLLECTION);
        } catch (org.springframework.dao.DuplicateKeyException alreadyPaused) {
            // putIfAbsent
        }
    }

    @Override
    public void deleteAll(Collection<String> scheduleIds) {
        mongo.remove(Query.query(Criteria.where("_id").in(scheduleIds)), COLLECTION);
    }
}
