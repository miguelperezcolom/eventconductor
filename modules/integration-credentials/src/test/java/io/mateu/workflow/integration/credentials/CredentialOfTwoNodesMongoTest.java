package io.mateu.workflow.integration.credentials;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

/** The same tests, on MongoDB. Skipped without Docker. */
class CredentialOfTwoNodesMongoTest extends CredentialOfTwoNodesTest {

    @Override
    java.util.function.Supplier<Stores> newDatabase() {
        var mongo = MongoCredentialStoresTest.freshDatabase();
        return () -> new Stores(new MongoCredentialRepository(mongo), new MongoOAuth2Repository(mongo));
    }

    /** Recording that a credential was used writes its document, which has the secrets in it. */
    @Test
    void recordingAUseDoesNotBringOldSecretsBack() throws Exception {
        var stores = newDatabase().get().credentials();
        var now = Instant.parse("2026-12-17T10:00:00Z");
        var credential = new Credential("k", CredentialType.BEARER, null, java.util.List.of("a.com"), java.util.Map.of(),
                CredentialStatus.ACTIVE, null, now, "ana", now, "ana", null);
        stores.insert(new CredentialRepository.Stored(credential, new SealedSecrets("m", "w", "0")));
        var done = new AtomicBoolean();
        var pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < 2; i++) {
                pool.submit(() -> {
                    while (!done.get()) {
                        stores.touch("k", Instant.now());
                    }
                });
            }
            for (int i = 1; i <= 300; i++) {
                stores.update(new CredentialRepository.Stored(credential, new SealedSecrets("m", "w", "" + i)));
                TimeUnit.MILLISECONDS.sleep(1);
                assertThat(stores.find("k").orElseThrow().secrets().ciphertext()).isEqualTo("" + i);
            }
        } finally {
            done.set(true);
            pool.shutdown();
        }
    }
}
