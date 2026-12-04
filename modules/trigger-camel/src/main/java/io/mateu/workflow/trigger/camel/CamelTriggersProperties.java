package io.mateu.workflow.trigger.camel;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Camel consumers as starting sources: each trigger is a route {@code from(uri)} whose messages become
 * domain events for the engine.
 *
 * <pre>
 *   workflow:
 *     camel:
 *       triggers:
 *         partner-orders:
 *           from: "jms:queue:orders?transacted=true"
 *           destination: orders
 *           type: partner.order.received
 * </pre>
 *
 * A definition starts (or is fed) by an ordinary trigger on that destination and type; the message is
 * {@code data.body} (parsed when it is JSON) and its headers {@code data.headers}:
 *
 * <pre>
 *   triggers:
 *     - id: partner-order
 *       destination: orders
 *       type: partner.order.received
 *       businessKey: "order-${data.body.orderId}"
 *       variables: { orderId: "${data.body.orderId}" }
 * </pre>
 */
@ConfigurationProperties(prefix = "workflow.camel")
public class CamelTriggersProperties {

    private Map<String, Trigger> triggers = new LinkedHashMap<>();

    public Map<String, Trigger> getTriggers() { return triggers; }
    public void setTriggers(Map<String, Trigger> triggers) { this.triggers = triggers; }

    /** How the message body becomes the event's {@code data.body}. */
    public enum Format {
        /** Parsed when it is a JSON object or array; as text otherwise. */
        JSON,
        /** Always as text. */
        TEXT
    }

    public static class Trigger {
        /** The Camel consumer URI. Its component must be on the classpath. */
        private String from;
        /** The destination the definitions' triggers listen on. */
        private String destination;
        /** The event type. */
        private String type = CamelTriggerRoutes.DEFAULT_TYPE;
        /**
         * The header whose value is the event id — exactly-once per id comes from the engine's receipts.
         * Absent: Camel's message id (a JMS message id, …); for the file components (file, ftp, sftp)
         * {@code <name>:<length>:<modified millis>}, since their message id changes on every poll.
         */
        private String idHeader;
        /** Optional header whose value is the event's key. */
        private String keyHeader;
        private Format format = Format.JSON;

        public String getFrom() { return from; }
        public void setFrom(String from) { this.from = from; }
        public String getDestination() { return destination; }
        public void setDestination(String destination) { this.destination = destination; }
        public String getType() { return type; }
        public void setType(String type) { this.type = type; }
        public String getIdHeader() { return idHeader; }
        public void setIdHeader(String idHeader) { this.idHeader = idHeader; }
        public String getKeyHeader() { return keyHeader; }
        public void setKeyHeader(String keyHeader) { this.keyHeader = keyHeader; }
        public Format getFormat() { return format; }
        public void setFormat(Format format) { this.format = format; }
    }
}
