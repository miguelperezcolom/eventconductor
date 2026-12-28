package io.mateu.workflow.application.services;

import io.mateu.workflow.crypto.VariableDecryptionException;
import io.mateu.workflow.expression.ExpressionGuard;
import org.apache.commons.jexl3.JexlException;

import java.util.LinkedHashSet;
import java.util.NoSuchElementException;

/**
 * Why a rule could not be evaluated, for the log and for the step that fails: the place in the expression and the
 * type of the failure, and the message when it is about the rule itself.
 */
public final class RuleFailures {

    private RuleFailures() {
    }

    public static String describe(Throwable failure) {
        if (failure instanceof RuleUnreadableException || failure instanceof SealedFactException
                || failure instanceof NoSuchElementException || failure instanceof VariableDecryptionException
                || failure instanceof DecisionTableEvaluator.MalformedDecisionTableException
                || failure instanceof ExpressionGuard.ExpressionRejectedException) {
            return failure.getMessage();
        }
        if (failure instanceof JexlException.Parsing || failure instanceof JexlException.Tokenization
                || failure instanceof JexlException.Variable || failure instanceof JexlException.Method
                || failure instanceof JexlException.Operator) {
            return failure.getMessage() + types(failure.getCause());
        }
        var where = failure instanceof JexlException jexl && jexl.getInfo() != null
                ? " at line " + jexl.getInfo().getLine() + ", column " + jexl.getInfo().getColumn() : "";
        return "An expression of the rule failed" + where + types(failure);
    }

    private static String types(Throwable failure) {
        var types = new LinkedHashSet<String>();
        for (var cause = failure; cause != null && types.size() < 5; cause = cause.getCause()) {
            types.add(cause.getClass().getSimpleName());
        }
        return types.isEmpty() ? "" : " (" + String.join(", ", types) + ")";
    }
}
