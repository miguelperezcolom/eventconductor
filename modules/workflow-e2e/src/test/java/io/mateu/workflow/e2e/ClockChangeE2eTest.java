package io.mateu.workflow.e2e;

import io.mateu.workflow.application.out.WorkflowDefinitionRepository;
import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.domain.aggregates.StepExecutionStatus;
import io.mateu.workflow.e2e.support.AbstractE2eTest;
import io.mateu.workflow.e2e.support.Definitions;
import io.mateu.workflow.e2e.support.ProcessesHttp;
import io.mateu.workflow.e2e.support.TestWorker;
import io.mateu.workflow.time.EngineClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * A JVM in Europe/Madrid across the two nights the clocks change. "PT… hours and minutes are elapsed time"
 * and "an offset date-time keeps its instant" (guides/scheduling-and-deadlines): the engine keeps every due
 * moment as a local date-time without offset, and works out what is due on the instant behind it.
 */
class ClockChangeE2eTest extends AbstractE2eTest {

    private static final ZoneId MADRID = ZoneId.of("Europe/Madrid");

    @Autowired WorkflowDefinitionRepository definitions;
    @Autowired ProcessOperationsService operations;
    private TimeZone jvmZone;

    @BeforeEach
    void inMadrid() {
        jvmZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone(MADRID));
    }

    @AfterEach
    void restore() {
        EngineClock.reset();
        TimeZone.setDefault(jvmZone);
    }

    private static void at(String instant) {
        EngineClock.set(Clock.offset(Clock.system(MADRID), Duration.between(Instant.now(), Instant.parse(instant))));
    }

    private void deploy(String id, String step) {
        Definitions.deploy(definitions, """
                id: %1$s
                name: %1$s
                version: 1
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: x, name: X, preconditionStepId: start, %2$s }
                  - { id: end, type: END, name: End, preconditionStepId: x }
                """.formatted(id, step));
    }

    /** Lets the background scan (every 200 ms) run several times. */
    private static void scans() throws InterruptedException {
        Thread.sleep(2_000);
    }

    private void oneHourTimer(String key, String start, String afterFiftyMinutes, String afterSeventyMinutes) throws Exception {
        deploy("clock-timer", "type: TIMER, duration: PT1H");
        at(start);
        createProcess("clock-timer", key);
        at(afterFiftyMinutes);
        scans();
        assertThat(step(key, "x").getStatus()).as("50 minutes into a PT1H timer").isEqualTo(StepExecutionStatus.PENDING);
        at(afterSeventyMinutes);
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(step(key, "x").getStatus())
                .as("70 minutes into a PT1H timer").isEqualTo(StepExecutionStatus.COMPLETED));
    }

    @Test
    void controlAnOrdinaryNight() throws Exception {
        oneHourTimer("clock-control", "2027-03-27T00:30:00Z", "2027-03-27T01:20:00Z", "2027-03-27T01:40:00Z");
    }

    @Test
    void aTimerOfOneHourLastsAnHourWhenClocksGoForward() throws Exception {
        oneHourTimer("clock-spring", "2027-03-28T00:30:00Z", "2027-03-28T01:20:00Z", "2027-03-28T01:40:00Z");
    }

    @Test
    void aTimerOfOneHourLastsAnHourWhenClocksGoBack() throws Exception {
        oneHourTimer("clock-autumn", "2027-10-31T00:30:00Z", "2027-10-31T01:20:00Z", "2027-10-31T01:40:00Z");
    }

    @Test
    void aTimeoutOfOneHourDoesNotExpireBeforeTheHour() throws Exception {
        deploy("clock-timeout", "type: ACTION, topic: t, timeout: PT1H");
        worker.on("x", TestWorker.deferForever());
        at("2027-03-28T00:30:00Z");
        createProcess("clock-timeout", "clock-timeout");
        at("2027-03-28T01:20:00Z");
        scans();
        assertThat(step("clock-timeout", "x").getStatus()).as("50 minutes into a PT1H timeout, the worker still has it")
                .isIn(StepExecutionStatus.PENDING, StepExecutionStatus.RUNNING);
    }

    @Test
    void anOffsetDateTimeKeepsItsInstant() throws Exception {
        deploy("clock-until", "type: TIMER, until: '${when}'");
        at("2027-10-30T12:00:00Z");
        createProcess("clock-until", "clock-until", new io.mateu.workflow.dtos.Variable("when", "2027-10-31T02:30:00+01:00"));
        at("2027-10-31T00:40:00Z");     // 02:40 the first time round; the moment is 01:30Z, 50 minutes ahead
        scans();
        assertThat(step("clock-until", "x").getStatus()).isEqualTo(StepExecutionStatus.PENDING);
    }

    @Test
    void aThrottleWindowOfOneMinuteLastsAMinuteWhenClocksGoBack() throws Exception {
        Definitions.deploy(definitions, """
                id: clock-throttle
                name: throttle
                version: 1
                startPolicy: { throttle: { limit: 1, period: PT1M } }
                steps:
                  - { id: start, type: START, name: Start }
                  - { id: end, type: END, name: End, preconditionStepId: start }
                """);
        var http = new ProcessesHttp(operations);
        at("2027-10-31T00:59:30Z");     // 02:59:30 CEST
        assertThat(http.start("{\"definitionId\":\"clock-throttle\",\"businessKey\":\"clock-th-1\"}").getStatus()).isEqualTo(201);
        assertThat(http.start("{\"definitionId\":\"clock-throttle\",\"businessKey\":\"clock-th-2\"}").getStatus()).isEqualTo(202);
        at("2027-10-31T01:05:00Z");     // five and a half minutes later: 02:05 CET
        await().atMost(Duration.ofSeconds(8)).untilAsserted(() ->
                assertThat(processRepository.findByBusinessKey("clock-th-2")).as("the queued start, 5 windows later").isPresent());
    }
}
