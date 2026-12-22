package com.example.series.fakes;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * LOCAL STAND-IN — the hotel's property-management system (PMS), the API deep dive 14 (HTTP_CALL) calls. It wants
 * an API key in {@code X-Api-Key}, the way a real PMS does, and honours {@code Idempotency-Key}.
 *
 * <ul>
 *   <li>{@code POST /fake/pms/stays} — register a stay; answers the stay with the room it assigned (201), 401 without
 *       the right key, 422 for an arrival in the past, 503 while in maintenance</li>
 *   <li>{@code POST /fake/pms/maintenance?calls=N} — the next N registrations answer 503 (the PMS is restarting)</li>
 *   <li>{@code GET /fake/pms/stays} — what the PMS holds, with how many calls each stay took</li>
 * </ul>
 */
@RestController
@RequestMapping("/fake/pms")
public class FakeHotelPms {

    /** The key the series app is configured with (workflow.http.secrets.PMS_API_KEY); a real one comes from a vault. */
    static final String DEMO_KEY = "series-demo-pms-key";

    private final Map<String, Map<String, Object>> byKey = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> callsByKey = new ConcurrentHashMap<>();
    private final AtomicInteger maintenance = new AtomicInteger();
    private final AtomicInteger nextRoom = new AtomicInteger(311);

    @PostMapping("/stays")
    public ResponseEntity<Map<String, Object>> register(
            @RequestHeader(value = "X-Api-Key", required = false) String apiKey,
            @RequestHeader(value = "Idempotency-Key", required = false) String key,
            @RequestBody Map<String, Object> body) {
        var calls = callsByKey.computeIfAbsent(String.valueOf(key), k -> new AtomicInteger()).incrementAndGet();
        if (!DEMO_KEY.equals(apiKey)) {
            return ResponseEntity.status(401).body(Map.of("error", "invalid_api_key"));
        }
        if (maintenance.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            return ResponseEntity.status(503).body(Map.of("error", "maintenance", "retryAfter", "PT1S"));
        }
        var arrival = String.valueOf(body.get("arrival"));
        if (arrival.matches("\\d{4}-\\d{2}-\\d{2}") && LocalDate.parse(arrival).isBefore(LocalDate.now())) {
            return ResponseEntity.status(422).body(Map.of("error", "arrival_in_past", "arrival", arrival));
        }
        if (key != null && byKey.containsKey(key)) {
            return ResponseEntity.ok(byKey.get(key));                 // a repeat: the same stay
        }
        var number = nextRoom.getAndIncrement();
        var stay = new LinkedHashMap<String, Object>();
        stay.put("id", "PMS-" + (4100 + number));
        stay.put("guest", body.get("guest"));
        stay.put("arrival", arrival);
        stay.put("nights", body.get("nights"));
        stay.put("room", new LinkedHashMap<>(Map.of("number", String.valueOf(number), "floor", number / 100)));
        stay.put("calls", calls);
        if (key != null) {
            byKey.put(key, stay);
        }
        return ResponseEntity.status(201).body(stay);
    }

    @PostMapping("/maintenance")
    public Map<String, Object> maintenance(@RequestParam(defaultValue = "1") int calls) {
        maintenance.set(calls);
        return Map.of("maintenance", calls);
    }

    @GetMapping("/stays")
    public Collection<Map<String, Object>> stays() {
        return byKey.values();
    }
}
