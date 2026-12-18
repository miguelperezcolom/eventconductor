package com.example.series.fakes;

import com.example.series.workers.checkout.CardGateway;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * LOCAL STAND-IN — the card gateway the checkout worker charges (deep dive 8, Workers I). Deterministic, and unlucky
 * on purpose: the answer to every NEW charge is lost on the way back (the money moved, the worker never heard), so
 * the worker's retry has to find it by its idempotency key. A card ending in 0002 is declined.
 * {@code GET /fake/card-gateway/charges} lists the charges and how many requests each one took.
 */
@RestController
@RequestMapping("/fake/card-gateway")
public class FakeCardGateway implements CardGateway {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(FakeCardGateway.class);

    private record Charge(String chargeId, String card, String amount, String key, int requests) {}

    private final Map<String, Charge> byKey = new LinkedHashMap<>();

    @Override
    public synchronized Reply charge(String idempotencyKey, String card, String amount) {
        if (card != null && card.endsWith("0002")) {
            return new Reply(null, "Card declined by the bank (do not honour)");
        }
        var first = byKey.get(idempotencyKey);
        if (first != null) {
            byKey.put(idempotencyKey, new Charge(first.chargeId(), card, amount, idempotencyKey, first.requests() + 1));
            log.info("Charge {} already made for this key: answering with it", first.chargeId());
            return new Reply(first.chargeId(), null);
        }
        var charge = new Charge("CH-" + (1001 + byKey.size()), card, amount, idempotencyKey, 1);
        byKey.put(idempotencyKey, charge);
        log.info("Charged {} to {} as {}; the answer is lost on the way back", amount, card, charge.chargeId());
        throw new IllegalStateException("The card gateway did not answer in time");
    }

    @GetMapping("/charges")
    public synchronized List<Map<String, Object>> charges() {
        var list = new ArrayList<Map<String, Object>>();
        for (var c : byKey.values()) {
            var row = new LinkedHashMap<String, Object>();
            row.put("chargeId", c.chargeId());
            row.put("card", c.card());
            row.put("amount", c.amount());
            row.put("key", c.key().length() > 8 ? c.key().substring(0, 8) + "…" : c.key());
            row.put("requests", c.requests());
            list.add(row);
        }
        return list;
    }
}
