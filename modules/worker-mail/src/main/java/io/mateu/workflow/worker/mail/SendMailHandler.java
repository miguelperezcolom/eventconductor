package io.mateu.workflow.worker.mail;

import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.files.FileLocations;
import io.mateu.workflow.worker.mail.MailWorkerProperties.Template;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailParseException;
import org.springframework.mail.MailPreparationException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.mail.javamail.MimeMessageHelper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sends one email from a configured template. Addresses, subject and body are rendered over the process
 * variables; a missing variable, a malformed or disallowed recipient, or a too-large attachment is a
 * non-retryable failure, and so is a message or a recipient the server refuses for good (a 5xx reply). An SMTP
 * outage is an ordinary exception, so the step's {@code retries} apply.
 *
 * <p>JavaMail waits for a silent server for ever unless told otherwise: what {@code spring.mail.properties} does not
 * set of {@link #DEFAULT_TIMEOUTS} is set here, on the application's mail sender.
 */
public class SendMailHandler implements TaskHandler<Map<String, Object>, Map<String, Object>> {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");

    /** Milliseconds to connect, to wait for a reply, and to have a write taken; by JavaMail property, less its protocol. */
    static final Map<String, String> DEFAULT_TIMEOUTS =
            Map.of("connectiontimeout", "10000", "timeout", "60000", "writetimeout", "60000");

    private final String name;
    private final Template template;
    private final MailWorkerProperties properties;
    private final JavaMailSender sender;
    private final FileLocations locations;

    public SendMailHandler(String name, Template template, MailWorkerProperties properties, JavaMailSender sender,
                           FileLocations locations) {
        this.name = name;
        this.template = template;
        this.properties = properties;
        this.sender = sender;
        this.locations = locations;
        var owner = "workflow.mail.templates." + name;
        if (blank(template.getTo())) {
            throw new IllegalArgumentException(owner + ".to is required");
        }
        if (template.getSubject() == null || template.getBody() == null) {
            throw new IllegalArgumentException(owner + " needs a subject and a body");
        }
        if (blank(template.getFrom()) && blank(properties.getFrom())) {
            throw new IllegalArgumentException(owner + " has no sender: set workflow.mail.from or its own 'from'");
        }
        if (template.getAttach() != null && (locations == null || !locations.has(template.getAttach().getLocation()))) {
            throw new IllegalArgumentException(owner + ".attach.location names '"
                    + template.getAttach().getLocation() + "', which is not under workflow.files.locations");
        }
        if (sender instanceof JavaMailSenderImpl smtp) {
            withDefaultTimeouts(smtp.getSession().getProperties());
        }
    }

    private static void withDefaultTimeouts(Properties mail) {
        for (var protocol : List.of("smtp", "smtps")) {
            DEFAULT_TIMEOUTS.forEach((timeout, millis) -> {
                var property = "mail." + protocol + "." + timeout;
                if (mail.get(property) == null && mail.getProperty(property) == null) {
                    mail.setProperty(property, millis);
                }
            });
        }
    }

    @Override
    public Map<String, Object> handle(Map<String, Object> variables, TaskContext context) throws Exception {
        var values = variables == null ? Map.<String, Object>of() : variables;
        var from = singleLine(render(blank(template.getFrom()) ? properties.getFrom() : template.getFrom(), values, null), "from");
        var to = addresses(template.getTo(), values, "to");
        var cc = addresses(template.getCc(), values, "cc");
        var bcc = addresses(template.getBcc(), values, "bcc");
        if (to.isEmpty()) {
            throw new TaskFailure("BAD_RECIPIENT", "no recipient: 'to' rendered empty", false);
        }
        if (to.size() + cc.size() + bcc.size() > properties.getMaxRecipients()) {
            throw new TaskFailure("BAD_RECIPIENT", (to.size() + cc.size() + bcc.size()) + " recipients, more than "
                    + properties.getMaxRecipients(), false);
        }
        var subject = singleLine(render(template.getSubject(), values, null), "subject");
        var body = render(template.getBody(), values, template.isHtml() ? SendMailHandler::escapeHtml : null);

        var message = sender.createMimeMessage();
        try {
            var helper = new MimeMessageHelper(message, template.getAttach() != null, "UTF-8");
            helper.setFrom(from);
            helper.setTo(to.toArray(String[]::new));
            if (!cc.isEmpty()) helper.setCc(cc.toArray(String[]::new));
            if (!bcc.isEmpty()) helper.setBcc(bcc.toArray(String[]::new));
            if (!blank(template.getReplyTo())) {
                helper.setReplyTo(singleLine(render(template.getReplyTo(), values, null), "replyTo"));
            }
            helper.setSubject(subject);
            helper.setText(body, template.isHtml());
            if (template.getAttach() != null) {
                attach(helper, values);
            }
        } catch (MessagingException e) {
            throw new TaskFailure("BAD_MESSAGE", e.getMessage(), false);
        }
        try {
            sender.send(message);
        } catch (MailAuthenticationException | MailParseException | MailPreparationException e) {
            throw new TaskFailure("MAIL_REJECTED", e.getMessage(), false);
        } catch (MailException e) {
            if (refusedForGood(e)) {
                throw new TaskFailure("MAIL_REJECTED", e.getMessage(), false);
            }
            throw new IllegalStateException("could not send mail '" + name + "': " + e.getMessage(), e); // retryable
        }
        var output = new LinkedHashMap<String, Object>();
        var id = message.getMessageID();
        if (id != null) {
            output.put("mailMessageId", id);
        }
        return output;
    }

    /** Whether the server answered the message, its sender or one of its recipients with a permanent error (5xx). */
    private static boolean refusedForGood(MailException failure) {
        var pending = new ArrayDeque<Throwable>();
        pending.add(failure);
        if (failure instanceof MailSendException send) {
            pending.addAll(List.of(send.getMessageExceptions()));
        }
        // Bounded: JavaMail chains one exception per recipient, and a chain can loop.
        for (int seen = 0; !pending.isEmpty() && seen < 1000; seen++) {
            var cause = pending.poll();
            var code = replyCode(cause);
            if (code / 100 == 5) {
                return true;
            }
            // For a MessagingException the cause is the next of its chain.
            if (cause.getCause() != null) {
                pending.add(cause.getCause());
            }
        }
        return false;
    }

    /** The SMTP reply an exception carries, 0 when none: JavaMail's SMTP exceptions are its provider's, not of its API. */
    private static int replyCode(Throwable cause) {
        if (!(cause instanceof MessagingException)) {
            return 0;
        }
        try {
            return cause.getClass().getMethod("getReturnCode").invoke(cause) instanceof Integer code ? code : 0;
        } catch (ReflectiveOperationException none) {
            return 0;
        }
    }

    private void attach(MimeMessageHelper helper, Map<String, Object> values) throws MessagingException {
        var attachment = template.getAttach();
        var fileName = values.get(attachment.getFileVariable());
        if (fileName == null || String.valueOf(fileName).isBlank()) {
            throw new TaskFailure("MISSING_PARAMETER", "the process has no variable '" + attachment.getFileVariable()
                    + "' with the attachment's file name", false);
        }
        var name = locations.resolve(attachment.getLocation(), String.valueOf(fileName).strip()).getFileName().toString();
        var file = locations.readable(attachment.getLocation(), name);
        long size;
        try {
            size = Files.size(file);
        } catch (IOException e) {
            throw new TaskFailure("FILE_NOT_FOUND", "no file '" + name + "' in location '"
                    + attachment.getLocation() + "'", false);
        }
        if (size > attachment.getMaxBytes()) {
            throw new TaskFailure("ATTACHMENT_TOO_LARGE", name + " is " + size + " bytes, more than "
                    + attachment.getMaxBytes(), false);
        }
        helper.addAttachment(name, () -> Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS));
    }

    private List<String> addresses(String spec, Map<String, Object> values, String field) {
        var result = new ArrayList<String>();
        if (blank(spec)) {
            return result;
        }
        var rendered = singleLine(render(spec, values, null), field);
        for (var part : rendered.split("[,;]")) {
            var address = part.strip();
            if (address.isEmpty()) continue;
            try {
                var parsed = new InternetAddress(address, true);
                var email = parsed.getAddress();
                allowed(email, field);
                result.add(parsed.toString());
            } catch (AddressException e) {
                throw new TaskFailure("BAD_RECIPIENT", field + ": '" + address + "' is not an email address", false);
            }
        }
        return result;
    }

    private void allowed(String email, String field) {
        if (properties.getAllowedDomains().isEmpty()) {
            return;
        }
        var domain = email.substring(email.lastIndexOf('@') + 1).toLowerCase(Locale.ROOT);
        var ok = properties.getAllowedDomains().stream()
                .map(allowed -> allowed.toLowerCase(Locale.ROOT).strip())
                .anyMatch(allowed -> domain.equals(allowed) || domain.endsWith("." + allowed));
        if (!ok) {
            throw new TaskFailure("BAD_RECIPIENT", field + ": " + email + " is outside workflow.mail.allowed-domains", false);
        }
    }

    /** {@code ${var}} → the variable's value (escaped when an escaper is given); missing → non-retryable. */
    static String render(String template, Map<String, Object> values, UnaryOperator<String> escape) {
        if (template == null) {
            return null;
        }
        var matcher = PLACEHOLDER.matcher(template);
        var out = new StringBuilder();
        while (matcher.find()) {
            var value = values.get(matcher.group(1));
            if (value == null) {
                throw new TaskFailure("MISSING_PARAMETER", "the process has no variable '" + matcher.group(1) + "'", false);
            }
            var text = String.valueOf(value);
            matcher.appendReplacement(out, Matcher.quoteReplacement(escape == null ? text : escape.apply(text)));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    /** Header values may not carry line breaks (header injection). */
    private static String singleLine(String value, String field) {
        if (value != null && (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0)) {
            throw new TaskFailure("BAD_MESSAGE", field + " contains a line break", false);
        }
        return value;
    }

    static String escapeHtml(String text) {
        var out = new StringBuilder(text.length());
        for (var c : text.toCharArray()) {
            switch (c) {
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '&' -> out.append("&amp;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
