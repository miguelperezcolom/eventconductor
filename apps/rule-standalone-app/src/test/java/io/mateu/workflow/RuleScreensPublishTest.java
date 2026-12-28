package io.mateu.workflow;

import io.mateu.uidl.UserFacingException;
import io.mateu.workflow.infra.in.ui.pages.RuleRow;
import io.mateu.workflow.infra.in.ui.pages.RuleRowsRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.stream.binder.test.OutputDestination;
import org.springframework.cloud.stream.binder.test.TestChannelBinderConfiguration;
import org.springframework.context.annotation.Import;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * What the rules screens do, in the whole app and in Kafka mode: the event has to leave through a real StreamBridge,
 * which a bean of the app named like the binding used to stop.
 */
@SpringBootTest(properties = "workflow.mode=kafka")
@Import(TestChannelBinderConfiguration.class)
class RuleScreensPublishTest {

    @Autowired RuleRowsRepository screens;
    @Autowired OutputDestination topics;

    @Test
    void savingAndDeletingARuleTellsTheRemoteRuntimes() {
        screens.save(definition("""
                {"id":"screen-1","name":"From the screen","type":"expression","when":"true",
                 "then":[{"name":"discount","expression":"1"}]}"""));

        assertThat(sent()).contains("rule-published").contains("screen-1");

        screens.deleteAllById(List.of("screen-1"));

        assertThat(sent()).contains("rule-deleted").contains("screen-1");
        assertThat(screens.findById("screen-1")).isEmpty();
    }

    @Test
    void aDefinitionThatIsNotValidSaysWhy() {
        assertThatThrownBy(() -> screens.save(definition("{\"id\":\"bad\",\"name\":\"Bad\",\"type\":\"condition\"}")))
                .isInstanceOf(UserFacingException.class)
                .hasMessageContaining("Unknown rule type: condition");
        assertThat(screens.findById("bad")).isEmpty();
    }

    private static RuleRow definition(String json) {
        return new RuleRow(null, null, null, 0, json, null);
    }

    private String sent() {
        var message = topics.receive(5000, "rules");
        assertThat(message).as("an event on the rules topic").isNotNull();
        return new String(message.getPayload(), StandardCharsets.UTF_8);
    }
}
