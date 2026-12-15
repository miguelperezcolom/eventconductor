package io.mateu.workflow.infra.in.mcp;

import io.mateu.workflow.application.usecases.export.ExportProcessScenario;
import io.mateu.workflow.application.usecases.export.ProcessScenarioOptions;
import io.mateu.workflow.mcp.McpSystemContext;
import io.mateu.workflow.mcp.McpTools;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.CallerResolver;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * A process as a test scenario, as an MCP tool — the same {@link ExportProcessScenario} the REST API
 * ({@code GET /workflow/api/processes/{id}/scenario}) and the console's "Export as test" use, so the same
 * placeholders for sensitive values and the same rule (reveal role, reason, audit) to export them in clear. A refusal
 * comes back as a sentence saying why.
 */
@Component
public class ProcessScenarioMcpTools implements McpTools, McpSystemContext {

    private final ExportProcessScenario export;

    @Autowired(required = false)
    ObjectProvider<CallerResolver> callerResolver;

    public ProcessScenarioMcpTools(ExportProcessScenario export) {
        this.export = export;
    }

    @Override
    public String getSystemContext() {
        return """
                Exportar un proceso como test: exportProcessScenario devuelve un escenario del kit de tests (workflow-test, @ScenarioSource) con lo que respondió cada tarea, llamada HTTP, modelo o agente (fallos y reintentos incluidos), los formularios y mensajes, los avances de reloj y cómo terminó. Sirve para convertir un proceso que falló en producción en un test de regresión: guárdalo en src/test/scenarios del proyecto. Las variables sensibles salen como marcadores; includeSensitive solo con rol de revelado y reason, y queda auditado — no lo pidas si el usuario no lo pide expresamente.
                """;
    }

    @Tool(description = "Export a workflow process as a test scenario of the test kit (workflow-test, @ScenarioSource):"
            + " its start variables, what each task, HTTP call, model call and agent answered in order (failures and"
            + " retries included), the forms completed and messages received, the clock moves of its timers, backoffs and"
            + " timeouts, and how it ended (or where it waits). Turns a process that went wrong into a regression test:"
            + " save the result under the project's src/test/scenarios. Sensitive variables come out as placeholders;"
            + " includeSensitive=true exports them in clear, needs a reveal role and a reason, and is audited.")
    public String exportProcessScenario(
            String processId,
            @ToolParam(required = false, description = "yaml (default) or json") String format,
            @ToolParam(required = false, description = "More variables to mask, names or globs, comma-separated (card*,*Token)") String mask,
            @ToolParam(required = false, description = "Which final variables expect asserts: none, changed (default) or all") String expectVariables,
            @ToolParam(required = false, description = "Exactly these final variables in expect, comma-separated") String variables,
            @ToolParam(required = false, description = "Answer RULE steps instead of running the rules in the test") Boolean stubRules,
            @ToolParam(required = false, description = "Sensitive values in clear — only when the user explicitly asks; needs a reveal role") Boolean includeSensitive,
            @ToolParam(required = false, description = "Why the sensitive values are needed — mandatory with includeSensitive, audited") String reason) {
        try {
            var options = new ProcessScenarioOptions(Boolean.TRUE.equals(includeSensitive), reason,
                    ProcessScenarioOptions.list(mask), ProcessScenarioOptions.ExpectVariables.of(expectVariables),
                    ProcessScenarioOptions.list(variables), Boolean.TRUE.equals(stubRules));
            var scenario = export.export(processId, options, caller());
            return "json".equalsIgnoreCase(format == null ? "" : format.strip()) ? scenario.toJson() : scenario.toYaml();
        } catch (RuntimeException e) {
            return "Refused: " + e.getMessage();
        }
    }

    private AuthorizationContext caller() {
        var resolver = callerResolver == null ? null : callerResolver.getIfAvailable();
        return resolver == null ? null : resolver.current();
    }
}
