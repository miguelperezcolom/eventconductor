package io.mateu.workflow.trigger.camel;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.domain.aggregates.InboundEvent;
import io.mateu.workflow.worker.camel.CamelPayloads.Format;
import io.mateu.workflow.trigger.camel.CamelTriggersProperties.Trigger;
import org.apache.camel.CamelContext;
import org.apache.camel.ServiceStatus;
import org.apache.camel.impl.DefaultCamelContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

class CamelTriggerRoutesTest {

    CamelContext camel;
    final List<InboundEvent> received = new CopyOnWriteArrayList<>();
    final AtomicBoolean engineDown = new AtomicBoolean();

    @BeforeEach
    void setUp() {
        camel = new DefaultCamelContext();
        camel.start();
    }

    @AfterEach
    void tearDown() {
        camel.stop();
    }

    private void engine(InboundEvent event) {
        if (engineDown.get()) {
            throw new IllegalStateException("engine unavailable");
        }
        received.add(event);
    }

    private static Trigger trigger(String from) {
        var trigger = new Trigger();
        trigger.setFrom(from);
        trigger.setDestination("orders");
        return trigger;
    }

    private void start(Map<String, Trigger> triggers) throws Exception {
        new CamelTriggerRoutes(triggers, this::engine, true).addTo(camel);
    }

    @Test
    @SuppressWarnings("unchecked")
    void aJsonMessageBecomesAnEventWithItsBodyAndHeaders() throws Exception {
        var trigger = trigger("seda:orders");
        trigger.setType("partner.order.received");
        trigger.setIdHeader("orderRef");
        trigger.setKeyHeader("customer");
        start(Map.of("partner-orders", trigger));

        camel.createProducerTemplate().sendBodyAndHeaders("seda:orders", "{\"orderId\": 7, \"lines\": [1, 2]}",
                Map.of("orderRef", "R-7", "customer", "C-1", "priority", 3));

        await().atMost(Duration.ofSeconds(5)).until(() -> received.size() == 1);
        var event = received.get(0);
        assertThat(event.destination()).isEqualTo("orders");
        assertThat(event.type()).isEqualTo("partner.order.received");
        assertThat(event.source()).isEqualTo("camel://partner-orders");
        assertThat(event.id()).isEqualTo("R-7");
        assertThat(event.key()).isEqualTo("C-1");
        var data = new ObjectMapper().readValue(event.data(), Map.class);
        assertThat(data).containsEntry("trigger", "partner-orders")
                .containsEntry("body", Map.of("orderId", 7, "lines", List.of(1, 2)));
        assertThat((Map<String, Object>) data.get("headers")).containsEntry("orderRef", "R-7").containsEntry("priority", 3);
    }

    @Test
    void withoutAnIdHeaderTheEventIdIsCamelsMessageIdAndTextStaysText() throws Exception {
        var trigger = trigger("seda:plain");
        trigger.setFormat(Format.TEXT);
        start(Map.of("plain", trigger));

        camel.createProducerTemplate().sendBody("seda:plain", "{\"a\": 1}");

        await().atMost(Duration.ofSeconds(5)).until(() -> received.size() == 1);
        assertThat(received.get(0).id()).isNotBlank();
        assertThat(received.get(0).type()).isEqualTo(CamelTriggerRoutes.DEFAULT_TYPE);
        assertThat(new ObjectMapper().readValue(received.get(0).data(), Map.class)).containsEntry("body", "{\"a\": 1}");
    }

    @Test
    void aDroppedFileIsHandedOverAndMovedAwayOnlyWhenTheEngineTookIt(@TempDir Path dir) throws Exception {
        var inbox = Files.createDirectory(dir.resolve("inbox"));
        start(Map.of("drops", trigger("file:" + inbox + "?initialDelay=0&delay=50&moveFailed=.error")));
        engineDown.set(true);

        Files.writeString(inbox.resolve("rejected.json"), "{\"n\": 1}");
        await().atMost(Duration.ofSeconds(5)).until(() -> Files.exists(inbox.resolve(".error/rejected.json")));
        assertThat(received).isEmpty();

        engineDown.set(false);
        Files.writeString(inbox.resolve("orders.json"), "{\"n\": 2}");
        await().atMost(Duration.ofSeconds(5)).until(() -> received.size() == 1);
        assertThat(received.get(0).id()).startsWith("orders.json:8:");
        assertThat(new ObjectMapper().readValue(received.get(0).data(), Map.class)).containsEntry("body", Map.of("n", 2));
        await().atMost(Duration.ofSeconds(5)).until(() -> Files.exists(inbox.resolve(".camel/orders.json")));
    }

    @Test
    void xmlAndCsvBodiesBecomeObjects() throws Exception {
        var xml = trigger("seda:xml");
        xml.setFormat(Format.XML);
        var csv = trigger("seda:csv");
        csv.setFormat(Format.CSV);
        start(Map.of("xml", xml, "csv", csv));

        camel.createProducerTemplate().sendBody("seda:xml", "<order><id>P-1</id><amount>10</amount></order>");
        camel.createProducerTemplate().sendBody("seda:csv", "id,amount\n1,10\n2,20\n");

        await().atMost(Duration.ofSeconds(5)).until(() -> received.size() == 2);
        var bodies = received.stream().map(event -> {
            try {
                return new ObjectMapper().readValue(event.data(), Map.class).get("body");
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).toList();
        assertThat(bodies).containsExactlyInAnyOrder(Map.of("id", "P-1", "amount", "10"),
                List.of(Map.of("id", "1", "amount", "10"), Map.of("id", "2", "amount", "20")));
    }

    @Test
    void aMessageWithoutItsIdHeaderIsNotHandedOver() {
        var trigger = trigger("seda:x");
        trigger.setIdHeader("ref");
        var exchange = new org.apache.camel.support.DefaultExchange(camel);
        exchange.getIn().setBody("hi");
        assertThatThrownBy(() -> CamelTriggerRoutes.event("x", trigger, exchange))
                .hasMessageContaining("header ref is missing");
    }

    @Test
    void withoutBackgroundTheRoutesAreAddedButNotStarted() throws Exception {
        new CamelTriggerRoutes(Map.of("idle", trigger("seda:idle")), this::engine, false).addTo(camel);
        assertThat(camel.getRouteController().getRouteStatus(CamelTriggerRoutes.ROUTE_PREFIX + "idle"))
                .isEqualTo(ServiceStatus.Stopped);
    }

    @Test
    void misconfigurationFailsEarly() {
        assertThatThrownBy(() -> new CamelTriggerRoutes(Map.of("Bad_Name", trigger("seda:x")), this::engine, true))
                .hasMessageContaining("lower case");
        assertThatThrownBy(() -> new CamelTriggerRoutes(Map.of("x", trigger(" ")), this::engine, true))
                .hasMessageContaining(".from is required");
        var noDestination = trigger("seda:x");
        noDestination.setDestination(null);
        assertThatThrownBy(() -> new CamelTriggerRoutes(Map.of("x", noDestination), this::engine, true))
                .hasMessageContaining(".destination is required");
        var blankType = trigger("seda:x");
        blankType.setType(" ");
        assertThatThrownBy(() -> new CamelTriggerRoutes(Map.of("x", blankType), this::engine, true))
                .hasMessageContaining(".type");
        assertThatThrownBy(() -> new CamelTriggerRoutes(Map.of("x", trigger("jms:queue:orders")), this::engine, true).addTo(camel))
                .hasMessageContaining("classpath");
    }

    @Test
    void bodies() {
        assertThat(CamelTriggerRoutes.body(null, Format.JSON)).isNull();
        assertThat(CamelTriggerRoutes.body("plain", Format.JSON)).isEqualTo("plain");
        assertThat(CamelTriggerRoutes.body("{broken", Format.JSON)).isEqualTo("{broken");
        assertThat(CamelTriggerRoutes.body("[1]", Format.JSON)).isEqualTo(List.of(1));
    }
}
