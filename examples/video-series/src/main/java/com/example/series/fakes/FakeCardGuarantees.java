package com.example.series.fakes;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * LOCAL STAND-IN — the payment provider that guarantees a booking with the guest's card (deep dive 7, incidents),
 * with an outage switch, so the series has a night of failed guarantees to operate and a way to end it.
 *
 * <ul>
 *   <li>{@code POST /fake/card-guarantees/outage?on=true|false} — start or end the outage</li>
 *   <li>{@code GET /fake/card-guarantees/outage} — is it down?</li>
 * </ul>
 * A card ending in 0002 is declined by its issuer, outage or not: a failure retrying cannot fix.
 */
@RestController
@RequestMapping("/fake/card-guarantees")
public class FakeCardGuarantees {

    /** What the provider answered. */
    public enum Answer { GUARANTEED, UNAVAILABLE, DECLINED }

    private final AtomicBoolean outage = new AtomicBoolean(false);
    private final AtomicInteger issued = new AtomicInteger();

    /** Asks for a guarantee on {@code card}. */
    public Answer guarantee(String card) {
        if (card != null && card.endsWith("0002")) {
            return Answer.DECLINED;
        }
        return outage.get() ? Answer.UNAVAILABLE : Answer.GUARANTEED;
    }

    /** A fresh guarantee reference. */
    public String reference() {
        return "GUA-" + (1000 + issued.incrementAndGet());
    }

    @PostMapping("/outage")
    public Map<String, Object> outage(@RequestParam boolean on) {
        outage.set(on);
        return Map.of("outage", on);
    }

    @GetMapping("/outage")
    public Map<String, Object> outage() {
        return Map.of("outage", outage.get());
    }
}
