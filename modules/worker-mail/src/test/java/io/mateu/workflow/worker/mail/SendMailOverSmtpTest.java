package io.mateu.workflow.worker.mail;

import io.mateu.workflow.worker.api.TaskFailure;
import org.junit.jupiter.api.Test;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.Map;
import java.util.Properties;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** The email task against an SMTP server on a socket, with the sender Spring Boot makes from {@code spring.mail.*}. */
class SendMailOverSmtpTest {

    private static JavaMailSenderImpl sender(int port) {
        var sender = new JavaMailSenderImpl();
        sender.setHost("127.0.0.1");
        sender.setPort(port);
        return sender;
    }

    private static SendMailHandler handler(JavaMailSenderImpl sender, String to) {
        var properties = new MailWorkerProperties();
        properties.setFrom("automations@acme.com");
        var template = new MailWorkerProperties.Template();
        template.setTo(to);
        template.setSubject("s");
        template.setBody("b");
        return new SendMailHandler("t", template, properties, sender, null);
    }

    /** Sends to {@code to} through a server that answers each command as {@code replies} says (null: 250). */
    private static Throwable failureOf(String to, Function<String, String> replies) throws Exception {
        try (var smtp = new ServerSocket(0)) {
            Thread.ofVirtual().start(() -> {
                try (var socket = smtp.accept()) {
                    var in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
                    var out = socket.getOutputStream();
                    out.write("220 hello\r\n".getBytes());
                    for (String line; (line = in.readLine()) != null; ) {
                        var reply = replies.apply(line);
                        out.write(((reply == null ? line.startsWith("QUIT") ? "221 bye" : "250 ok" : reply) + "\r\n").getBytes());
                    }
                } catch (Exception closed) {
                    // the client has gone
                }
            });
            return catchThrowable(() -> handler(sender(smtp.getLocalPort()), to).handle(Map.of(), null));
        }
    }

    private static void isRejected(Throwable failure) {
        assertThat(failure).isInstanceOfSatisfying(TaskFailure.class, f -> {
            assertThat(f.code()).isEqualTo("MAIL_REJECTED");
            assertThat(f.retryable()).isFalse();
        });
    }

    /** guides/batch-data-automation: a message rejection fails at once with MAIL_REJECTED. */
    @Test
    void aRecipientTheServerRefusesForGoodIsNotRetried() throws Exception {
        isRejected(failureOf("gone@acme.com", line -> line.startsWith("RCPT") ? "550 5.1.1 no such user" : null));
        isRejected(failureOf("ana@acme.com, gone@acme.com", line -> line.startsWith("RCPT TO:<gone") ? "550 5.1.1 no such user" : null));
    }

    @Test
    void aSenderOrAMessageTheServerRefusesForGoodIsNotRetried() throws Exception {
        isRejected(failureOf("ana@acme.com", line -> line.startsWith("MAIL") ? "553 5.1.8 sender not allowed" : null));
        isRejected(failureOf("ana@acme.com", line -> line.startsWith("DATA") ? "554 5.7.1 refused" : null));
    }

    /** A 4xx is the server asking for another try (greylisting, a full queue). */
    @Test
    void aTemporaryRefusalIsRetried() throws Exception {
        assertThat(failureOf("ana@acme.com", line -> line.startsWith("RCPT") ? "451 4.7.1 try again later" : null))
                .isInstanceOf(IllegalStateException.class);
        assertThat(failureOf("ana@acme.com", line -> line.startsWith("MAIL") ? "421 4.3.2 closing" : null))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void timeoutsAreSetWhereTheApplicationSetsNone() {
        var sender = sender(25);
        var given = new Properties();
        given.setProperty("mail.smtp.timeout", "5000");
        given.put("mail.smtp.writetimeout", 7000);
        sender.setJavaMailProperties(given);
        handler(sender, "ana@acme.com");

        var mail = sender.getSession().getProperties();
        assertThat(mail.get("mail.smtp.timeout")).isEqualTo("5000");
        assertThat(mail.get("mail.smtp.writetimeout")).isEqualTo(7000);
        assertThat(mail.get("mail.smtp.connectiontimeout")).isEqualTo("10000");
        assertThat(mail.get("mail.smtps.timeout")).isEqualTo("60000");
    }

    /** It takes the connection and says nothing: with nothing configured, the task ends by itself, to be retried. */
    @Test
    void aServerThatDoesNotAnswerDoesNotHoldTheTaskForEver() throws Exception {
        try (var smtp = new ServerSocket(0)) {
            assertTimeoutPreemptively(Duration.ofSeconds(75), () ->
                    assertThatThrownBy(() -> handler(sender(smtp.getLocalPort()), "ana@acme.com").handle(Map.of(), null))
                            .isInstanceOf(IllegalStateException.class));
        }
    }
}
