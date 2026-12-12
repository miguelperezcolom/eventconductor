package io.mateu.workflow.worker.api;

import java.util.List;
import java.util.Map;

/** A plain-Java provider, listed in the test META-INF/services: no Spring anywhere. */
public class ServiceLoadedRegistrations implements TaskRegistrationProvider {

    @Override
    @SuppressWarnings({"unchecked", "rawtypes"})
    public List<TaskRegistration<?, ?>> registrations() {
        return List.of(new TaskRegistration<>("service-loaded", 1, "plain", (Class) Map.class, (Class) Map.class,
                (input, context) -> Map.of("ok", "yes")));
    }
}
