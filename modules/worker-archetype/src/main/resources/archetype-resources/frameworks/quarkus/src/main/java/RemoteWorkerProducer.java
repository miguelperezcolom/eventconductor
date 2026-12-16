package ${package};

import io.mateu.workflow.worker.api.TaskRegistration;
import io.mateu.workflow.worker.remote.RemoteWorker;
import io.mateu.workflow.worker.remote.RemoteWorkers;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Instance;
import jakarta.enterprise.inject.Produces;
import jakarta.inject.Singleton;
import org.eclipse.microprofile.config.ConfigProvider;

import java.util.HashMap;
import java.util.Map;

/** The remote worker, from eventconductor.worker.remote.* (application.properties) and the TaskRegistration beans. */
@ApplicationScoped
public class RemoteWorkerProducer {

    @Produces
    @Singleton
    RemoteWorker remoteWorker(@Any Instance<TaskRegistration<?, ?>> registrations) {
        return RemoteWorkers.builder()
                .config(configuration())
                .registrations(registrations.stream().toList())
                .build();
    }

    private static Map<String, String> configuration() {
        var config = ConfigProvider.getConfig();
        var settings = new HashMap<String, String>();
        for (var name : config.getPropertyNames()) {
            if (name.startsWith("eventconductor.worker.")) {
                config.getOptionalValue(name, String.class).ifPresent(value -> settings.put(name, value));
            }
        }
        return settings;
    }
}
