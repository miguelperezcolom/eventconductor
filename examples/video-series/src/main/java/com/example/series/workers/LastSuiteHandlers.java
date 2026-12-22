package com.example.series.workers;

import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Season 2, deep dive 20 (LOCK and UNLOCK): the workers of {@code last-suite}. The hotel's inventory is a count per room
 * type that is read in one step and written in another — exactly what needs a lock around it. One suite is left, and
 * four of anything else.
 */
@Configuration
public class LastSuiteHandlers {

    public record Left(int left) {}
    public record Taken(String bookedRoom) {}
    public record Voucher(String voucher) {}
    public record Offer(String offer) {}

    private final Map<String, Integer> left = new ConcurrentHashMap<>();

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <O> TaskRegistration<Map<String, Object>, O> task(String id, Class<O> out,
                                                                    TaskHandler<Map<String, Object>, O> handler) {
        return new TaskRegistration<>(id, 1, "hotel", (Class) Map.class, out, handler);
    }

    private int left(String roomType) {
        return left.computeIfAbsent(roomType, type -> type.startsWith("suite") ? 1 : 4);
    }

    @Bean
    TaskRegistration<Map<String, Object>, Left> countRooms() {
        return task("count-rooms", Left.class, (input, context) -> new Left(left(String.valueOf(input.get("roomType")))));
    }

    @Bean
    TaskRegistration<Map<String, Object>, Taken> takeRoom() {
        return task("take-room", Taken.class, (input, context) -> {
            String type = String.valueOf(input.get("roomType"));
            int read = Integer.parseInt(String.valueOf(input.get("left")));   // what count-rooms read, not a fresh read
            left.put(type, read - 1);
            return new Taken(type + "-" + read);
        });
    }

    @Bean
    TaskRegistration<Map<String, Object>, Voucher> sendVoucher() {
        return task("send-voucher", Voucher.class,
                (input, context) -> new Voucher(input.get("guest") + ": " + input.get("bookedRoom")));
    }

    @Bean
    TaskRegistration<Map<String, Object>, Offer> offerAnother() {
        return task("offer-another", Offer.class,
                (input, context) -> new Offer(input.get("guest") + ": a family room for the same price?"));
    }
}
