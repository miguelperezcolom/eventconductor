package io.mateu.workflow.infra.out.mongo;

import com.mongodb.WriteConcern;
import com.mongodb.client.MongoClients;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The engine acknowledges a start once it is written, so the write must survive the database crashing right after:
 * w:1 without the journal did not (the pre-2.53 chaos campaign lost an acknowledged process when MongoDB was killed).
 * No database needed: the write concern is settled before the first write.
 */
class MongoWriteConcernTest {

    private static final Document REPLICA_SET = new Document("setName", "rs0");
    private static final Document SHARDED = new Document("msg", "isdbgrid");
    private static final Document STANDALONE = new Document("isWritablePrimary", true);

    @Test
    void aReplicaSetOrAShardedClusterIsWrittenToWithAJournaledMajority() {
        assertWrittenWith(REPLICA_SET, WriteConcern.MAJORITY.withJournal(true));
        assertWrittenWith(SHARDED, WriteConcern.MAJORITY.withJournal(true));
    }

    /** Asked for a majority, a standalone server answers before its journal is written, and loses the write if killed. */
    @Test
    void aStandaloneServerIsAskedForItsOwnJournalAndNotForAMajority() {
        assertWrittenWith(STANDALONE, WriteConcern.W1.withJournal(true));
    }

    private static void assertWrittenWith(Document hello, WriteConcern expected) {
        try (var client = MongoClients.create("mongodb://localhost:1/workflow")) {
            var mongo = new MongoTemplate(client, "workflow");

            MongoPersistenceConfiguration.durable(mongo, () -> hello);

            assertThat(templateWriteConcern(mongo)).isEqualTo(expected);
            // the stores that write through a collection directly (the HTTP task queue, the mutexes...) too
            assertThat(mongo.getCollection("probe").getWriteConcern()).isEqualTo(expected);
        }
    }

    @Test
    void aWriteConcernTheConnectionStringSetsIsKept() {
        try (var client = MongoClients.create("mongodb://localhost:1/workflow?w=1&journal=false")) {
            var mongo = new MongoTemplate(client, "workflow");

            MongoPersistenceConfiguration.durable(mongo, () -> STANDALONE);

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
