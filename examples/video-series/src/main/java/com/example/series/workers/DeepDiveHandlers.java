package com.example.series.workers;

import com.example.series.fakes.FakePaymentProvider;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The workers of season 2, "EventConductor deep dives". Deterministic, so a recorded run looks the same every time.
 * <ul>
 *   <li>{@code take-deposit} (inputs and outputs): {@code charge} hands everything it received to the payment
 *       provider and returns more than the process needs — an id, a status and the provider's trace.</li>
 *   <li>{@code room-key} (ACTION): the key encoder is busy for the first two tries of a run — a passing failure,
 *       retried — and works on the third.</li>
 *   <li>{@code late-checkout} (CHOICE): one worker per way out, each answering the guest.</li>
 * </ul>
 */
@Configuration
public class DeepDiveHandlers {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(DeepDiveHandlers.class);

    public record Charge(String id, String status, String providerTrace) {}
    public record Key(String keyId) {}
    public record Sent(String sentTo) {}
    public record Answer(String answer) {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <O> TaskRegistration<Map<String, Object>, O> task(String id, Class<O> out,
                                                                    TaskHandler<Map<String, Object>, O> handler) {
        return new TaskRegistration<>(id, 1, "hotel", (Class) Map.class, out, handler);
    }

    @Bean
    TaskRegistration<Map<String, Object>, Charge> charge(FakePaymentProvider provider) {
        return task("charge", Charge.class, (input, context) -> {
            String id = provider.charge(input);
            return new Charge(id, "CAPTURED", "auth=0042;3ds=frictionless;acquirer=demo");
        });
    }

    /** Tries per business key: the encoder is busy for the first two of each run. */
    private final Map<String, AtomicInteger> encodeTries = new ConcurrentHashMap<>();

    @Bean
    TaskRegistration<Map<String, Object>, Key> encodeKey() {
        return task("encode-key", Key.class, (input, context) -> {
            String room = String.valueOf(input.get("room"));
            int attempt = encodeTries.computeIfAbsent(room, r -> new AtomicInteger()).incrementAndGet();
            if (attempt <= 2) {
                log.info("Key encoder busy for room {} (try {})", room, attempt);
                throw new IllegalStateException("The key encoder is busy — try again");
            }
            return new Key("KEY-" + room);
        });
    }

    @Bean
    TaskRegistration<Map<String, Object>, Sent> sendKey() {
        return task("send-key", Sent.class, (input, context) -> new Sent(String.valueOf(input.get("guest"))));
    }

    @Bean
    TaskRegistration<Map<String, Object>, Answer> freeLateCheckout() {
        return task("free-late-checkout", Answer.class, (input, context) -> new Answer("Late checkout until 4 pm, on us"));
    }

    @Bean
    TaskRegistration<Map<String, Object>, Answer> paidLateCheckout() {
        return task("paid-late-checkout", Answer.class, (input, context) -> new Answer("Late checkout for 30 euros"));
    }

    @Bean
    TaskRegistration<Map<String, Object>, Answer> suggestLuggage() {
        return task("suggest-luggage", Answer.class, (input, context) -> new Answer("We keep your luggage until you leave"));
    }
}
