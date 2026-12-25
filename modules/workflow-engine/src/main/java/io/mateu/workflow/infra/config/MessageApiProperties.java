package io.mateu.workflow.infra.config;

import lombok.AccessLevel;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.function.BooleanSupplier;

@ConfigurationProperties(prefix = "workflow.message-api")
@Getter
@Setter
public class MessageApiProperties {

    /**
     * API key required in the X-Api-Key header of the engine's REST API (/workflow/api/**: messages,
     * events, triggers, schedules, sync invocations), compared in constant time.
     */
    private String apiKey;

    /**
     * Accept requests without credentials when no {@link #apiKey} is set and no Spring Security filter
     * chain covers the request. Off by default since 2.27.0: an engine reachable on a network
     * must not let anybody start processes, send messages or create schedules. Turn it on only for a
     * local or otherwise isolated deployment.
     */
    private boolean allowAnonymous;

    /**
     * Whether the application has a Spring Security filter chain — set by the engine at startup
     * ({@code EngineApiAccess}), not meant to be configured. A request one of them covers has already
     * passed the application's own authentication, so no key is required.
     */
    private boolean securedByFilterChain;

    /** Whether a filter chain covers the request being served: a chain may match only some paths. */
    @Getter(AccessLevel.NONE)
    @Setter(AccessLevel.NONE)
    private BooleanSupplier filterChainCoverage = () -> true;

    /** Set by the engine at startup, with {@link #securedByFilterChain}; not a setter, so it is no property. */
    public void filterChainCoverage(BooleanSupplier coverage) {
        this.filterChainCoverage = coverage;
    }

    /** Whether the request being served passed one of the application's filter chains. */
    public boolean requestPassedFilterChain() {
        return securedByFilterChain && filterChainCoverage.getAsBoolean();
    }
}
