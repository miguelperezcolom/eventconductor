package io.mateu.workflow.infra.out.async;

import io.mateu.workflow.application.services.SensitiveFixtures;
import io.mateu.workflow.crypto.VariableEncryption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.assertj.core.api.Assertions.assertThat;

/** When a start reminds of {@code workflow.encryption.seal-outbox-topic}. */
@ExtendWith(OutputCaptureExtension.class)
class OutboxTopicFormatNoticeTest {

    private static int told(CapturedOutput output, VariableEncryption encryption, String... properties) {
        new ApplicationContextRunner().withUserConfiguration(OutboxTopicFormatNotice.class)
                .withBean(VariableEncryption.class, () -> encryption).withPropertyValues(properties)
                .run(context -> assertThat(context).hasNotFailed());
        return output.getAll().split("seal-outbox-topic is off", -1).length - 1;
    }

    @Test
    void inKafkaModeWithKeysAndTheOldFormat(CapturedOutput output) {
        assertThat(told(output, SensitiveFixtures.keys(), "workflow.mode=kafka")).isEqualTo(1);
    }

    @Test
    void notOnceItIsOn(CapturedOutput output) {
        assertThat(told(output, SensitiveFixtures.keys(), "workflow.mode=kafka", "workflow.encryption.seal-outbox-topic=true")).isZero();
    }

    @Test
    void notWithoutKeys(CapturedOutput output) {
        assertThat(told(output, VariableEncryption.DISABLED, "workflow.mode=kafka")).isZero();
    }

    @Test
    void notInEmbeddedMode(CapturedOutput output) {
        assertThat(told(output, SensitiveFixtures.keys(), "workflow.mode=embedded")).isZero();
    }
}
