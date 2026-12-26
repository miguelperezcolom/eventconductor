package io.mateu.workflow.infra.out.memory;

import io.mateu.workflow.application.out.BufferedMessageRepository;
import io.mateu.workflow.domain.aggregates.BufferedMessage;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/** Buffered messages for memory persistence: one JVM, a map is the whole store. */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "memory", matchIfMissing = true)
public class InMemoryBufferedMessageRepository implements BufferedMessageRepository {

    private final Map<String, BufferedMessage> messages = new ConcurrentHashMap<>();

    @Override
    public void save(BufferedMessage message) {
        messages.put(message.id(), message);
    }

    @Override
    public Optional<BufferedMessage> take(String subscriptionKey, Instant receivedAfter, Instant now,
                                          Predicate<BufferedMessage> mayTake) {
        while (true) {
            var newest = messages.values().stream()
                    .filter(m -> m.subscriptionKey().equals(subscriptionKey))
                    .filter(m -> !m.receivedAt().isBefore(receivedAfter) && m.expiresAt().isAfter(now))
                    .sorted(Comparator.comparing(BufferedMessage::receivedAt).reversed())
                    .filter(mayTake)
                    .findFirst();
            if (newest.isEmpty()) {
                return Optional.empty();
            }
            // remove(key, value) is the claim: a concurrent taker of the same one loses and looks again.
            if (messages.remove(newest.get().id(), newest.get())) {
                return newest;
            }
        }
    }

    @Override
    public List<BufferedMessage> recent(int limit, String messageName) {
        return messages.values().stream()
                .filter(m -> messageName == null || messageName.equals(m.messageName()))
                .sorted(Comparator.comparing(BufferedMessage::receivedAt).reversed())
                .limit(Math.max(0, limit))
                .toList();
    }

    @Override
    public int purgeExpired(Instant now) {
        int before = messages.size();
        messages.values().removeIf(m -> !m.expiresAt().isAfter(now));
        return before - messages.size();
    }
}
