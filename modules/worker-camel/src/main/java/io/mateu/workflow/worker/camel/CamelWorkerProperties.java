package io.mateu.workflow.worker.camel;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Apache Camel endpoints served as tasks. Each entry of {@code endpoints} becomes task
 * {@code camel-<name>@1}. The URI is fixed here, in the worker's configuration — never in a definition —
 * so secrets come from Spring placeholders ({@code ${SFTP_PASSWORD}}) and a process can never choose
 * where a message goes. Headers are templates whose {@code ${var}} placeholders take process variables.
 *
 * <pre>
 *   workflow:
 *     camel:
 *       endpoints:
 *         partner-upload:
 *           uri: "sftp://files.partner.com/inbox?username=acme&amp;password=${PARTNER_SFTP_PASSWORD}"
 *           body: invoiceCsv
 *           format: text
 *           headers: { CamelFileName: "invoice-${invoiceId}.csv" }
 *         price-check:
 *           uri: "jms:queue:prices"
 *           exchange: in-out
 *           result: price
 * </pre>
 */
@ConfigurationProperties(prefix = "workflow.camel")
public class CamelWorkerProperties {

    /** False leaves every Camel task out. */
    private boolean enabled = true;

    /** The topic the tasks are served on. */
    private String topic = "camel";

    private Map<String, Endpoint> endpoints = new LinkedHashMap<>();

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getTopic() { return topic; }
    public void setTopic(String topic) { this.topic = topic; }
    public Map<String, Endpoint> getEndpoints() { return endpoints; }
    public void setEndpoints(Map<String, Endpoint> endpoints) { this.endpoints = endpoints; }

    /** Fire and forget, or wait for the reply. */
    public enum Exchange { IN_ONLY, IN_OUT }

    public static class Endpoint {
        /** The Camel endpoint URI. Its component must be on the classpath. */
        private String uri;
        private Exchange exchange = Exchange.IN_ONLY;
        /** The process variable sent as the body; absent → every variable of the task, as a JSON object. */
        private String body;
        /** {@code json} (default), {@code text}, {@code xml} or {@code csv}: how the body is written and the reply read. */
        private CamelPayloads.Format format = CamelPayloads.Format.JSON;
        /** With {@code format: xml}: the document's root element. */
        private String xmlRoot = "message";
        /** Message headers, templates over process variables. */
        private Map<String, String> headers = new LinkedHashMap<>();
        /** For {@code in-out}: the variable the reply body lands in. */
        private String result;
        /** How long a send (and, for {@code in-out}, its reply) may take before the attempt fails, retryable: a retry can repeat a message that was sent late. */
        private Duration timeout = Duration.ofSeconds(30);
        /**
         * At most this many sends per period on this endpoint ({@code 20/s}, {@code 100/m}, {@code 1000/h}),
         * per worker instance. Excess sends wait their turn; one that would wait longer than {@code timeout}
         * fails, retryable.
         */
        private String rate;

        public String getUri() { return uri; }
        public void setUri(String uri) { this.uri = uri; }
        public Exchange getExchange() { return exchange; }
        public void setExchange(Exchange exchange) { this.exchange = exchange; }
        public String getBody() { return body; }
        public void setBody(String body) { this.body = body; }
        public CamelPayloads.Format getFormat() { return format; }
        public void setFormat(CamelPayloads.Format format) { this.format = format; }
        public String getXmlRoot() { return xmlRoot; }
        public void setXmlRoot(String xmlRoot) { this.xmlRoot = xmlRoot; }
        public Map<String, String> getHeaders() { return headers; }
        public void setHeaders(Map<String, String> headers) { this.headers = headers; }
        public String getResult() { return result; }
        public void setResult(String result) { this.result = result; }
        public Duration getTimeout() { return timeout; }
        public void setTimeout(Duration timeout) { this.timeout = timeout; }
        public String getRate() { return rate; }
        public void setRate(String rate) { this.rate = rate; }
    }
}
