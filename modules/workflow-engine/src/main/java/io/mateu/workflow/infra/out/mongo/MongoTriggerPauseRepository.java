package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.application.out.TriggerPauseRepository;
import io.mateu.workflow.domain.aggregates.TriggerPause;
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

/** Paused event triggers, in MongoDB ({@code ec_trigger_pause}); pausing twice keeps the first pause. */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoTriggerPauseRepository implements TriggerPauseRepository {

    static final String COLLECTION = "ec_trigger_pause";

    final MongoTemplate mongo;

    public MongoTriggerPauseRepository(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @Override
    public Map<String, TriggerPause> findAll() {
        var result = new LinkedHashMap<String, TriggerPause>();
        mongo.findAll(Document.class, COLLECTION).forEach(d -> {
            var pause = MongoDocuments.read(d, TriggerPause.class);
            result.put(pause.triggerKey(), pause);
        });
        return result;
    }

    @Override
    public void save(TriggerPause pause) {
        try {
            mongo.insert(MongoDocuments.of(pause.triggerKey(), pause), COLLECTION);
        } catch (org.springframework.dao.DuplicateKeyException alreadyPaused) {
            // putIfAbsent
        }
    }

    @Override
    public void delete(String triggerKey) {
        mongo.remove(MongoDocuments.byId(triggerKey), COLLECTION);
    }
}
