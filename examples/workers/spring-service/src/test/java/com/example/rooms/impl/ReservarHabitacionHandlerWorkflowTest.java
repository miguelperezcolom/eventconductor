package com.example.rooms.impl;

import static io.mateu.workflow.test.WorkflowAssertions.assertThat;

import io.mateu.workflow.test.EventConductorTest;
import io.mateu.workflow.test.WorkflowTestApplication;
import io.mateu.workflow.test.WorkflowTestRuntime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Runs src/test/resources/workflows/book-a-room.ec.yaml in memory with {@link ReservarHabitacionHandler} answering
 * task reservar-habitacion@1 for real (no mock): the step's input mapping feeds the generated record, and its
 * output mapping writes what the handler returned onto the process under the workflow's own names.
 */
@EventConductorTest(classes = {WorkflowTestApplication.class, ReservarHabitacionHandler.class},
        properties = "spring.autoconfigure.exclude=io.mateu.workflow.worker.kafka.WorkerKafkaAutoConfiguration")
class ReservarHabitacionHandlerWorkflowTest {

    @Test
    void the_room_is_held_and_the_price_reaches_the_process(WorkflowTestRuntime runtime) {
        var process = runtime.start("book-a-room", "B-1", Map.of(
                "roomType", "DOUBLE", "checkIn", "2027-05-01", "checkOut", "2027-05-04", "guests", 2, "extras", List.of("cot")));

        assertThat(process).isCompleted()
                .hasVariable("nights", "3")
                .hasVariable("amountDue", "360")
                .hasVariable("bookingReference");
    }

    @Test
    void a_room_type_the_hotel_does_not_have_fails_the_step_and_cancels_nothing(WorkflowTestRuntime runtime) {
        var process = runtime.start("book-a-room", "B-2", Map.of(
                "roomType", "PENTHOUSE", "checkIn", "2027-05-01", "checkOut", "2027-05-04", "guests", 2));

        assertThat(process).isFailed().hasNotPassedSteps("done");
    }
}
