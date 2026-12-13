package com.example.rooms.impl;

import com.example.rooms.reservas.ReservarHabitacionV1Input;
import com.example.rooms.reservas.ReservarHabitacionV1Output;
import com.example.rooms.reservas.ReservarHabitacionV1Task;
import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.zip.CRC32;
import org.springframework.stereotype.Component;

/**
 * Serves task reservar-habitacion@1: prices the stay and holds the room. A Spring bean; the generated auto-configuration registers it. Idempotent — the reference is
 * derived from the request, so a redelivered task holds the same room under the same reference.
 */
@Component
public class ReservarHabitacionHandler implements ReservarHabitacionV1Task {

    /** Nightly rate and how many guests each room type takes. */
    private static final Map<String, BigDecimal> RATES = Map.of(
            "STANDARD", new BigDecimal("90"), "DOUBLE", new BigDecimal("120"), "SUITE", new BigDecimal("250"));
    private static final Map<String, Integer> CAPACITY = Map.of("STANDARD", 2, "DOUBLE", 3, "SUITE", 4);

    @Override
    public ReservarHabitacionV1Output handle(ReservarHabitacionV1Input input, TaskContext context) {
        var type = input.roomType().toUpperCase();
        if (!RATES.containsKey(type)) {
            throw new NoAvailability("no " + input.roomType() + " rooms in this hotel");
        }
        if (input.guests() > CAPACITY.get(type)) {
            throw new TooManyGuests(type + " takes at most " + CAPACITY.get(type) + " guests");
        }
        var nights = ChronoUnit.DAYS.between(input.checkIn(), input.checkOut());
        if (nights < 1) {
            throw new TaskFailure("INVALID_DATES", "check-out must be after check-in", false);
        }
        var total = RATES.get(type).multiply(BigDecimal.valueOf(nights));
        return new ReservarHabitacionV1Output(reference(type, input), nights, total, true);
    }

    static String reference(String type, ReservarHabitacionV1Input input) {
        var crc = new CRC32();
        crc.update((type + "|" + input.checkIn() + "|" + input.checkOut() + "|" + input.guests()).getBytes(StandardCharsets.UTF_8));
        return String.format("R-%08X", crc.getValue());
    }
}
