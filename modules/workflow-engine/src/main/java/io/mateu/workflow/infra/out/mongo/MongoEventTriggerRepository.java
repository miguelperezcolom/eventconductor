package io.mateu.workflow.infra.out.mongo;

import com.fasterxml.jackson.core.type.TypeReference;
import io.mateu.workflow.application.out.EventTriggerRepository;
import io.mateu.workflow.domain.aggregates.EventFileTrigger;
import org.bson.Document;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/** Event triggers by the source that declared them, in MongoDB ({@code ec_event_trigger}): one document per source. */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "mongo")
public class MongoEventTriggerRepository implements EventTriggerRepository {

    static final String COLLECTION = "ec_event_trigger";
    private static final TypeReference<List<EventFileTrigger>> LIST = new TypeReference<>() {
    };

    final MongoTemplate mongo;

    public MongoEventTriggerRepository(MongoTemplate mongo) {
        this.mongo = mongo;
    }

    @Override
    public synchronized List<EventFileTrigger> findAll() {
        return mongo.find(new Query().with(Sort.by("_id")), Document.class, COLLECTION).stream()
                .flatMap(d -> MongoDocuments.fromJson(d.getString(MongoDocuments.JSON), LIST).stream()).toList();
    }

    @Override
    public synchronized void replace(String source, List<EventFileTrigger> triggers) {
        if (EventFileTrigger.API_SOURCE.equals(source)) {
            throw new IllegalArgumentException("'" + source + "' holds the triggers created through the engine; no import replaces it");
        }
        write(source, triggers);
    }

    @Override
    public synchronized void save(EventFileTrigger trigger) {
        var key = trigger.key();
        var api = new ArrayList<>(source(EventFileTrigger.API_SOURCE));
        api.removeIf(t -> key.equals(t.key()));
        api.add(new EventFileTrigger(EventFileTrigger.API_SOURCE, 0, trigger.workflowId(), trigger.trigger()));
        write(EventFileTrigger.API_SOURCE, api);
    }

    @Override
    public synchronized void deleteApiTriggers(Collection<String> keys) {
        var api = new ArrayList<>(source(EventFileTrigger.API_SOURCE));
        if (api.removeIf(t -> keys.contains(t.key()))) {
            write(EventFileTrigger.API_SOURCE, api);
        }
    }

    private List<EventFileTrigger> source(String source) {
        var document = mongo.findById(source, Document.class, COLLECTION);
        return document == null ? List.of() : MongoDocuments.fromJson(document.getString(MongoDocuments.JSON), LIST);
    }

    private void write(String source, List<EventFileTrigger> triggers) {
        if (triggers == null || triggers.isEmpty()) {
            mongo.remove(MongoDocuments.byId(source), COLLECTION);
        } else {
            mongo.save(MongoDocuments.of(source, List.copyOf(triggers)), COLLECTION);
        }
    }
}
