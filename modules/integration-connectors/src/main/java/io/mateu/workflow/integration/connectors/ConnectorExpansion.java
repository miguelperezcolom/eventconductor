package io.mateu.workflow.integration.connectors;

import io.mateu.workflow.analysis.ConnectorRules;
import io.mateu.workflow.domain.aggregates.HttpCall;

/** The connector step expansion, for the modules that expand through a connector they build (openapi:). */
public final class ConnectorExpansion {

    private ConnectorExpansion() {
    }

    /** {@code http} expanded into the request {@code operation} of {@code connector} stands for. */
    public static HttpCall expanded(HttpCall http, Connector connector, ConnectorRules.Reference reference,
                                    Connector.Operation operation) {
        return ConnectorResolver.expanded(http, connector, reference, operation);
    }
}
