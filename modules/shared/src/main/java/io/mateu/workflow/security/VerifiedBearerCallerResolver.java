package io.mateu.workflow.security;

import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;

/**
 * The caller whose bearer token the engine verified itself on this request (see the engine's
 * {@code BearerTokenVerificationFilter}, {@code workflow.security.jwt.*}). Verified here, so it ranks with an
 * identity the application authenticated, above a forwarded token nobody checked.
 */
public class VerifiedBearerCallerResolver implements CallerResolver {

    /** The request attribute the verifying filter leaves the caller in. */
    public static final String ATTRIBUTE = VerifiedBearerCallerResolver.class.getName() + ".caller";

    @Override
    public AuthorizationContext current() {
        return verifiedCaller();
    }

    /** The verified caller of the current request; null when none was verified (or there is no request). */
    public static AuthorizationContext verifiedCaller() {
        try {
            var attributes = RequestContextHolder.getRequestAttributes();
            var value = attributes == null ? null : attributes.getAttribute(ATTRIBUTE, RequestAttributes.SCOPE_REQUEST);
            return value instanceof AuthorizationContext caller ? caller : null;
        } catch (RuntimeException e) {
            return null;
        }
    }
}
