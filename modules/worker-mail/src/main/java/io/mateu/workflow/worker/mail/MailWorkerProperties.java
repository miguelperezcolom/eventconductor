package io.mateu.workflow.worker.mail;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Email templates served as tasks. Each entry of {@code templates} becomes task {@code mail-<name>@1};
 * the SMTP server is Spring Boot's ({@code spring.mail.host}, …). Every text is a template whose
 * {@code ${var}} placeholders take process variables — in an HTML body the values are escaped.
 *
 * <pre>
 *   workflow:
 *     mail:
 *       from: automations@acme.com
 *       allowed-domains: [acme.com]
 *       templates:
 *         segment-ready:
 *           to: "marketing@acme.com"
 *           subject: "Segment ready: ${vipCount} customers"
 *           body: "The segment for ${country} has ${vipCount} customers. File attached."
 *           attach: { location: exports, fileVariable: fileName }
 * </pre>
 */
@ConfigurationProperties(prefix = "workflow.mail")
public class MailWorkerProperties {

    /** False leaves every mail task out. */
    private boolean enabled = true;

    /** The topic the tasks are served on. */
    private String topic = "mail";

    /** The default sender. */
    private String from;

    /**
     * When not empty, every recipient must be in one of these domains — a recipient taken from a process
     * variable can then never be an outsider. A recipient outside them fails the step, non-retryable.
     */
    private List<String> allowedDomains = new ArrayList<>();

    /** At most this many recipients (to + cc + bcc) per message. */
    private int maxRecipients = 50;

    private Map<String, Template> templates = new LinkedHashMap<>();

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getTopic() { return topic; }
    public void setTopic(String topic) { this.topic = topic; }
    public String getFrom() { return from; }
    public void setFrom(String from) { this.from = from; }
    public List<String> getAllowedDomains() { return allowedDomains; }
    public void setAllowedDomains(List<String> allowedDomains) { this.allowedDomains = allowedDomains; }
    public int getMaxRecipients() { return maxRecipients; }
    public void setMaxRecipients(int maxRecipients) { this.maxRecipients = maxRecipients; }
    public Map<String, Template> getTemplates() { return templates; }
    public void setTemplates(Map<String, Template> templates) { this.templates = templates; }

    public static class Template {
        /** Overrides the default sender. */
        private String from;
        /** Comma-separated addresses, templates allowed ({@code ${customerEmail}}). */
        private String to;
        private String cc;
        private String bcc;
        private String replyTo;
        private String subject;
        private String body;
        /** The body is HTML (values escaped); plain text otherwise. */
        private boolean html = false;
        /** Optional attachment from a worker-files location. */
        private Attachment attach;

        public String getFrom() { return from; }
        public void setFrom(String from) { this.from = from; }
        public String getTo() { return to; }
        public void setTo(String to) { this.to = to; }
        public String getCc() { return cc; }
        public void setCc(String cc) { this.cc = cc; }
        public String getBcc() { return bcc; }
        public void setBcc(String bcc) { this.bcc = bcc; }
        public String getReplyTo() { return replyTo; }
        public void setReplyTo(String replyTo) { this.replyTo = replyTo; }
        public String getSubject() { return subject; }
        public void setSubject(String subject) { this.subject = subject; }
        public String getBody() { return body; }
        public void setBody(String body) { this.body = body; }
        public boolean isHtml() { return html; }
        public void setHtml(boolean html) { this.html = html; }
        public Attachment getAttach() { return attach; }
        public void setAttach(Attachment attach) { this.attach = attach; }
    }

    public static class Attachment {
        /** A location under {@code workflow.files.locations}. */
        private String location;
        /** The process variable with the file's (bare) name. */
        private String fileVariable = "fileName";
        /** Larger files fail the step instead of being sent. */
        private long maxBytes = 10 * 1024 * 1024;

        public String getLocation() { return location; }
        public void setLocation(String location) { this.location = location; }
        public String getFileVariable() { return fileVariable; }
        public void setFileVariable(String fileVariable) { this.fileVariable = fileVariable; }
        public long getMaxBytes() { return maxBytes; }
        public void setMaxBytes(long maxBytes) { this.maxBytes = maxBytes; }
    }
}
