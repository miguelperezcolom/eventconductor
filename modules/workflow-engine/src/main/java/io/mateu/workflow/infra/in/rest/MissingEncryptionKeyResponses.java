package io.mateu.workflow.infra.in.rest;

import io.mateu.workflow.crypto.UnknownEncryptionKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * The answer about a process that cannot be opened because its encryption key is not configured: 503 naming the
 * key, since the same request works once it is, and not a 500 that says nothing.
 */
@RestControllerAdvice(basePackageClasses = MissingEncryptionKeyResponses.class)
public class MissingEncryptionKeyResponses {

    @ExceptionHandler(UnknownEncryptionKeyException.class)
    ProblemDetail missingKey(UnknownEncryptionKeyException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage());
    }
}
