package io.mateu.workflow.infra.out.mongo;

import com.mongodb.WriteConcern;
import com.mongodb.client.MongoClients;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The engine acknowledges a start once it is written, so the write must survive the database crashing right after:
 * w:1 without the journal did not (the pre-2.53 chaos campaign lost an acknowledged process when MongoDB was killed).
 * No database needed: the write concern is settled before the first write.
 */
class MongoWriteConcernTest {

    @Test
    void withoutAWriteConcernInTheConnectionStringTheEnginesWritesAreMajorityAndJournaled() {
        try (var client = MongoClients.create("mongodb://localhost:1/workflow")) {
            var mongo = new MongoTemplate(client, "workflow");

            MongoPersistenceConfiguration.durable(mongo);

            var durable = WriteConcern.MAJORITY.withJournal(true);
            assertThat(templateWriteConcern(mongo)).isEqualTo(durable);
            // the stores that write through a collection directly (the HTTP task queue, the mutexes...) too
            assertThat(mongo.getCollection("probe").getWriteConcern()).isEqualTo(durable);
        }
    }

    @Test
    void aWriteConcernTheConnectionStringSetsIsKept() {
        try (var client = MongoClients.create("mongodb://localhost:1/workflow?w=1&journal=false")) {
            var mongo = new MongoTemplate(client, "workflow");

            MongoPersistenceConfiguration.durable(mongo);

            assertThat(templateWriteConcern(mongo)).isNull();
            assertThat(mongo.getCollection("probe").getWriteConcern()).isEqualTo(WriteConcern.W1.withJournal(false));
        }
    }

    /** MongoTemplate keeps its own write concern (applied to every write it makes) in a private field. */
    private static WriteConcern templateWriteConcern(MongoTemplate mongo) {
        try {
            var field = MongoTemplate.class.getDeclaredField("writeConcern");
            field.setAccessible(true);
            return (WriteConcern) field.get(mongo);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
