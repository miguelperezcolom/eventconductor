package io.mateu.workflow.integration.credentials;

import org.springframework.http.HttpStatus;

final class CredentialProblems {

    static HttpStatus status(CredentialException e) {
        if (e instanceof CredentialException.NotFound) return HttpStatus.NOT_FOUND;
        if (e instanceof CredentialException.Invalid) return HttpStatus.BAD_REQUEST;
        if (e instanceof CredentialException.Conflict) return HttpStatus.CONFLICT;
        if (e instanceof CredentialException.StoreDisabled) return HttpStatus.SERVICE_UNAVAILABLE;
        return HttpStatus.INTERNAL_SERVER_ERROR;
    }

    private CredentialProblems() {
    }
}
