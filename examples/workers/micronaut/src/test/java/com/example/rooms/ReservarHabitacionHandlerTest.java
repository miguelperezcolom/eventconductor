package com.example.rooms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.rooms.generated.ReservarHabitacionV1Binding;
import com.example.rooms.generated.ReservarHabitacionV1Task;
import io.micronaut.test.extensions.junit5.annotation.MicronautTest;
import jakarta.inject.Inject;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The handler through the generated binding: the variables as the engine sends them (text) in, variables out. */
@MicronautTest
class ReservarHabitacionHandlerTest {

    @Inject
    ReservarHabitacionV1Task handler;

    @Test
    void holds_the_room_and_prices_the_stay() throws Exception {
        Map<String, String> output = ReservarHabitacionV1Binding.serve(handler, Map.of(
                "roomType", "DOUBLE", "checkIn", "2027-05-01", "checkOut", "2027-05-04", "guests", "2",
                "extras", "[\"cot\"]", "unrelated", "ignored"));

        assertThat(output).containsEntry("nights", "3").containsEntry("total", "360").containsEntry("confirmed", "true");
        assertThat(output.get("reference")).matches("R-[0-9A-F]{8}");
    }

    @Test
    void the_same_request_gets_the_same_reference() throws Exception {
        var request = Map.of("roomType", "SUITE", "checkIn", "2027-08-10", "checkOut", "2027-08-12", "guests", "4");

        assertThat(ReservarHabitacionV1Binding.serve(handler, request).get("reference"))
                .isEqualTo(ReservarHabitacionV1Binding.serve(handler, request).get("reference"));
    }

    @Test
    void too_many_guests_is_a_business_error() {
        var request = Map.of("roomType", "STANDARD", "checkIn", "2027-05-01", "checkOut", "2027-05-02", "guests", "3");

        assertThatThrownBy(() -> ReservarHabitacionV1Binding.serve(handler, request))
                .isInstanceOf(ReservarHabitacionV1Task.TooManyGuests.class)
                .hasMessageContaining("at most 2");
    }
}
