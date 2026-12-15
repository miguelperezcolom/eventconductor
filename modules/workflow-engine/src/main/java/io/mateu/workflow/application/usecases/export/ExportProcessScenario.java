package io.mateu.workflow.application.usecases.export;

import io.mateu.workflow.application.services.ProcessOperationsService;
import io.mateu.workflow.application.services.SensitiveVariableMasking;
import io.mateu.workflow.application.services.SensitiveVariableRevealService;
import io.mateu.workflow.application.usecases.process.operate.OperatorAudit;
import io.mateu.workflow.input.InputLimits;
import io.mateu.workflow.security.AuthorizationContext;
import io.mateu.workflow.security.FlowAuthorizationDeniedException;
import io.mateu.workflow.time.EngineClock;
import org.springframework.stereotype.Service;

/**
 * Exports a process as a test-kit scenario — so a process that went wrong in production becomes a regression test:
 * {@code GET /workflow/api/processes/{id}/scenario}, the MCP tool {@code exportProcessScenario} and the console's
 * "Export as test" all call this. See {@link ProcessScenarioBuilder} for what is reconstructed and how.
 *
 * <p>Who may export: whoever may read the process (the same flow authorization as every other read). Sensitive
 * variables (the definition's {@code sensitiveVariables}) are replaced with placeholders of the same shape; in clear
 * only with {@code includeSensitive}, for a caller holding one of {@code workflow.security.sensitive.reveal-roles}
 * and giving a reason — the same rule as revealing one value ({@link SensitiveVariableRevealService}). Such an export,
 * and a refused one, leaves an operator line in the process's log ({@code [export-scenario] …}).
 */
@Service
public class ExportProcessScenario {

    /** The operation's name in the audit line and the metric. */
    public static final String EXPORT_SCENARIO = "export-scenario";

    private final ProcessOperationsService processes;
    private final SensitiveVariableRevealService reveal;
    private final OperatorAudit audit;

    public ExportProcessScenario(ProcessOperationsService processes, SensitiveVariableRevealService reveal,
                                 OperatorAudit audit) {
        this.processes = processes;
        this.reveal = reveal;
        this.audit = audit;
    }

    /**
     * The scenario of process {@code processId}.
     *
     * @throws ProcessOperationsService.ProcessNotFoundException no such process
     * @throws FlowAuthorizationDeniedException the caller may not read it, or asked for sensitive values without a reveal role
     * @throws IllegalArgumentException         sensitive values asked for without a reason, or a malformed option
     */
    public ProcessScenario export(String processId, ProcessScenarioOptions options, AuthorizationContext caller) {
        options = options == null ? ProcessScenarioOptions.defaults() : options;
        var problems = io.mateu.workflow.analysis.SensitiveVariableRules.violations(options.mask(), "mask");
        if (!problems.isEmpty()) {
            throw new IllegalArgumentException(String.join("; ", problems));
        }
        var process = processes.get(processId, caller);
        if (options.includeSensitive()) {
            var reason = options.reason();
            if (reason == null || reason.isBlank()) {
                throw new IllegalArgumentException("A reason is required to export sensitive values in clear.");
            }
            InputLimits.checkText(reason, "an export's reason");
            var subject = caller == null ? null : caller.subject();
            var names = SensitiveVariableMasking.namesOf(process).patterns();
            if (!reveal.mayReveal(caller)) {
                audit.refused(processId, null, EXPORT_SCENARIO, subject, reason,
                        "sensitive values in clear: the caller holds none of the reveal roles"
                                + " (workflow.security.sensitive.reveal-roles)");
                throw new FlowAuthorizationDeniedException("Exporting sensitive values in clear needs one of the roles "
                        + (reveal.revealRoles().isEmpty() ? "configured in workflow.security.sensitive.reveal-roles (none is)"
                        : reveal.revealRoles()) + ".");
            }
            audit.performed(process, null, EXPORT_SCENARIO, subject, reason,
                    "exported as a test scenario with its sensitive values in clear" + (names.isEmpty() ? "" : " " + names));
        }
        var steps = processes.steps(processId, caller);
        var logs = processes.logs(processId, caller);
        return ProcessScenarioBuilder.build(process, steps, logs, options, EngineClock.now());
    }
}
