package io.mateu.workflow.infra.in.rest;

import io.mateu.workflow.application.services.NamespaceAccess;
import io.mateu.workflow.infra.config.HttpWorkersProperties;
import io.mateu.workflow.infra.config.MessageApiProperties;
import io.mateu.workflow.security.CallerResolver;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * Who may use the worker endpoints: a worker credential ({@code workflow.workers.http.api-keys}), or whatever
 * the rest of the engine API accepts — with one exception under namespace isolation.
 *
 * <p>A worker is handed the tasks of a topic whatever workflow they belong to — their variables, the
 * identity of who started the process — and answers them. A caller the engine identified and granted only
 * some namespaces is therefore not a worker: served here, it would read and complete the work of the
 * namespaces it cannot see. It is refused; a worker credential, the engine's api key and a caller granted
 * {@code namespace:*} are served as before.
 */
public final class WorkerDoor {

    static final String LIMITED = "The worker API hands out the tasks of every namespace: use a worker credential"
            + " (workflow.workers.http.api-keys), or a caller granted namespace:*.";

    private WorkerDoor() {
    }

    public static void authorize(HttpWorkersProperties workers, MessageApiProperties api, String apiKey,
                                 ObjectProvider<CallerResolver> callers, ObjectProvider<NamespaceAccess> namespaces) {
        if (workers != null && workers.workerCredential(apiKey) != null) {
            return;
        }
        EngineApiAccess.verify(api, apiKey);
        var access = namespaces == null ? null : namespaces.getIfAvailable();
        if (access == null || !access.policy().enabled()) {
            return;
        }
        var resolver = callers == null ? null : callers.getIfAvailable();
        var caller = resolver == null ? null : resolver.current();
        if (caller != null && access.policy().visibleNamespaces(caller).isPresent()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, LIMITED);
        }
    }
}
