package io.mateu.workflow.infra.in.ui.pages;

import io.mateu.uidl.UserFacingException;
import io.mateu.uidl.interfaces.CrudStore;
import io.mateu.workflow.application.out.RuleRepository;
import io.mateu.workflow.application.services.RuleJsonMapper;
import io.mateu.workflow.application.services.RuleValidator;
import io.mateu.workflow.application.services.RuleValidator.RuleValidationException;
import io.mateu.workflow.application.usecases.deleterule.DeleteRuleCommand;
import io.mateu.workflow.application.usecases.deleterule.DeleteRuleUseCase;
import io.mateu.workflow.application.usecases.saverule.SaveRuleCommand;
import io.mateu.workflow.application.usecases.saverule.SaveRuleUseCase;
import io.mateu.workflow.domain.Rule;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Optional;

/**
 * Adapts the framework-free RuleRepository port to the Mateu CrudStore
 * the UI expects, mapping rules to RuleRow views. Saving parses the definition
 * text and goes through the save use case (validation + publication included).
 */
@Service
@RequiredArgsConstructor
public class RuleRowsRepository implements CrudStore<RuleRow> {

    private final RuleRepository ruleRepository;
    private final RuleJsonMapper ruleJsonMapper;
    private final SaveRuleUseCase saveRuleUseCase;
    private final DeleteRuleUseCase deleteRuleUseCase;
    private final RuleValidator ruleValidator;

    @Override
    public Optional<RuleRow> findById(String id) {
        return ruleRepository.findById(id).map(this::toRow);
    }

    @Override
    public String save(RuleRow row) {
        try {
            return saveRuleUseCase.handle(new SaveRuleCommand(ruleJsonMapper.toRule(row.definition())));
        } catch (IllegalArgumentException | RuleValidationException e) {
            // What is wrong with the text just typed is for its author to read.
            throw new UserFacingException("The rule is not valid", reason(e), e);
        }
    }

    /** The deepest cause's words, without the lines Jackson adds about where in its source it was. */
    private static String reason(Throwable e) {
        var cause = e;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        var message = cause.getMessage() == null ? e.getMessage() : cause.getMessage();
        var source = message.indexOf("\n at [Source");
        return source < 0 ? message : message.substring(0, source);
    }

    @Override
    public List<RuleRow> findAll() {
        return ruleRepository.findAll().stream().map(this::toRow).toList();
    }

    @Override
    public void deleteAllById(List<String> ids) {
        ids.forEach(id -> deleteRuleUseCase.handle(new DeleteRuleCommand(id)));
    }

    private RuleRow toRow(Rule rule) {
        return new RuleRow(rule.id(), rule.name(),
                rule.type() != null ? rule.type().label() : null,
                rule.version(), ruleJsonMapper.toJson(rule), String.join("\n", ruleValidator.warnings(rule)));
    }
}
