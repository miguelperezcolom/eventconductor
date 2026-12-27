package io.mateu.workflow.worker.mail;

import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.files.FileLocations;
import io.mateu.workflow.worker.files.FilesWorkerProperties;
import io.mateu.workflow.worker.mail.MailWorkerAutoConfiguration.MailTemplates;
import io.mateu.workflow.worker.mail.MailWorkerProperties.Attachment;
import io.mateu.workflow.worker.mail.MailWorkerProperties.Template;
import jakarta.mail.Message;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SendMailHandlerTest {

    @TempDir Path dir;
    MailWorkerProperties properties;
    FilesWorkerProperties files;
    final List<MimeMessage> sent = new ArrayList<>();
    MailException failWith;

    final JavaMailSenderImpl sender = new JavaMailSenderImpl() {
        @Override
        public void send(MimeMessage... messages) {
            if (failWith != null) throw failWith;
            for (var message : messages) {
                try {
                    message.saveChanges();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }
            sent.addAll(Arrays.asList(messages));
        }
    };

    @BeforeEach
    void setUp() {
        properties = new MailWorkerProperties();
        properties.setFrom("automations@acme.com");
        files = new FilesWorkerProperties();
        var exports = new FilesWorkerProperties.Location();
        exports.setPath(dir.toString());
        files.getLocations().put("exports", exports);
    }

    private SendMailHandler handler(String name, Template template) {
        properties.getTemplates().put(name, template);
        return new MailTemplates(properties, sender, new FileLocations(files.getLocations())).handler(name);
    }

    private static Template template(String to, String subject, String body) {
        var template = new Template();
        template.setTo(to);
        template.setSubject(subject);
        template.setBody(body);
        return template;
    }

    private static TaskFailure failure(ThrowingRunnable call) {
        try {
            call.run();
        } catch (TaskFailure failure) {
            return failure;
        } catch (Exception other) {
            throw new AssertionError("expected a TaskFailure, got " + other, other);
        }
        throw new AssertionError("expected a TaskFailure");
    }

    interface ThrowingRunnable {
        void run() throws Exception;
    }

    @Test
    void aTemplateIsRenderedOverTheProcessVariablesAndSent() throws Exception {
        var template = template("${owner}, marketing@acme.com", "Segment ready: ${vipCount} customers",
                "The segment for ${country} has ${vipCount} customers.");
        template.setCc("boss@acme.com");
        template.setBcc("audit@acme.com");
        template.setReplyTo("noreply@acme.com");

        var output = handler("segment-ready", template).handle(Map.of("owner", "Ana <ana@acme.com>", "vipCount", "2",
                "country", "ES"), null);

        assertThat(sent).hasSize(1);
        var message = sent.get(0);
        assertThat(message.getFrom()[0].toString()).isEqualTo("automations@acme.com");
        assertThat(message.getRecipients(Message.RecipientType.TO)).extracting(Object::toString)
                .containsExactly("Ana <ana@acme.com>", "marketing@acme.com");
        assertThat(message.getRecipients(Message.RecipientType.CC)).extracting(Object::toString).containsExactly("boss@acme.com");
        assertThat(message.getRecipients(Message.RecipientType.BCC)).extracting(Object::toString).containsExactly("audit@acme.com");
        assertThat(message.getReplyTo()[0].toString()).isEqualTo("noreply@acme.com");
        assertThat(message.getSubject()).isEqualTo("Segment ready: 2 customers");
        assertThat(message.getContent()).isEqualTo("The segment for ES has 2 customers.");
        assertThat(output).containsKey("mailMessageId");
    }

    @Test
    void anHtmlBodyEscapesTheValues() throws Exception {
        var template = template("a@acme.com", "Hi", "<p>Hello ${name}</p>");
        template.setHtml(true);
        template.setFrom("other@acme.com");

        handler("html", template).handle(Map.of("name", "<script>x</script> & co"), null);

        assertThat(sent.get(0).getContent().toString()).isEqualTo("<p>Hello &lt;script&gt;x&lt;/script&gt; &amp; co</p>");
        assertThat(sent.get(0).getFrom()[0].toString()).isEqualTo("other@acme.com");
        assertThat(SendMailHandler.escapeHtml("\"'")).isEqualTo("&quot;&#39;");
    }

    @Test
    void aFileFromALocationIsAttached() throws Exception {
        Files.writeString(dir.resolve("segment-ES.csv"), "id\n1\n");
        var template = template("a@acme.com", "Segment", "Attached.");
        var attach = new Attachment();
        attach.setLocation("exports");
        template.setAttach(attach);

        handler("with-file", template).handle(Map.of("fileName", "segment-ES.csv"), null);

        var parts = (Multipart) sent.get(0).getContent();
        var names = new ArrayList<String>();
        for (int i = 0; i < parts.getCount(); i++) {
            collect(parts.getBodyPart(i), names);
        }
        assertThat(names).contains("segment-ES.csv");
    }

    /** A mounted volume may hold its files as links to where they are; the attachment keeps the name it was asked by. */
    @Test
    void aFileOfTheLocationIsAttachedUnderTheNameItWasAskedBy() throws Exception {
        Files.writeString(dir.resolve("run-7.csv"), "id\n1\n");
        Files.createSymbolicLink(dir.resolve("latest.csv"), dir.resolve("run-7.csv"));
        Files.writeString(dir.resolveSibling("elsewhere.csv"), "id\n2\n");
        Files.createSymbolicLink(dir.resolve("other.csv"), dir.resolveSibling("elsewhere.csv"));
        var template = template("a@acme.com", "Segment", "Attached.");
        var attach = new Attachment();
        attach.setLocation("exports");
        template.setAttach(attach);
        var handler = handler("with-link", template);

        handler.handle(Map.of("fileName", "latest.csv"), null);

        var names = new ArrayList<String>();
        var parts = (Multipart) sent.get(0).getContent();
        for (int i = 0; i < parts.getCount(); i++) {
            collect(parts.getBodyPart(i), names);
        }
        assertThat(names).containsExactly("latest.csv");
        assertThatThrownBy(() -> handler.handle(Map.of("fileName", "other.csv"), null)).hasMessageContaining("location");
        assertThat(sent).hasSize(1);
    }

    private static void collect(Part part, List<String> names) throws Exception {
        if (part.getFileName() != null) names.add(part.getFileName());
        if (part.getContent() instanceof Multipart nested) {
            for (int i = 0; i < nested.getCount(); i++) collect(nested.getBodyPart(i), names);
        }
    }

    @Test
    void attachmentFailuresAreFinal() throws Exception {
        var template = template("a@acme.com", "Segment", "Attached.");
        var attach = new Attachment();
        attach.setLocation("exports");
        attach.setMaxBytes(3);
        template.setAttach(attach);
        var handler = handler("attach", template);

        assertThat(failure(() -> handler.handle(Map.of(), null)).code()).isEqualTo("MISSING_PARAMETER");
        assertThat(failure(() -> handler.handle(Map.of("fileName", "nope.csv"), null)).code()).isEqualTo("FILE_NOT_FOUND");
        assertThat(failure(() -> handler.handle(Map.of("fileName", "../x"), null)).code()).isEqualTo("BAD_FILE_NAME");
        Files.writeString(dir.resolve("big.csv"), "0123456789");
        assertThat(failure(() -> handler.handle(Map.of("fileName", "big.csv"), null)).code()).isEqualTo("ATTACHMENT_TOO_LARGE");
        assertThat(sent).isEmpty();
    }

    @Test
    void recipientsAreCheckedAndHeadersCannotBeInjected() throws Exception {
        properties.getAllowedDomains().add("acme.com");
        var handler = handler("guarded", template("${email}", "Hi ${name}", "x"));

        handler.handle(Map.of("email", "ana@sales.acme.com", "name", "Ana"), null);
        assertThat(sent).hasSize(1);

        var outsider = failure(() -> handler.handle(Map.of("email", "eve@evil.com", "name", "Eve"), null));
        assertThat(outsider.code()).isEqualTo("BAD_RECIPIENT");
        assertThat(outsider.retryable()).isFalse();
        assertThat(failure(() -> handler.handle(Map.of("email", "not an address", "name", "x"), null)).code())
                .isEqualTo("BAD_RECIPIENT");
        assertThat(failure(() -> handler.handle(Map.of("email", "", "name", "x"), null)).getMessage())
                .contains("rendered empty");
        assertThat(failure(() -> handler.handle(Map.of("email", "a@acme.com", "name", "x\r\nBcc: eve@evil.com"), null)).code())
                .isEqualTo("BAD_MESSAGE");
        assertThat(failure(() -> handler.handle(Map.of("email", "a@acme.com"), null)).code()).isEqualTo("MISSING_PARAMETER");

        properties.setMaxRecipients(1);
        assertThat(failure(() -> handler.handle(Map.of("email", "a@acme.com, b@acme.com", "name", "x"), null)).getMessage())
                .contains("more than 1");
        assertThat(sent).hasSize(1);
    }

    @Test
    void anSmtpOutageIsRetryableAndARejectionIsNot() {
        var handler = handler("smtp", template("a@acme.com", "Hi", "x"));

        failWith = new MailSendException("connection refused");
        assertThatThrownBy(() -> handler.handle(Map.of(), null)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("connection refused");

        failWith = new MailAuthenticationException("bad password");
        assertThat(failure(() -> handler.handle(Map.of(), null)).code()).isEqualTo("MAIL_REJECTED");
    }

    @Test
    void misconfigurationStopsTheStartup() {
        assertThatThrownBy(() -> handler("no-to", template(" ", "s", "b"))).hasMessageContaining(".to is required");
        properties.getTemplates().clear();
        assertThatThrownBy(() -> handler("no-subject", template("a@acme.com", null, "b"))).hasMessageContaining("subject and a body");
        properties.getTemplates().clear();
        assertThatThrownBy(() -> handler("Bad", template("a@acme.com", "s", "b"))).hasMessageContaining("lower case");
        properties.getTemplates().clear();

        var badAttach = template("a@acme.com", "s", "b");
        var attach = new Attachment();
        attach.setLocation("nowhere");
        badAttach.setAttach(attach);
        assertThatThrownBy(() -> handler("attach", badAttach)).hasMessageContaining("'nowhere'");
        properties.getTemplates().clear();

        properties.setFrom(null);
        assertThatThrownBy(() -> handler("no-from", template("a@acme.com", "s", "b"))).hasMessageContaining("no sender");
        properties.getTemplates().clear();

        properties.getTemplates().put("no-smtp", template("a@acme.com", "s", "b"));
        assertThatThrownBy(() -> new MailTemplates(properties, null, new FileLocations(Map.of())))
                .hasMessageContaining("spring.mail.host");
    }

    @Test
    void eachTemplateIsATaskOnTheMailTopic() {
        properties.getTemplates().put("segment-ready", template("a@acme.com", "s", "b"));
        var templates = new MailTemplates(properties, sender, new FileLocations(Map.of()));
        var registration = templates.registration("segment-ready");
        assertThat(registration.ref()).isEqualTo("mail-segment-ready@1");
        assertThat(registration.topic()).isEqualTo("mail");
        assertThatThrownBy(() -> templates.registration("nope")).hasMessageContaining("no mail template");
    }
}
