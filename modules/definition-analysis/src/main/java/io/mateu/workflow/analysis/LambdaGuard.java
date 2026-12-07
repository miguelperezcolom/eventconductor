package io.mateu.workflow.analysis;

import org.apache.commons.jexl3.JexlFeatures;
import org.apache.commons.jexl3.parser.ASTArguments;
import org.apache.commons.jexl3.parser.ASTFunctionNode;
import org.apache.commons.jexl3.parser.ASTIdentifier;
import org.apache.commons.jexl3.parser.ASTJexlLambda;
import org.apache.commons.jexl3.parser.ASTJexlScript;
import org.apache.commons.jexl3.parser.ASTNamespaceIdentifier;
import org.apache.commons.jexl3.parser.JexlNode;
import org.apache.commons.jexl3.parser.Parser;

/**
 * Lambdas are allowed in an expression <em>only as an argument of a library function</em>
 * ({@link FunctionLibrary#NAMES}): {@code sum(items, i -> i.price)} passes, while
 * {@code (x -> x)(1)}, {@code [x -> 1]}, {@code obj.method(x -> 1)}, a lambda returned from a lambda
 * and a {@code function(x) {…}} literal are refused.
 *
 * <p><b>Why.</b> The sandbox kept lambdas out because a lambda that can call itself — or be called by
 * one — is how a loop-free grammar loops again: {@code (f -> f(f) + f(f))(f -> f(f) + f(f))} runs in
 * exponential time at bounded stack depth, which no size limit or stack-overflow catch stops. Kept as
 * arguments of the library, a lambda is only ever called by Java code, once per item of a list the
 * expression was given, and never becomes a value the expression can hold, store or call: the library
 * never hands a function back. So {@code map}, {@code filter}, {@code groupBy} and the rest stay linear
 * in their input.
 *
 * <p>The check walks JEXL's own parse tree rather than the text, so a lambda cannot be hidden inside
 * what a text scan would take for a string or a regex literal. It runs only when the source could hold
 * a lambda at all ({@code ->}, {@code =>} or {@code function}), so ordinary guards on the hot path pay
 * for one {@code indexOf}. Shared by the engine ({@code ExpressionGuard}) and the Maven plugin, so a
 * definition is refused at build time for exactly what the engine would refuse at import.
 */
public final class LambdaGuard {

    private static final JexlFeatures PARSE_FEATURES = new JexlFeatures()
            .loops(false).lambda(true).newInstance(false).script(false)
            .annotation(false).pragma(false).sideEffectGlobal(false).sideEffect(false);

    private LambdaGuard() {
    }

    /**
     * Refuses a lambda anywhere but as a direct argument of a library function.
     *
     * @param expression the expression source; null passes
     * @param what       what the expression is, for the message
     * @throws MisplacedLambdaException if a lambda is misplaced
     */
    public static void check(String expression, String what) {
        if (expression == null || !mayHoldALambda(expression)) {
            return;
        }
        ASTJexlScript tree;
        try {
            tree = new Parser(";").parse(null, PARSE_FEATURES, expression, null);
        } catch (RuntimeException unparseable) {
            // Not this guard's call: the engine's own parse reports it, with its own message.
            return;
        }
        if (tree instanceof ASTJexlLambda) {
            // The whole expression is a function literal: `function(x) {…}`.
            throw refused(what, "is a function literal");
        }
        walk(tree, what);
    }

    private static boolean mayHoldALambda(String expression) {
        return expression.contains("->") || expression.contains("=>") || expression.contains("function");
    }

    private static void walk(JexlNode node, String what) {
        for (int i = 0; i < node.jjtGetNumChildren(); i++) {
            var child = node.jjtGetChild(i);
            if (child instanceof ASTJexlLambda && !isLibraryArgument(child)) {
                throw refused(what, "has a lambda outside the argument list of a library function");
            }
            if (child instanceof ASTFunctionNode call && callsALocal(call)) {
                throw refused(what, "calls a lambda parameter as a function");
            }
            walk(child, what);
        }
    }

    /** {@code f(x)} where {@code f} is a lambda's parameter: never needed, since the library hands lambdas only data. */
    private static boolean callsALocal(ASTFunctionNode call) {
        return call.jjtGetNumChildren() > 0 && call.jjtGetChild(0) instanceof ASTIdentifier callee
                && !(callee instanceof ASTNamespaceIdentifier) && callee.getSymbol() >= 0;
    }

    private static boolean isLibraryArgument(JexlNode lambda) {
        var arguments = lambda.jjtGetParent();
        if (!(arguments instanceof ASTArguments)) {
            return false;
        }
        var call = arguments.jjtGetParent();
        if (!(call instanceof ASTFunctionNode) || call.jjtGetNumChildren() < 2 || call.jjtGetChild(1) != arguments) {
            return false;
        }
        var callee = call.jjtGetChild(0);
        return callee instanceof ASTIdentifier identifier
                && !(identifier instanceof ASTNamespaceIdentifier)
                && identifier.getSymbol() < 0
                && FunctionLibrary.NAMES.contains(identifier.getName());
    }

    /** A lambda where the sandbox does not allow one. */
    public static final class MisplacedLambdaException extends IllegalArgumentException {
        public MisplacedLambdaException(String message) {
            super(message);
        }
    }

    private static MisplacedLambdaException refused(String what, String why) {
        return new MisplacedLambdaException(
                what + " expression " + why + "; a lambda (x -> …) may only be passed to a library function"
                        + " such as map, filter, sum or groupBy");
    }
}
