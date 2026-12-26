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
    /** Message id to the step execution that is taking it. */
    private final Map<String, String> claims = new ConcurrentHashMap<>();

    @Override
    public void save(BufferedMessage message) {
        messages.put(message.id(), message);
    }

    @Override
    public Optional<BufferedMessage> find(String takerId, String subscriptionKey, Instant receivedAfter, Instant now,
                                          Predicate<BufferedMessage> mayTake) {
        return messages.values().stream()
                .filter(m -> m.subscriptionKey().equals(subscriptionKey))
                .filter(m -> !m.receivedAt().isBefore(receivedAfter) && m.expiresAt().isAfter(now))
                .filter(m -> claims.getOrDefault(m.id(), takerId).equals(takerId))
                .sorted(Comparator.comparing(BufferedMessage::receivedAt).reversed())
                .filter(mayTake)
                .findFirst();
    }

    @Override
    public boolean claim(BufferedMessage message, String takerId) {
        var claimed = claims.putIfAbsent(message.id(), takerId);
        if (claimed != null && !claimed.equals(takerId)) {
            return false;
        }
        if (!messages.containsKey(message.id())) {
            claims.remove(message.id()); // used between the find and here
            return false;
        }
        return true;
    }

    @Override
    public void used(BufferedMessage message) {
        messages.remove(message.id());
        claims.remove(message.id());
    }

    @Override
    public void release(BufferedMessage message) {
        claims.remove(message.id());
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
