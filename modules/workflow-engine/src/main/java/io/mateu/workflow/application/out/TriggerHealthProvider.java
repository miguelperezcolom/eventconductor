package io.mateu.workflow.application.out;

import java.util.Optional;

/**
 * How a trigger that runs on its own — a polling trigger — is doing, for the Events page, its REST and MCP
 * listings. Implemented by the module that runs such triggers ({@code integration-polling}); without one, a
 * trigger has no health to show. The engine only displays it.
 */
public interface TriggerHealthProvider {

    /**
     * @param failing  whether it is failing beyond its threshold — an incident: shown as such on the Events page
     * @param summary  one line for an operator: when it last ran and how, when it runs next, the last error
     */
    record TriggerHealth(boolean failing, String summary) {
    }

    /** The health of one trigger, or empty when this provider does not run it. */
    Optional<TriggerHealth> health(String workflowId, String triggerId);
}
