package io.mateu.workflowdist;

import io.mateu.workflow.ddd.DomainEvent;
import io.mateu.workflow.dtos.Variable;
import io.mateu.workflow.dtos.events.integration.MessageReceived;
import io.mateu.workflow.dtos.events.integration.SetProcessVariablesRequested;
import io.mateu.workflowdist.support.ChildPod;
import io.mateu.workflowdist.support.DistInfra;
import io.mateu.workflowdist.support.WorkerStub;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * One payment message, two waits in a row for a payment. The poll batch that carries the message is delivered again
 * because its pod dies, or is expelled from the group, after the message's transaction has committed and before the
 * batch's offset has. Promise (architecture.md): "Duplicates are expected and absorbed by design".
 */
class MessageRedeliveredAfterFailoverTest extends OversizedRecordsSupport {

    static final String CONSUMER = "spring.cloud.stream.kafka.bindings.consumeUpstream-in-0.consumer.configuration.";

    @BeforeAll
    static void infra() {
        DistInfra.ensureWorkerStarted();
    }

    static Map<String, Object> quickFailover() {
        var p = new HashMap<String, Object>();
        // 45 s by default; shorter only to wait less.
        p.put("spring.cloud.stream.kafka.binder.consumer-properties.session.timeout.ms", "6000");
        p.put("spring.cloud.stream.kafka.binder.consumer-properties.heartbeat.interval.ms", "2000");
        return p;
    }

    enum Fault { NONE, KILLED, EXPELLED }

    @Test
    void a_control_oneMessageCompletesOneWait() throws Exception {
        assertThat(balanceAfterOnePayment(Fault.NONE)).isEqualTo("PENDING");
    }

    @Test
    void b_podKilledBeforeCommittingTheBatch() throws Exception {
        assertThat(balanceAfterOnePayment(Fault.KILLED)).as("the second wait, with one payment sent").isEqualTo("PENDING");
    }

    @Test
    void c_podExpelledFromTheGroupWhileItWorks() throws Exception {
        assertThat(balanceAfterOnePayment(Fault.EXPELLED)).as("the second wait, with one payment sent").isEqualTo("PENDING");
    }

    private String balanceAfterOnePayment(Fault fault) throws Exception {
        var id = UUID.randomUUID().toString().substring(0, 8);
        var order = "order-" + id;
        var slow = "slow-" + id;
        WorkerStub.on("dist-sequential-3", "s1", WorkerStub::silent);
        var settings = quickFailover();
        if (fault == Fault.EXPELLED) {
            settings.put(CONSUMER + "max.poll.interval.ms", "8000");
        }
        ChildPod second = null;
        try (var first = ChildPod.start(settings).awaitReady()) {
            createProcess("dist-two-messages", order);
            createProcess("dist-sequential-3", slow);
            awaitStep(order, "deposit", "PENDING");
            Awaitility.await().atMost(DEFAULT_TIMEOUT).until(() -> processStatus(slow).filter("RUNNING"::equals).isPresent());
            Thread.sleep(1000);

            // Another process of the same batch takes long: its row is locked, as by any slow transaction.
            try (Connection busy = DistInfra.newSession()) {
                try (var lock = busy.prepareStatement("SELECT id FROM process_entity WHERE id = ? FOR UPDATE")) {
                    lock.setString(1, processId(slow));
                    lock.executeQuery();
                }
                inOneBatch(new MessageReceived("dist-payment", order, List.of(new Variable("paid", "100"))),
                        new SetProcessVariablesRequested(processId(slow), List.of(new Variable("note", "x")), List.of(), "test", "test"));
                awaitStep(order, "deposit", "COMPLETED");
                awaitStep(order, "balance", "PENDING");

                if (fault == Fault.KILLED) {
                    first.kill();
                }
                if (fault != Fault.NONE) {
                    second = ChildPod.start(quickFailover()).awaitReady();
                    Thread.sleep(15_000);
                }
                busy.rollback();
            }
            Awaitility.await("the rest of the batch is handled").atMost(DEFAULT_TIMEOUT).until(() -> DistInfra.jdbc().queryForObject(
                    "SELECT count(*) FROM process_entity WHERE business_key = ? AND CAST(variables AS text) LIKE '%note%'",
                    Integer.class, slow) == 1);
            Thread.sleep(8_000);
            var statuses = stepStatuses(order);
            System.out.println("[dist] " + fault + " " + statuses + " ship executed " + WorkerStub.executionCount(processId(order), "ship"));
            return statuses.get("balance");
        } finally {
            if (second != null) {
                second.close();
            }
        }
    }

    private void awaitStep(String businessKey, String step, String status) {
        Awaitility.await(step + " " + status).atMost(DEFAULT_TIMEOUT).pollInterval(Duration.ofMillis(100))
                .until(() -> status.equals(stepStatuses(businessKey).get(step)));
    }

    /** Both on one partition, in one record batch: one poll. */
    private static void inOneBatch(DomainEvent... events) {
        try (var producer = producer(Map.of("linger.ms", "300"))) {
            for (var event : events) {
                producer.send(new ProducerRecord<>("upstream", 0, null, json(event)));
            }
            producer.flush();
        }
    }
}
