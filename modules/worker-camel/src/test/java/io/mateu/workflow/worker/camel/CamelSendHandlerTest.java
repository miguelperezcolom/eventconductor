package io.mateu.workflow.worker.camel;

import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.camel.CamelWorkerProperties.Endpoint;
import io.mateu.workflow.worker.camel.CamelWorkerProperties.Exchange;
import io.mateu.workflow.worker.camel.CamelPayloads.Format;
import org.apache.camel.CamelContext;
import org.apache.camel.ProducerTemplate;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.component.mock.MockEndpoint;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CamelSendHandlerTest {

    CamelContext camel;
    ProducerTemplate producer;

    @BeforeEach
    void setUp() throws Exception {
        camel = new DefaultCamelContext();
        camel.addRoutes(new RouteBuilder() {
            @Override
            public void configure() {
                from("direct:echo").setBody(simpleBody());
                from("direct:json").setBody(constant("{\"price\": 12.5, \"currency\": \"EUR\"}"));
                from("direct:list").setBody(constant("[1, 2]"));
                from("direct:plain").setBody(constant("{not json"));
                from("direct:boom").throwException(new IllegalStateException("partner down"));
                from("direct:slow").delay(2000).setBody(constant("late"));
                from("direct:xml").setBody(constant("<price><total>50.0</total><currency>EUR</currency></price>"));
                from("direct:garbage").setBody(constant("<<<"));
            }
        });
        camel.start();
        producer = camel.createProducerTemplate();
    }

    private static org.apache.camel.Expression simpleBody() {
        return new org.apache.camel.support.ExpressionAdapter() {
            @Override
            public Object evaluate(org.apache.camel.Exchange exchange) {
                return "echo:" + exchange.getIn().getBody(String.class) + ":" + exchange.getIn().getHeader("orderId");
            }
        };
    }

    @AfterEach
    void tearDown() {
        camel.stop();
    }

    private CamelSendHandler handler(Endpoint endpoint) {
        return new CamelSendHandler("test", endpoint, camel, producer);
    }

    private static Endpoint endpoint(String uri) {
        var endpoint = new Endpoint();
        endpoint.setUri(uri);
        return endpoint;
    }

    @Test
    void inOnlySendsTheVariablesAsJsonWithTemplatedHeaders() throws Exception {
        var mock = camel.getEndpoint("mock:out", MockEndpoint.class);
        mock.expectedMessageCount(1);
        var endpoint = endpoint("mock:out");
        endpoint.setHeaders(Map.of("CamelFileName", "invoice-${invoiceId}.csv"));

        var output = handler(endpoint).handle(Map.of("invoiceId", "A-7"), null);

        mock.assertIsSatisfied();
        var message = mock.getExchanges().get(0).getIn();
        assertThat(message.getBody(String.class)).isEqualTo("{\"invoiceId\":\"A-7\"}");
        assertThat(message.getHeader("CamelFileName")).isEqualTo("invoice-A-7.csv");
        assertThat(output).containsKey("camelMessageId");
    }

    @Test
    void theBodyVariableIsSentAsIsWhenItIsTextAndAsJsonOtherwise() throws Exception {
        var mock = camel.getEndpoint("mock:out", MockEndpoint.class);
        var endpoint = endpoint("mock:out");
        endpoint.setBody("payload");

        handler(endpoint).handle(Map.of("payload", "a,b,c"), null);
        handler(endpoint).handle(Map.of("payload", Map.of("a", 1)), null);
        endpoint.setFormat(Format.TEXT);
        handler(endpoint).handle(Map.of("payload", List.of(1, 2)), null);

        assertThat(mock.getExchanges()).extracting(e -> e.getIn().getBody(String.class))
                .containsExactly("a,b,c", "{\"a\":1}", "[1, 2]");
    }

    @Test
    void inOutPutsTheReplyInTheResultVariable() throws Exception {
        var endpoint = endpoint("direct:echo");
        endpoint.setExchange(Exchange.IN_OUT);
        endpoint.setBody("sku");
        endpoint.setHeaders(Map.of("orderId", "${orderId}"));
        endpoint.setResult("answer");

        var output = handler(endpoint).handle(Map.of("sku", "X1", "orderId", "o-1"), null);

        assertThat(output).containsEntry("answer", "echo:X1:o-1");
    }

    @Test
    void aJsonReplyIsParsedUnlessTheFormatIsText() throws Exception {
        var endpoint = endpoint("direct:json");
        endpoint.setExchange(Exchange.IN_OUT);
        endpoint.setResult("price");
        assertThat(handler(endpoint).handle(Map.of(), null))
                .containsEntry("price", Map.of("price", new java.math.BigDecimal("12.5"), "currency", "EUR"));

        var list = endpoint("direct:list");
        list.setExchange(Exchange.IN_OUT);
        list.setResult("items");
        assertThat(handler(list).handle(Map.of(), null)).containsEntry("items", List.of(1, 2));

        var notJson = endpoint("direct:plain");
        notJson.setExchange(Exchange.IN_OUT);
        notJson.setResult("raw");
        assertThat(handler(notJson).handle(Map.of(), null)).containsEntry("raw", "{not json");

        endpoint.setFormat(Format.TEXT);
        assertThat(handler(endpoint).handle(Map.of(), null))
                .containsEntry("price", "{\"price\": 12.5, \"currency\": \"EUR\"}");
    }

    @Test
    void aMissingVariableIsNotRetryable() {
        var endpoint = endpoint("mock:out");
        endpoint.setBody("payload");
        assertThatThrownBy(() -> handler(endpoint).handle(Map.of(), null))
                .isInstanceOfSatisfying(TaskFailure.class, f -> assertThat(f.retryable()).isFalse())
                .hasMessageContaining("payload");

        var headers = endpoint("mock:out");
        headers.setHeaders(Map.of("h", "${nope}"));
        assertThatThrownBy(() -> handler(headers).handle(Map.of(), null))
                .isInstanceOfSatisfying(TaskFailure.class, f -> assertThat(f.code()).isEqualTo("MISSING_PARAMETER"));
    }

    @Test
    void whatTheEndpointThrowsIsRetryable() {
        var endpoint = endpoint("direct:boom");
        assertThatThrownBy(() -> handler(endpoint).handle(Map.of(), null))
                .isInstanceOf(IllegalStateException.class)
                .isNotInstanceOf(TaskFailure.class)
                .hasMessageContaining("partner down");
    }

    @Test
    void aSlowEndpointTimesOutRetryable() {
        var endpoint = endpoint("direct:slow");
        endpoint.setExchange(Exchange.IN_OUT);
        endpoint.setResult("r");
        endpoint.setTimeout(Duration.ofMillis(200));
        assertThatThrownBy(() -> handler(endpoint).handle(Map.of(), null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("did not answer within");
    }

    @Test
    void writesAFileThroughCamelsFileComponent(@TempDir Path dir) throws Exception {
        var endpoint = endpoint("file:" + dir);
        endpoint.setBody("csv");
        endpoint.setHeaders(Map.of("CamelFileName", "orders-${day}.csv"));

        handler(endpoint).handle(Map.of("csv", "id,amount\n1,10\n", "day", "1204"), null);

        assertThat(Files.readString(dir.resolve("orders-1204.csv"))).isEqualTo("id,amount\n1,10\n");
    }

    @Test
    void misconfigurationFailsAtConstruction() {
        assertThatThrownBy(() -> handler(endpoint(" ")))
                .hasMessageContaining(".uri is required");
        assertThatThrownBy(() -> handler(endpoint("nosuchcomponent:foo")))
                .hasMessageContaining("classpath");
        var resultWithoutReply = endpoint("mock:out");
        resultWithoutReply.setResult("r");
        assertThatThrownBy(() -> handler(resultWithoutReply)).hasMessageContaining("in-out");
        var noTimeout = endpoint("mock:out");
        noTimeout.setTimeout(Duration.ZERO);
        assertThatThrownBy(() -> handler(noTimeout)).hasMessageContaining("timeout");
        var badRate = endpoint("mock:out");
        badRate.setRate("lots");
        assertThatThrownBy(() -> handler(badRate)).hasMessageContaining(".rate");
    }

    @Test
    void xmlAndCsvBodiesAndAnXmlReply() throws Exception {
        var mock = camel.getEndpoint("mock:out", MockEndpoint.class);
        var xml = endpoint("mock:out");
        xml.setBody("order");
        xml.setFormat(Format.XML);
        xml.setXmlRoot("order");
        handler(xml).handle(Map.of("order", Map.of("id", "P-1")), null);
        var csv = endpoint("mock:out");
        csv.setBody("rows");
        csv.setFormat(Format.CSV);
        handler(csv).handle(Map.of("rows", List.of(Map.of("id", 1), Map.of("id", 2))), null);
        assertThat(mock.getExchanges()).extracting(e -> e.getIn().getBody(String.class))
                .containsExactly("<order><id>P-1</id></order>", "id\n1\n2\n");

        var reply = endpoint("direct:xml");
        reply.setExchange(Exchange.IN_OUT);
        reply.setFormat(Format.XML);
        reply.setResult("price");
        assertThat(handler(reply).handle(Map.of(), null))
                .containsEntry("price", Map.of("total", "50.0", "currency", "EUR"));
    }

    @Test
    void aBodyThatDoesNotFitItsFormatOrAnUnreadableReplyIsNotRetryable() {
        var csv = endpoint("mock:out");
        csv.setBody("rows");
        csv.setFormat(Format.CSV);
        assertThatThrownBy(() -> handler(csv).handle(Map.of("rows", 42), null))
                .isInstanceOfSatisfying(TaskFailure.class, f -> assertThat(f.code()).isEqualTo("BAD_BODY"));

        var reply = endpoint("direct:garbage");
        reply.setExchange(Exchange.IN_OUT);
        reply.setFormat(Format.XML);
        reply.setResult("r");
        assertThatThrownBy(() -> handler(reply).handle(Map.of(), null))
                .isInstanceOfSatisfying(TaskFailure.class, f -> {
                    assertThat(f.code()).isEqualTo("BAD_REPLY");
                    assertThat(f.retryable()).isFalse();
                });
    }

    @Test
    void aRateLimitedEndpointMakesExcessSendsWaitOrFailRetryable() throws Exception {
        var mock = camel.getEndpoint("mock:out", MockEndpoint.class);
        var endpoint = endpoint("mock:out");
        endpoint.setRate("10/s");
        var handler = handler(endpoint);

        long start = System.nanoTime();
        for (int i = 0; i < 3; i++) {
            handler.handle(Map.of(), null);
        }
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isGreaterThanOrEqualTo(Duration.ofMillis(190));
        assertThat(mock.getReceivedCounter()).isEqualTo(3);

        var slow = endpoint("mock:out");
        slow.setRate("1/m");
        slow.setTimeout(Duration.ofMillis(100));
        var limited = handler(slow);
        limited.handle(Map.of(), null);
        assertThatThrownBy(() -> limited.handle(Map.of(), null))
                .isInstanceOf(IllegalStateException.class)
                .isNotInstanceOf(TaskFailure.class)
                .hasMessageContaining("rate limit");
        assertThat(mock.getReceivedCounter()).isEqualTo(4);
    }

    @Test
    void rendersPlaceholders() {
        assertThat(CamelSendHandler.render("a-${x}-${y}", Map.of("x", 1, "y", "$z"))).isEqualTo("a-1-$z");
        assertThat(CamelSendHandler.render(null, Map.of())).isNull();
    }
}
