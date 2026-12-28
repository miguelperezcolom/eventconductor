package io.mateu.workflow.worker.camel;

import io.mateu.workflow.worker.camel.CamelWorkerProperties.Endpoint;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.component.mock.MockEndpoint;
import org.apache.camel.impl.DefaultCamelContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/** A destination that hangs, without a timeout of its own, beside one that works. */
class CamelHangingEndpointTest {

    private final CountDownLatch partner = new CountDownLatch(1);
    private DefaultCamelContext camel;
    private CamelWorkerAutoConfiguration.CamelEndpoints endpoints;

    @BeforeEach
    void setUp() throws Exception {
        camel = new DefaultCamelContext();
        camel.addRoutes(new RouteBuilder() {
            @Override
            public void configure() {
                from("direct:hangs").process(exchange -> partner.await()).to("mock:late");
                from("direct:healthy").to("mock:healthy");
            }
        });
        camel.start();
        var properties = new CamelWorkerProperties();
        for (var name : List.of("hangs", "healthy")) {
            var endpoint = new Endpoint();
            endpoint.setUri("direct:" + name);
            endpoint.setTimeout(name.equals("hangs") ? Duration.ofMillis(100) : Duration.ofSeconds(20));
            properties.getEndpoints().put(name, endpoint);
        }
        endpoints = new CamelWorkerAutoConfiguration.CamelEndpoints(properties, camel);
    }

    @AfterEach
    void tearDown() throws Exception {
        partner.countDown();
        endpoints.close();
        camel.stop();
    }

    @Test
    void theOthersKeepSendingAndWhatDidNotBeginIsNeverSent() throws Exception {
        int began = 0;
        for (int i = 0; i < 40; i++) {
            try {
                endpoints.handler("hangs").handle(Map.of("n", i), null);
                assertThat(false).as("the partner hangs").isTrue();
            } catch (IllegalStateException e) {
                if (e.getMessage().contains("can send it twice")) {
                    began++;
                } else {
                    assertThat(e).hasMessageContaining("was not sent");
                }
            }
        }
        assertThat(began).as("those that may still go out").isBetween(1, 39);

        endpoints.handler("healthy").handle(Map.of("invoice", 7), null);
        assertThat(camel.getEndpoint("mock:healthy", MockEndpoint.class).getReceivedCounter()).isEqualTo(1);

        partner.countDown();
        var late = camel.getEndpoint("mock:late", MockEndpoint.class);
        var expected = began;
        await().atMost(20, TimeUnit.SECONDS).until(() -> late.getReceivedCounter() >= expected);
        endpoints.handler("hangs").handle(Map.of("n", "last"), null); // behind all of them in the same queue
        await().during(1, TimeUnit.SECONDS).atMost(20, TimeUnit.SECONDS)
                .until(() -> late.getReceivedCounter() == expected + 1);
    }

    @Test
    void aFullQueueFailsTheSendInsteadOfHangingTheTask() {
        var slow = new java.util.concurrent.atomic.AtomicBoolean();
        try (var tasks = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var sends = java.util.stream.IntStream.range(0, 1_100).mapToObj(i -> tasks.submit(() -> {
                assertThatThrownBy(() -> endpoints.handler("hangs").handle(Map.of("n", i), null))
                        .isInstanceOf(IllegalStateException.class);
                return true;
            })).toList();
            for (var send : sends) {
                try {
                    send.get(30, TimeUnit.SECONDS);
                } catch (Exception e) {
                    slow.set(true);
                    partner.countDown();
                }
            }
        }
        assertThat(slow).isFalse();
    }
}
