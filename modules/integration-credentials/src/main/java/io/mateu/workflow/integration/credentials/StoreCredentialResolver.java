package io.mateu.workflow.integration.credentials;

import io.mateu.workflow.worker.api.credentials.CredentialAccess;
import io.mateu.workflow.worker.api.credentials.CredentialResolver;

/** The in-process resolver: an HTTP worker beside the engine reads the store directly. */
public final class StoreCredentialResolver implements CredentialResolver {

    private final CredentialService service;

    public StoreCredentialResolver(CredentialService service) {
        this.service = service;
    }

    @Override
    public CredentialAccess access(String name) {
        return service.access(name);
    }
}
