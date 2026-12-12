# rooms-spring-service

A standalone EventConductor task service. Run it with `./mvnw spring-boot:run` (or build an image with `./mvnw spring-boot:build-image`).

The task interfaces and their input/output types are generated at build time under `target/generated-sources` — you never edit them. Implement each interface as a Spring bean; the engine dispatches to it.

## Tasks to implement

### `ReservarHabitacionV1Task` — task `reservar-habitacion@1`
Hold a room of a type for a stay and return the booking reference and the price.

- **Input** (`ReservarHabitacionV1Input`): `roomType`: String, `checkIn`: LocalDate, `checkOut`: LocalDate, `guests`: Long, `extras`: List<String>
- **Output** (`ReservarHabitacionV1Output`): `reference`: String, `nights`: Long, `total`: BigDecimal, `confirmed`: Boolean
- **Errors**: throw one to fail the step — `NoAvailability` (NO_AVAILABILITY) — no room of that type is free for those dates; `TooManyGuests` (TOO_MANY_GUESTS) — more guests than the room type takes

## Your code

`src/main/java/com/example/rooms/impl/ReservarHabitacionHandler.java` implements the generated interface. Build with `mvn verify`: the interface and records are generated from `src/main/resources/tasks/reservar-habitacion.ectask.yaml`, and the test runs `src/test/resources/workflows/book-a-room.ec.yaml` in memory with your handler answering the task.

Run it next to an engine in Kafka mode: `KAFKA_BROKERS=localhost:9092 ./mvnw spring-boot:run`.
