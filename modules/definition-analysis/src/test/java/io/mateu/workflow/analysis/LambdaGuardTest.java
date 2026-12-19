package io.mateu.workflow.analysis;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The guard on its own, as the Maven plugin calls it: where a lambda may stand, and that an interpolated
 * string is refused. What the engine does with the refusal is tested beside {@code ExpressionGuard}.
 */
class LambdaGuardTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "map(items, i -> i.price)",
            "map(groups, g -> sum(g, i -> i.price))",
            "filter(items, (i) -> i.vip && i.price > threshold)",
            "count(items, i -> i.note == 'a -> b')",
            "'arrows -> in text' == x",
            "'a `quoted` word: ' + name",
            "a + b > 3",
    })
    void aLambdaPassedToALibraryFunctionIsAccepted(String expression) {
        assertThatCode(() -> LambdaGuard.check(expression, "test")).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "(x -> x)(1)",
            "(f -> f(f))(f -> f(f))",
            "[x -> 1]",
            "foo.bar(x -> 1)",
            "map(items, i -> (x -> x))",
            "map(items, f -> f(f))",
            "notALibraryFunction(items, i -> i)",
            "json:parse(x -> 1)",
            "function(x) { x }",
    })
    void aLambdaAnywhereElseIsRefused(String expression) {
        assertThatThrownBy(() -> LambdaGuard.check(expression, "test"))
                .isInstanceOf(LambdaGuard.MisplacedLambdaException.class)
                .hasMessageContaining("lambda");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "`total ${(x -> x)(1)}`",
            "`Hello ${name}`",
            "map(items, i -> `${i.name}: ${i.price}`)",
            "'a' + `${(f \\u002d> f(f))(f \\u002d> f(f))}`",
    })
    void anInterpolatedStringIsRefusedBecauseItCouldHideALambda(String expression) {
        assertThatThrownBy(() -> LambdaGuard.check(expression, "test"))
                .isInstanceOf(LambdaGuard.MisplacedLambdaException.class)
                .hasMessageContaining("interpolated string");
    }

    @Test
    void whatIsNotAnExpressionIsLeftToTheEnginesOwnParse() {
        assertThatCode(() -> LambdaGuard.check(null, "test")).doesNotThrowAnyException();
        assertThatCode(() -> LambdaGuard.check("x -> -> (", "test")).doesNotThrowAnyException();
    }
}
