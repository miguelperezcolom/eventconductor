package io.mateu.workflow.infra.out.mongo;

import io.mateu.workflow.domain.aggregates.BufferedMessage;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.time.Instant;
import java.util.Date;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** A kept message set aside by a node that then died: what each step finds, by how far that node got. */
class MongoBufferedMessageRepositoryTest {

    final Instant now = Instant.now();
    MongoTemplate mongo;
    MongoBufferedMessageRepository messages;

    @BeforeEach
    void aMessageTheFirstStepClaimed() {
        mongo = new MongoTemplate(MongoTestDatabase.fresh().getMongoDatabaseFactory());
        messages = new MongoBufferedMessageRepository(mongo);
        messages.save(new BufferedMessage("m1", "key", "paid", "k", "{}", now, now.plusSeconds(600)));
        assertThat(messages.claim(found("first").orElseThrow(), "first")).isTrue();
    }

    private Optional<BufferedMessage> found(String taker) {
        return messages.find(taker, "key", now.minusSeconds(60), now, m -> true);
    }

    private void theClaimRunsOut() {
        mongo.getCollection(MongoBufferedMessageRepository.COLLECTION).updateOne(new Document("_id", "m1"),
                new Document("$set", new Document(MongoBufferedMessageRepository.CLAIMED_UNTIL, new Date(0))));
    }

    @Test
    void theSameStepHasItBackAtOnce() {
        assertThat(found("first")).isPresent();
        assertThat(messages.claim(found("first").orElseThrow(), "first")).isTrue();
    }

    @Test
    void anotherStepHasItOnceTheClaimRunsOut() {
        assertThat(found("second")).isEmpty();
        theClaimRunsOut();
        assertThat(messages.claim(found("second").orElseThrow(), "second")).isTrue();
        assertThat(found("first")).as("lost to the second").isEmpty();
    }

    @Test
    void nobodyHasOneThatCompletedItsStep() {
        mongo.insert(new Document("_id", "first").append(MongoDocuments.JSON, "{\"takenMessageId\":\"m1\"}"),
                MongoStepExecutionRepository.COLLECTION);
        theClaimRunsOut();
        assertThat(found("second")).isEmpty();
        assertThat(mongo.getCollection(MongoBufferedMessageRepository.COLLECTION).countDocuments()).isZero();
    }

    @Test
    void aVersionThatDoesNotKnowOfClaimsDoesNotSeeIt() {
        assertThat(mongo.getCollection(MongoBufferedMessageRepository.COLLECTION)
                .countDocuments(new Document("subscriptionKey", "key"))).isZero();
        messages.release(found("first").orElseThrow());
        assertThat(mongo.getCollection(MongoBufferedMessageRepository.COLLECTION)
                .countDocuments(new Document("subscriptionKey", "key"))).isEqualTo(1);
    }
}
