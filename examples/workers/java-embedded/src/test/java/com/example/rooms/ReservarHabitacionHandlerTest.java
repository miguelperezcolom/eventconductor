package com.example.rooms;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.rooms.generated.ReservarHabitacionV1Input;
import com.example.rooms.generated.ReservarHabitacionV1Output;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.api.TaskRegistrationProvider;
import io.mateu.workflow.worker.api.TaskRegistry;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The registration the engine finds through ServiceLoader — no Spring — and the handler behind it. */
class ReservarHabitacionHandlerTest {

    @Test
    @SuppressWarnings("unchecked")
    void the_task_is_registered_without_spring_and_served() throws Exception {
        var registry = new TaskRegistry(TaskRegistrationProvider.loadAll(getClass().getClassLoader()));
        var registration = registry.lookup("reservar-habitacion@1");

        assertThat(registration).isNotNull();
        assertThat(registration.topic()).isEqualTo("reservas");
        assertThat(registration.inputType()).isEqualTo(ReservarHabitacionV1Input.class);

        var handler = (TaskHandler<ReservarHabitacionV1Input, ReservarHabitacionV1Output>) registration.handler();
        var output = handler.handle(new ReservarHabitacionV1Input("DOUBLE", LocalDate.parse("2027-05-01"),
                LocalDate.parse("2027-05-04"), 2L, List.of("cot")), null);

        assertThat(output.nights()).isEqualTo(3L);
        assertThat(output.total()).isEqualByComparingTo(new BigDecimal("360"));
        assertThat(output.reference()).matches("R-[0-9A-F]{8}");
    }
}
