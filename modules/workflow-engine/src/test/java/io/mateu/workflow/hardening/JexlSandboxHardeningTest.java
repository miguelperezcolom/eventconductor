package io.mateu.workflow.hardening;

import io.mateu.workflow.application.services.JEXLEvaluator;
import io.mateu.workflow.expression.ExpressionGuard;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * HARD-JEXL-01..07 — what a hostile expression cannot do.
 *
 * <p>Every expression the engine evaluates is untrusted input: a workflow definition arrives from a
 * git import or from the definition editor, and its guards, link conditions and correlation
 * expressions all run inside the orchestration thread that owns a process. This pins the four ways
 * such an expression could hurt the engine — reaching out of the sandbox, spinning forever,
 * rewriting the state it is reading, and exhausting the stack — and, just as importantly, pins that
 * an expression a person would actually write still evaluates.
 */
class JexlSandboxHardeningTest {

    private static final Map<String, Object> FACTS = Map.of(
            "amount", 250,
            "country", "ES",
            "name", "hello",
            "items", List.of(1, 2, 3));

    /**
     * HARD-JEXL-01. Reflection is the road to RCE, and RESTRICTED closes it. It closes it by
     * returning null rather than by throwing, so assert on the value: what must never happen is a
     * {@code Class} or a {@code Runtime} coming back for the next term to call a method on.
     */
    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {
            "''.getClass().forName('java.lang.Runtime')",
            "''.getClass().getClassLoader()",
            "''.class.forName('java.lang.System').getProperty('user.home')",
            "''.class.newInstance()",
            "''.class.getResource('/')",
    })
    void reflectionNeverYieldsSomethingToCallAMethodOn(String exploit) {
        Object result = evaluateOrNull(exploit);

        assertThat(result)
                .as("the sandbox must not hand a hostile guard a live object: %s", exploit)
                .satisfiesAnyOf(
                        r -> assertThat(r).isNull(),
                        r -> assertThat(r).isNotInstanceOfAny(Class.class, ClassLoader.class, Runtime.class));
    }

    /**
     * HARD-JEXL-02. A guard cannot loop, so it cannot spin: there is no expression that keeps an
     * orchestration thread busy, which is what makes evaluating one on that thread safe at all.
     */
    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {
            "while(true){}",
            "for(i : [1,2,3]) { }",
            "var s = 0; while(true) { s = s + 1 }; s",
            "var f = function(n) { f(n + 1) }; f(1)",
    })
    void aGuardCannotLoopOrRecurse(String spin) {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
                assertThatThrownBy(() -> JEXLEvaluator.eval(spin, FACTS))
                        .as("a loop must be refused at parse time: %s", spin)
                        .isInstanceOf(Exception.class));
    }

    /** HARD-JEXL-03. A guard reads the process; it must not be able to rewrite it. */
    @Test
    void aGuardCannotAssignToTheProcessVariablesItReads() {
        assertThatThrownBy(() -> JEXLEvaluator.eval("amount = 0", FACTS))
                .isInstanceOf(Exception.class);
        assertThat(FACTS.get("amount")).isEqualTo(250);
    }

    /** HARD-JEXL-04. No instantiation, so no reaching a class the permissions would have allowed. */
    @Test
    void aGuardCannotInstantiateAnything() {
        assertThatThrownBy(() -> JEXLEvaluator.eval("new('java.io.File', '/etc/passwd')", FACTS))
                .isInstanceOf(Exception.class);
    }

    /**
     * HARD-JEXL-05. The one that used to unwind the thread. A few thousand brackets overflow JEXL's
     * recursive-descent parser, and a StackOverflowError is an Error: it went straight through every
     * fail-closed {@code catch (Exception)} around a guard evaluation and took out the orchestration
     * thread — the Kafka consumer, the timer scheduler — rather than failing the one bad step.
     */
    @Test
    void anOverNestedExpressionFailsAsAnExceptionRatherThanUnwindingTheThread() {
        int deep = ExpressionGuard.MAX_NESTING * 100;
        var bomb = "(".repeat(deep) + "amount > 0" + ")".repeat(deep);

        assertTimeoutPreemptively(Duration.ofSeconds(10), () ->
                assertThatThrownBy(() -> JEXLEvaluator.eval(bomb, FACTS))
                        .isInstanceOf(Exception.class)
                        .isNotInstanceOf(Error.class));
    }

    /** HARD-JEXL-06. Same for sheer length, which the parser would otherwise happily chew through. */
    @Test
    void anOversizedExpressionIsRefusedBeforeItIsParsed() {
        var huge = "amount > 0" + " || amount > 0".repeat(ExpressionGuard.MAX_LENGTH);

        assertThatThrownBy(() -> JEXLEvaluator.eval(huge, FACTS))
                .isInstanceOf(ExpressionGuard.ExpressionRejectedException.class)
                .hasMessageContaining("character limit");
    }

    /**
     * HARD-JEXL-07. The other half of the contract, and the reason the denial list is written the
     * way it is: hardening that broke the expressions definitions actually contain would be a
     * regression dressed as a fix.
     */
    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {
            "amount > 100",
            "amount > 100 && country == 'ES'",
            "country == 'ES' || country == 'PT'",
            "name.startsWith('he')",
            "name.length() > 3",
            "items.size() == 3",
            "amount > 100 ? 'big' : 'small'",
            "!(amount < 100)",
            "(amount * 2) - 100 > 0",
            "['ES','PT'].contains(country)",
    })
    void theExpressionsRealDefinitionsContainStillEvaluate(String guard) {
        assertThatCode(() -> JEXLEvaluator.eval(guard, FACTS))
                .as("hardening must not break a guard anyone would write: %s", guard)
                .doesNotThrowAnyException();
    }

    /**
     * HARD-JEXL-07, the part that was not true: an array literal has no methods, JEXL answers
     * {@code contains} and {@code size} from its arithmetic, and with an arithmetic of our own that
     * resolved to nothing — the guard evaluated to null, which is false, without throwing.
     */
    @Test
    void membershipInAnArrayLiteralIsAnAnswerAndNotNull() {
        assertThat(JEXLEvaluator.eval("['ES','PT'].contains(country)", FACTS)).isEqualTo(true);
        assertThat(JEXLEvaluator.eval("['FR','PT'].contains(country)", FACTS)).isEqualTo(false);
        assertThat(JEXLEvaluator.eval("[1, 2, 3].size() == items.size()", FACTS)).isEqualTo(true);
    }

    /**
     * HARD-JEXL-08. Loop-free is not the same as cheap: the function library takes lambdas and JEXL has
     * ranges, so a short, well-formed guard could ask for forty-three million calls or two thousand
     * million integers. Each evaluation has a work budget, and spending it is an ordinary exception —
     * the guard fails closed like one that would not parse.
     */
    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {
            "count(map(1..9, a -> map(1..9, b -> map(1..9, c -> map(1..9, d -> map(1..9, e -> map(1..9, f -> map(1..9, g -> map(1..9, h -> 1))))))))) > 0",
            "sum(1..2000000000) > 0",
            "count(1..2000000000, x -> x > 0) > 0",
            "find(1..2000000000, x -> false) == null",
            "join(1..30000000, ',') == ''",
            "count(map(1..50000000, x -> x)) > 0",
            "'ab'.repeat(2147483647) == ''",
            "count(map(1..400000, x -> name + name.repeat(10000))) > 0",
    })
    void aGuardCannotSpendMoreThanItsWorkBudget(String runaway) {
        assertTimeoutPreemptively(Duration.ofSeconds(20), () ->
                assertThatThrownBy(() -> JEXLEvaluator.eval(runaway, FACTS))
                        .as("stopped by the budget, as an exception a guard's caller fails closed on: %s", runaway)
                        .isInstanceOf(io.mateu.workflow.expression.ExpressionBudget.BudgetExceededException.class)
                        .isNotInstanceOf(Error.class));
    }

    /**
     * HARD-JEXL-09. {@code =~} runs on RE2; a method called on a string must not be the way back to
     * {@code java.util.regex}, nor to an allocation of whatever size the definition names.
     */
    @Test
    void methodsOnTextNeitherBacktrackNorAllocateWithoutBound() {
        var facts = Map.<String, Object>of("evil", "a".repeat(100) + "!");
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            assertThat(JEXLEvaluator.eval("evil.matches('(.*a){25}')", facts)).isEqualTo(false);
            assertThat(JEXLEvaluator.eval("evil.matches('(a|aa)+$')", facts)).isEqualTo(false);
            assertThat(JEXLEvaluator.eval("evil.replaceAll('(a|aa)+$', 'x') == evil", facts)).isEqualTo(true);
            assertThat(JEXLEvaluator.eval("evil.matches('a+!')", facts)).isEqualTo(true);
        });
        assertThatThrownBy(() -> JEXLEvaluator.eval("'%999999999d'.formatted(1)", facts))
                .hasStackTraceContaining("is not available in an expression");
        assertThatThrownBy(() -> JEXLEvaluator.eval("'x'.indent(2000000000)", facts))
                .hasStackTraceContaining("is not available in an expression");
    }

    /** RESTRICTED denies by returning null as often as by throwing; both are a denial. */
    private Object evaluateOrNull(String expression) {
        try {
            return JEXLEvaluator.eval(expression, FACTS);
        } catch (Exception e) {
            return null;
        }
    }

    /** Safeguards against ReDoS CPU exhaustion via backtracking-heavy regex. */
    @Test
    void regexBacktrackingDoesNotStarveCpu() {
        // Triggers massive backtracking in standard java.util.regex engine:
        // matching a string of 'a's ending in 'b' against pattern "(a+)+$"
        var input = "a".repeat(25) + "b";
        var regexExpression = "'" + input + "' =~ '(a+)+$'";

        // Under RE2J, this evaluates strictly in linear time and completes instantly
        assertTimeoutPreemptively(Duration.ofMillis(500), () -> {
            Object result = JEXLEvaluator.eval(regexExpression, FACTS);
            assertThat(result).isEqualTo(false);
        });
    }

    /**
     * Swapping the regex engine must not swap the operator's meaning. In JEXL {@code =~} is an
     * anchored, whole-string match, so a bare substring does not match and only an expression that
     * spans the whole string does. RE2J offers both {@code matches()} and {@code find()}; reaching
     * for the latter would silently turn every guard in every existing definition into a substring
     * test — and invert the ones written with {@code !~}, which is what decides whether a step runs.
     */
    @Test
    void regexMatchingStaysAnchoredToTheWholeString() {
        assertThat(JEXLEvaluator.eval("'hello world' =~ 'world'", FACTS)).isEqualTo(false);
        assertThat(JEXLEvaluator.eval("'hello world' =~ '.*world.*'", FACTS)).isEqualTo(true);
        assertThat(JEXLEvaluator.eval("name =~ 'hell'", FACTS)).isEqualTo(false);
        assertThat(JEXLEvaluator.eval("name =~ 'hello'", FACTS)).isEqualTo(true);

        // The negated form is the one that fails open if this ever regresses: a step guarded on
        // "the country is not ES" must not start running for ESP.
        assertThat(JEXLEvaluator.eval("'ESP' !~ 'ES'", FACTS)).isEqualTo(true);
        assertThat(JEXLEvaluator.eval("country !~ 'ES'", FACTS)).isEqualTo(false);
    }

    /** Safeguards against JEXL expressions mutating context lists or maps in-memory. */
    @Test
    void exposedCollectionsCannotBeMutated() {
        var mutableList = new java.util.ArrayList<>(List.of("a", "b"));
        var context = Map.of("myList", mutableList);

        assertThatThrownBy(() -> JEXLEvaluator.eval("myList.clear()", context))
                .isInstanceOf(Exception.class);

        assertThatThrownBy(() -> JEXLEvaluator.eval("myList.add('c')", context))
                .isInstanceOf(Exception.class);

        assertThat(mutableList).containsExactly("a", "b"); // Unmodified!
    }
}
