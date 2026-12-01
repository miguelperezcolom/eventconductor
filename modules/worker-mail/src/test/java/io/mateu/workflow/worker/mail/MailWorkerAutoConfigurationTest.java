package io.mateu.workflow.worker.mail;

import io.mateu.workflow.worker.api.TaskRegistration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

class MailWorkerAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    org.springframework.boot.mail.autoconfigure.MailSenderAutoConfiguration.class,
                    MailWorkerAutoConfiguration.class));

    @Test
    void eachTemplateIsATaskWhenThereIsAnSmtpServer() {
        runner.withPropertyValues("spring.mail.host=localhost",
                        "workflow.mail.from=automations@acme.com",
                        "workflow.mail.templates.segment-ready.to=a@acme.com",
                        "workflow.mail.templates.segment-ready.subject=s",
                        "workflow.mail.templates.segment-ready.body=b")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBeansOfType(TaskRegistration.class).values())
                            .extracting(TaskRegistration::ref).containsExactly("mail-segment-ready@1");
                });
    }

    @Test
    void aTemplateWithoutAnSmtpServerFailsTheStartup() {
        runner.withPropertyValues("workflow.mail.from=a@acme.com",
                        "workflow.mail.templates.x.to=a@acme.com",
                        "workflow.mail.templates.x.subject=s",
                        "workflow.mail.templates.x.body=b")
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().rootCause().hasMessageContaining("spring.mail.host"));
    }

    @Test
    void withoutTemplatesNothingIsRegisteredAndDisabledLeavesTheModuleOut() {
        runner.run(context -> assertThat(context.getBeansOfType(TaskRegistration.class)).isEmpty());
        runner.withPropertyValues("workflow.mail.enabled=false", "workflow.mail.templates.x.to=a@acme.com")
                .run(context -> assertThat(context).doesNotHaveBean(MailWorkerAutoConfiguration.MailTemplates.class));
    }
}
