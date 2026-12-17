package io.mateu.workflow.infra.out.mongo;

import org.bson.Document;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MongoIdentityMapTest {

    private final MongoIdentityMap<Object> map = new MongoIdentityMap<>();

    private static Document stored(Document saved) {
        return new Document("_id", saved.getString("_id")).append(MongoIdentityMap.REV, saved.getString(MongoIdentityMap.REV));
    }

    @Test
    void anUnchangedDocumentGivesBackTheSavedInstance() {
        var instance = new Object();
        var doc = new Document("_id", "p1");
        map.saving("p1", instance, doc);
        assertThat(map.read(stored(doc), d -> new Object())).isSameAs(instance);
    }

    @Test
    void aReadThatOvertakesASaveStillOnItsWayGetsTheNewerInstanceAndKeepsIt() {
        var first = new Object();
        var firstDoc = new Document("_id", "p1");
        map.saving("p1", first, firstDoc);
        var second = new Object();
        var secondDoc = new Document("_id", "p1");
        map.saving("p1", second, secondDoc);

        // The database still answers with the first save's document.
        assertThat(map.read(stored(firstDoc), d -> new Object())).isSameAs(second);
        // ...and once the second lands, the same instance again.
        assertThat(map.read(stored(secondDoc), d -> new Object())).isSameAs(second);
    }

    @Test
    void aDocumentAnotherNodeWroteIsReadAfresh() {
        var instance = new Object();
        map.saving("p1", instance, new Document("_id", "p1"));
        var elsewhere = new Object();
        var otherDoc = new Document("_id", "p1").append(MongoIdentityMap.REV, "other-node");
        assertThat(map.read(otherDoc, d -> elsewhere)).isSameAs(elsewhere);
        assertThat(map.read(otherDoc, d -> new Object())).isSameAs(elsewhere);
    }
}
