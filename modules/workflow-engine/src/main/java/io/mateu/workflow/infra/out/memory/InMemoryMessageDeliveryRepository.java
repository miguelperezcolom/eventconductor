package io.mateu.workflow.infra.out.memory;

import io.mateu.workflow.application.out.ConcurrentProcessAccessException;
import io.mateu.workflow.application.out.MessageDeliveryRepository;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Message deliveries for memory persistence: one JVM, a map is the whole store. */
@Service
@ConditionalOnProperty(name = "workflow.persistence", havingValue = "memory", matchIfMissing = true)
public class InMemoryMessageDeliveryRepository implements MessageDeliveryRepository {

    private record Taken(List<String> by, Instant at) {
    }

    private final Map<String, Taken> deliveries = new ConcurrentHashMap<>();

    @Override
    public Optional<List<String>> takenBy(String deliveryKey) {
        return Optional.ofNullable(deliveries.get(deliveryKey)).map(Taken::by);
    }

    @Override
    public void take(String deliveryKey, List<String> stepExecutionIds, Instant now) {
        if (deliveries.putIfAbsent(deliveryKey, new Taken(List.copyOf(stepExecutionIds), now)) != null) {
            throw new ConcurrentProcessAccessException("of " + stepExecutionIds, null);
        }
    }

    @Override
    public void forget(String deliveryKey) {
        deliveries.remove(deliveryKey);
    }

    @Override
    public int purgeTakenBefore(Instant cutoff) {
        int before = deliveries.size();
        deliveries.values().removeIf(taken -> taken.at().isBefore(cutoff));
        return before - deliveries.size();
    }
}
