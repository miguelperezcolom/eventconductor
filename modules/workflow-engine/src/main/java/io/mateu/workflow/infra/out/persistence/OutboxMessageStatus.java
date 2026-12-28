package io.mateu.workflow.infra.out.persistence;

public enum OutboxMessageStatus {
    Pending, Sent, Error,
    /**
     * Written already claimed by the pod driving its process inline (the synchronous fast path):
     * no relay ever sees it — the relays only claim {@code Pending}. It becomes {@code Sent} when
     * that pod has handled it, or {@code Pending} again when the pod stops driving (the rest goes
     * back to the normal path) or its claim lease expires (the pod died).
     */
    InlineClaimed,
    /**
     * An event a Kafka consumer could not handle because an encryption key is missing, or one behind it of the same
     * process. No relay sees it: it is handled where it is once the key is back
     * ({@link io.mateu.workflow.infra.out.async.EventsWaitingForTheirKey}).
     */
    WaitingForKey
}
