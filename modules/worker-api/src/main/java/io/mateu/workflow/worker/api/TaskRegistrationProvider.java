package io.mateu.workflow.worker.api;

import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;

/**
 * Task registrations contributed without Spring: a class with a no-argument constructor, listed in
 * {@code META-INF/services/io.mateu.workflow.worker.api.TaskRegistrationProvider}, whose registrations
 * join the {@link TaskRegistry} next to the {@link TaskRegistration} beans. It is how a handler written as
 * plain Java — no annotations, no bean — runs in an application that embeds the engine
 * ({@code worker-embedded}) or uses the Kafka worker: the generated "plain embedded" worker writes one.
 */
public interface TaskRegistrationProvider {

    List<TaskRegistration<?, ?>> registrations();

    /** Every provider the class loader lists, in the order it lists them. */
    static List<TaskRegistration<?, ?>> loadAll(ClassLoader classLoader) {
        var all = new ArrayList<TaskRegistration<?, ?>>();
        for (var provider : ServiceLoader.load(TaskRegistrationProvider.class, classLoader)) {
            all.addAll(provider.registrations());
        }
        return all;
    }
}
