package io.mateu.workflow.expression;

import io.mateu.workflow.template.Templates;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class LambdaGuardTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "map(items, i -> i.price)",
            "sum(items, i -> i.price * i.qty)",
            "map(groups, g -> sum(g, i -> i.price))",
            "filter(items, (i) -> i.vip && i.price > threshold)",
            "count(items, i -> i.note == 'a -> b')",
            "a + b > 3",
            "'arrows -> in text' == x",
    })
    void accepts(String expression) {
        assertThatCode(() -> ExpressionGuard.check(expression, "test")).doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "(x -> x)(1)",
            "(f -> f(f))(f -> f(f))",
            "[x -> 1]",
            "{'f': x -> 1}",
            "foo.bar(x -> 1)",
            "map(items, i -> (x -> x))",
            "map(items, f -> f(f))",
            "notALibraryFunction(items, i -> i)",
            "json:parse(x -> 1)",
            "function(x) { x }",
    })
    void refuses(String expression) {
        assertThatThrownBy(() -> ExpressionGuard.check(expression, "test"))
                .isInstanceOf(ExpressionGuard.ExpressionRejectedException.class)
                .hasMessageContaining("lambda");
    }

    /**
     * An interpolated string is parsed when it is evaluated, so a lambda inside one never met the guard and could
     * call itself: exponential time at bounded stack depth, the very thing the guard exists to refuse.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "`${((f, n) -> n == 0 ? 1 : f(f, n - 1) + f(f, n - 1))((f, n) -> n == 0 ? 1 : f(f, n - 1) + f(f, n - 1), 40)}`",
            "`total ${(x -> x)(1)}`",
            "`#{(x -> x)(1)}`",
            "`${sum(items, i -> i.price)}`",
            "'a' + `${(f \\u002d> f(f))(f \\u002d> f(f))}`",
            "map(items, i -> `${i.name}: ${i.price}`)",
            "`Hello ${name}`",
    })
    void refusesAnInterpolatedStringWhichCouldHideALambda(String expression) {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
                assertThatThrownBy(() -> Templates.render("${" + expression + "}", Map.of("items", java.util.List.of())))
                        .isInstanceOf(Templates.TemplateException.class)
                        .hasMessageContaining("interpolated string"));
        assertThat(Templates.expressionProblems(expression, "test")).isNotEmpty();
    }

    @Test
    void aBackquoteInsideOrdinaryTextIsJustACharacter() {
        assertThat(Templates.render("${'a `quoted` word: ' + name}", Map.of("name", "Ada"))).isEqualTo("a `quoted` word: Ada");
        assertThat(Templates.render("${count(filter(items, i -> i != '`'))}", Map.of("items", "[\"`\", \"x\"]"))).isEqualTo(1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"x => x", "((x) => x + 1)(2)", "map(items, function(i) { i })(1)"})
    void theOtherLambdaSyntaxesDoNotParseAtAll(String expression) {
        assertThat(Templates.expressionProblems(expression, "test")).isNotEmpty();
    }

    @Test
    void theExponentialSelfCallCannotBeWrittenSoItCannotHangATemplate() {
        // Without the guard this runs in exponential time at bounded stack depth; with it, it is a
        // refusal before anything is evaluated.
        assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                assertThatThrownBy(() -> Templates.render("${(f -> f(f) + f(f))(f -> f(f) + f(f))}", Map.of()))
                        .isInstanceOf(Templates.TemplateException.class));
    }

    @Test
    void templatesReportAMisplacedLambdaAtValidation() {
        assertThat(Templates.problems(Map.of("t", "${(x -> x)(1)}"), "step 'shape' set")).singleElement()
                .asString().contains("step 'shape' set.t").contains("library function");
        assertThat(Templates.problems(Map.of("t", "${sum(items, i -> i.price)}"), "step 'shape' set")).isEmpty();
    }
}
