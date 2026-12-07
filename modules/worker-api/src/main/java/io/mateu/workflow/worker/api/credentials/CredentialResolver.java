package io.mateu.workflow.worker.api.credentials;

/**
 * Where a worker gets a <em>credential</em> a definition names ({@code auth: { credential: google-acme }})
 * at the moment of a call. The port the integration layer implements: in-process by the credential store
 * ({@code integration-credentials}) when the worker runs beside the engine, over the engine's internal
 * endpoint when it runs on its own (kafka mode).
 *
 * <p>What comes back is <b>headers-ready material</b> only — an access token, a basic pair, an API key —
 * never a refresh token or a client secret, so a worker holds nothing that outlives the call.
 */
public interface CredentialResolver {

    /**
     * The material for {@code name}, ready to put on a request.
     *
     * @throws CredentialUnavailableException when there is no such credential, it is disabled, it needs
     *                                        re-authorisation, or the store cannot be reached
     */
    CredentialAccess access(String name);
}
