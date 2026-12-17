package io.mateu.workflow.security;

import java.util.List;

/**
 * The resolvers in order of how much the answer can be trusted: the first one that recognises the
 * caller wins.
 *
 * <p>Order is the whole point. An identity this application authenticated itself outranks one it
 * was handed in a header, so turning on {@code trust-forwarded-token} for the gateway case cannot
 * quietly override a real login — and a request carrying both is answered by the one that was
 * verified.
 */
public class CallerResolvers implements CallerResolver {

    private final List<CallerResolver> delegates;
    /** The claims a caller keeps beyond subject, roles and scopes ({@code workflow.security.context.claims}). */
    private final List<String> allowedClaims;

    public CallerResolvers(List<CallerResolver> delegates) {
        this(delegates, List.of());
    }

    /**
     * @param allowedClaims the only claims a resolved caller carries on: the rest are dropped here, at the door,
     *                      so they never reach a creation request on a topic, the outbox or a process
     */
    public CallerResolvers(List<CallerResolver> delegates, List<String> allowedClaims) {
        this.delegates = delegates == null ? List.of() : List.copyOf(delegates);
        this.allowedClaims = allowedClaims == null ? List.of() : allowedClaims.stream()
                .filter(name -> name != null && !name.isBlank()).map(String::strip).toList();
    }

    @Override
    public AuthorizationContext current() {
        for (var delegate : delegates) {
            var caller = delegate.current();
            if (caller != null) {
                if (caller.claims().isEmpty()) return caller;
                return new AuthorizationContext(caller.subject(), caller.scopes(), caller.roles(),
                        Initiator.allowed(caller.claims(), allowedClaims));
            }
        }
        return null;
    }
}
