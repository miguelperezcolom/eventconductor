package com.example.series.workers.checkout;

/**
 * The card gateway, as the checkout worker sees it: a charge keyed by an idempotency key. The same key twice is
 * the same charge — the gateway answers with the first one instead of moving the money again.
 */
public interface CardGateway {

    /** Charges {@code amount} to {@code card}. Throws when the gateway does not answer (the charge may have happened). */
    Reply charge(String idempotencyKey, String card, String amount);

    /** A charge id, or why the bank declined the card. */
    record Reply(String chargeId, String declinedBecause) {

        public boolean declined() {
            return declinedBecause != null;
        }
    }
}
