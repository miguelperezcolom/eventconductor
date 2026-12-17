package com.example.series.fakes;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * LOCAL STAND-IN — the payment provider the deposit worker charges (deep dive 1, step inputs and outputs).
 * It keeps the last request it was sent, exactly as the worker received it, so the video can show what
 * crossed: {@code GET /fake/payments/last}.
 */
@RestController
@RequestMapping("/fake/payments")
public class FakePaymentProvider {

    private final AtomicReference<Map<String, Object>> last = new AtomicReference<>(Map.of());

    /** Called by the worker with everything it received from the engine. */
    public String charge(Map<String, Object> received) {
        last.set(new TreeMap<>(received));
        return "PAY-" + Integer.toHexString(received.hashCode() & 0xfffff).toUpperCase();
    }

    @GetMapping("/last")
    public Map<String, Object> last() {
        return last.get();
    }
}
