package io.mateu.workflow.expression;

import io.mateu.workflow.template.Templates;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * What one evaluation may cost: a short, loop-free, well-formed expression cannot be made to spin the
 * thread that evaluates it or to take the heap, and an expression a person would write is nowhere near
 * the limits.
 */
class ExpressionBudgetTest {

    /** 100 000 characters: a tenth of the longest value a variable may hold. */
    private static final String BIG = "b".repeat(100_000);

    private static final Map<String, Object> CONTEXT = context();

    private static Map<String, Object> context() {
        var context = new LinkedHashMap<String, Object>();
        context.put("big", BIG);
        context.put("name", "hello");
        context.put("evil", "a".repeat(100) + "!");
        context.put("items", List.of(Map.of("price", 2, "qty", 3), Map.of("price", 5, "qty", 1)));
        context.put("huge", "[\"1e999999999\", \"1\"]");
        context.put("bigJson", "[" + "1,".repeat(50_000) + "1]");
        return context;
    }

    private static Object eval(String expression) {
        return Templates.render("${" + expression + "}", CONTEXT);
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {
            // 9^8 lambda calls: twenty seconds of an orchestration thread, and nine times that per extra level.
            "count(map(1..9, a -> map(1..9, b -> map(1..9, c -> map(1..9, d -> map(1..9, e -> map(1..9, f -> map(1..9, g -> map(1..9, h -> 1))))))))) > 0",
            "count(map(1..9, a -> map(1..9, b -> map(1..9, c -> map(1..9, d -> map(1..9, e -> map(1..9, f -> map(1..9, g -> map(1..9, h -> map(1..9, i -> map(1..9, j -> map(1..9, k -> map(1..9, l -> 1)))))))))))))",
            // A range is a pair of numbers until something reads it.
            "sum(1..2000000000)",
            "count(1..2000000000, x -> x > 0)",
            "find(1..2000000000, x -> false)",
            "filter(1..2000000000, x -> false)",
            "join(1..30000000, ',')",
            "distinct(1..2000000000)",
            "count(map(1..50000000, x -> x))",
            "min(1..2000000000)",
    })
    void workIsCountedAcrossNestedCallsAndARangeIsNeverMaterialised(String expression) {
        assertTimeoutPreemptively(Duration.ofSeconds(20), () ->
                assertThatThrownBy(() -> eval(expression))
                        .isInstanceOf(Templates.TemplateException.class)
                        .hasRootCauseInstanceOf(ExpressionBudget.BudgetExceededException.class)
                        .hasMessageContaining("steps")
                        .hasMessageContaining("eventconductor.expression.max-steps"));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {
            // A copy of a variable per item, kept: each of these is tens of gigabytes if it is allowed to finish.
            "count(map(1..400000, x -> big + x))",
            "count(map(1..400000, x -> upper(big)))",
            "count(map(1..400000, x -> big.toUpperCase()))",
            "count(map(1..400000, x -> big.substring(1)))",
            "count(map(1..400000, x -> big.concat('a')))",
            "count(map(1..400000, x -> jsonParse(bigJson)))",
            "count(map(1..400000, x -> json:parse(bigJson)))",
            // Cheap to hold — references to one string — and ruinous to write.
            "map(1..400000, x -> big)",
            "map(1..400000, x -> [big])",
            "map(1..400000, x -> {'a': big})",
            "jsonStringify(map(1..400000, x -> big))",
            "join(map(1..300000, x -> big), ',')",
            "'' + map(1..400000, x -> big)",
            // One call that asks for more than there is.
            "'ab'.repeat(2147483647)",
            "big.replace('', big)",
            "regexReplace(big, 'b', '$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0')",
            "big.replaceAll('b', '$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0$0')",
    })
    void theTextAnExpressionProducesIsCountedBeforeItFillsTheHeap(String expression) {
        assertTimeoutPreemptively(Duration.ofSeconds(20), () ->
                assertThatThrownBy(() -> eval(expression))
                        .isInstanceOf(Templates.TemplateException.class)
                        .hasRootCauseInstanceOf(ExpressionBudget.BudgetExceededException.class)
                        .hasMessageContaining("characters of text")
                        .hasMessageContaining("eventconductor.expression.max-text"));
    }

    /**
     * Linear in the text, once per item: the text budget is reached after ~16.8 million characters of
     * RE2J matching, which is about the CPU-time budget's 2 s on a slower core (it was, on the
     * self-hosted CI runner). Whichever of the two stops it first, it is stopped, within bounds.
     */
    @Test
    void aRegexMatchedOncePerItemIsStoppedByTheTextOrTheTimeBudget() {
        assertTimeoutPreemptively(Duration.ofSeconds(20), () ->
                assertThatThrownBy(() -> eval("count(map(1..300000, x -> big =~ '.*c'))"))
                        .isInstanceOf(Templates.TemplateException.class)
                        .hasRootCauseInstanceOf(ExpressionBudget.BudgetExceededException.class)
                        .satisfiesAnyOf(
                                e -> assertThat(e).hasMessageContaining("eventconductor.expression.max-text"),
                                e -> assertThat(e).hasMessageContaining("eventconductor.expression.max-millis")));
    }

    @ParameterizedTest(name = "[{index}] {0}")
    @ValueSource(strings = {
            "'%999999999d'.formatted(1)",
            "'%999999999d'.format('%999999999d', 1)",
            "'x'.indent(2000000000)",
            "name.intern()",
            "name.getBytes()",
            "name.chars()",
            "items.add(1)",
            "items.clear()",
            "items.stream()",
            "items.iterator()",
            "items.containsAll(items)",
            "{'a': 1}.put('b', 2)",
            "{'a': 1}.putAll({'b': 2})",
            // A list a function built is not the caller's to grow either: doubled forty times, it is the heap.
            "map([flatten([[1]])], l -> count(map(1..40, i -> l.addAll(l))))",
            "sum([0.5]).pow(999999999)",
            "sum([0.5]).setScale(999999999)",
            "sum([0.5]).movePointRight(999999999).toPlainString()",
            "sum([0.5]).toBigInteger().shiftLeft(2000000000)",
    })
    void aMethodThatAllocatesOrComputesWithoutBoundIsRefusedOutLoud(String expression) {
        assertTimeoutPreemptively(Duration.ofSeconds(20), () ->
                assertThatThrownBy(() -> eval(expression))
                        .isInstanceOf(Templates.TemplateException.class)
                        .hasRootCauseInstanceOf(ExpressionSandbox.MethodRefusedException.class)
                        .hasMessageContaining("is not available in an expression"));
    }

    @Test
    void textMethodsThatTakeAPatternRunInLinearTime() {
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            // java.util.regex backtracks on each of these until long after anyone is waiting.
            assertThat(eval("evil.matches('(a|aa)+$')")).isEqualTo(false);
            assertThat(eval("evil.matches('(.*a){25}')")).isEqualTo(false);
            assertThat(eval("evil.matches('(a*)*b')")).isEqualTo(false);
            assertThat(eval("evil.replaceAll('(a|aa)+$', 'x')")).isEqualTo(CONTEXT.get("evil"));
            assertThat(eval("evil.replaceFirst('(a|aa)+$', 'x')")).isEqualTo(CONTEXT.get("evil"));
            assertThat((Object[]) eval("evil.split('(a|aa)+$')")).containsExactly(CONTEXT.get("evil"));
        });
    }

    @Test
    void textMethodsKeepTheirMeaning() {
        assertThat(eval("evil.matches('a+!')")).isEqualTo(true);
        assertThat(eval("name.matches('hell')")).isEqualTo(false);
        assertThat(eval("'a-b-c'.replace('-', '_')")).isEqualTo("a_b_c");
        assertThat(eval("'a.b'.replace('.', '')")).isEqualTo("ab");
        assertThat(eval("'ab'.replace('', '-')")).isEqualTo("-a-b-");
        assertThat(eval("'2026-12-06'.replaceAll('(\\\\d+)-(\\\\d+)-(\\\\d+)', '$3/$2/$1')")).isEqualTo("06/12/2026");
        assertThat(eval("'a1b22c'.replaceFirst('[0-9]+', '#')")).isEqualTo("a#b22c");
        assertThat((Object[]) eval("'a,b,,'.split(',')")).containsExactly("a", "b");
        assertThat((Object[]) eval("'a,b,c'.split(',', 2)")).containsExactly("a", "b,c");
        assertThat(eval("'ab'.repeat(3)")).isEqualTo("ababab");
        assertThat(eval("name.startsWith('he') && name.length() == 5 && name.substring(1, 3) == 'el'")).isEqualTo(true);
        assertThat(eval("name.toUpperCase() + name.indexOf('l')")).isEqualTo("HELLO2");
    }

    @Test
    void aPatternRe2DoesNotRunIsRefusedWithItsReasonFromAMethodToo() {
        assertThatThrownBy(() -> eval("name.matches('(?=h).*')"))
                .hasStackTraceContaining(LinearTimeRegexArithmetic.UnsupportedRegexException.class.getName())
                .hasMessageContaining("lookahead");
    }

    @Test
    void listsMapsAndNumbersAreReadAsBefore() {
        assertThat(eval("items.size() == 2 && !items.isEmpty() && items.get(0).price == 2")).isEqualTo(true);
        assertThat(eval("items[1].qty")).isEqualTo(1);
        assertThat(eval("{'a': 1}.containsKey('a') && {'a': 1}.get('a') == 1")).isEqualTo(true);
        assertThat(eval("keys({'a': 1, 'b': 2}).contains('b')")).isEqualTo(true);
        assertThat(eval("sum(items, i -> i.price * i.qty).intValue()")).isEqualTo(11);
        assertThat(eval("sum([0.25, 0.5]).compareTo(sum([0.75]))")).isEqualTo(0);
    }

    /**
     * An array and a range have no methods; JEXL answers these from its arithmetic. With an arithmetic of our own
     * that fallback resolved to nothing, and a guard written this way was null — false — without a word.
     */
    @Test
    void anArrayLiteralAndARangeAnswerSizeAndContains() {
        assertThat(eval("['ES', 'PT'].contains('ES')")).isEqualTo(true);
        assertThat(eval("['ES', 'PT'].contains('FR')")).isEqualTo(false);
        assertThat(eval("[1, 2, 3].size()")).isEqualTo(3);
        assertThat(eval("(1..5).size()")).isEqualTo(5);
        assertThat(eval("(1..2000000000).size()")).isEqualTo(2_000_000_000);
        assertThat(eval("count(1..2000000000)")).isEqualTo(2_000_000_000);
        // A range's own methods are out of reach, so nothing can ask it for its two thousand million items.
        assertThat(eval("(1..2000000000).toArray()")).isNull();
        // Only those: the arithmetic's builders are not methods of every value.
        assertThat(eval("name.arrayBuilder(2000000000)")).isNull();
        assertThat(eval("name.setBuilder(2000000000)")).isNull();
    }

    @Test
    void aNumberTooLongToAddExactlyIsRefusedHoweverShortItsText() {
        // Twelve characters a worker can report; adding 1 to it exactly writes out a thousand million digits.
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            assertThatThrownBy(() -> eval("sum(huge)")).hasMessageContaining("out of range");
            assertThatThrownBy(() -> eval("sum([1e999999999B, 1])")).hasMessageContaining("out of range");
        });
        assertThat(eval("sum([1.5e300, 1])")).isNotNull();
        assertThat(eval("sum(['12345678901234567890.123456789', '0.000000001'])").toString())
                .isEqualTo("12345678901234567890.12345679");
    }

    /**
     * Work no meter counts — here a list searched end to end, once per item — is still stopped: the clock is read
     * on every charge, and a lambda call is one.
     */
    @Test
    void anEvaluationThatOnlyBurnsCpuIsStoppedByTheClock() {
        var many = new java.util.ArrayList<String>();
        for (int i = 0; i < 200_000; i++) {
            many.add("item-" + i);
        }
        var context = Map.<String, Object>of("many", many);
        assertTimeoutPreemptively(Duration.ofSeconds(30), () ->
                assertThatThrownBy(() -> Templates.render("${count(1..300000, x -> many.contains(x))}", context))
                        .hasRootCauseInstanceOf(ExpressionBudget.BudgetExceededException.class)
                        .hasMessageContaining("ran for more than " + ExpressionBudget.MAX_MILLIS + " ms")
                        .hasMessageContaining("eventconductor.expression.max-millis"));
    }

    @Test
    void theBudgetIsPerEvaluationSoTheNextOneStartsAfresh() {
        assertThatThrownBy(() -> eval("sum(1..2000000000)")).hasMessageContaining("steps");
        assertThat(eval("sum(1..100000)")).isEqualTo(5_000_050_000L);
        assertThat(eval("count(map(1..300000, x -> x * 2))")).isEqualTo(300_000);
        assertThat(ExpressionBudget.open()).isFalse();
    }

    @Test
    void aLargeButOrdinaryDocumentIsNowhereNearTheLimits() {
        var rows = new java.util.ArrayList<Map<String, Object>>();
        for (int i = 0; i < 20_000; i++) {
            rows.add(Map.of("id", "row-" + i, "price", i % 97, "qty", i % 5, "tags", List.of("a", "b")));
        }
        var context = Map.<String, Object>of("rows", rows);
        assertThat(Templates.render("${sum(filter(rows, r -> r.qty > 0), r -> r.price * r.qty)}", context)).isNotNull();
        assertThat((List<?>) Templates.render("${map(sortBy(rows, r -> r.price), r -> r.id + ':' + r.price)}", context))
                .hasSize(20_000);
        assertThat(Templates.renderText("${jsonStringify(groupBy(rows, r -> r.qty))}", context)).startsWith("{\"0\":[");
    }

    @Test
    void theEngineOutsideTheLibraryIsMeteredToo() {
        // A rule has no library and no lambdas: what it can still reach is the methods of what it is given.
        assertThatThrownBy(() -> ExpressionGuard.failClosed("rule", () -> {
            ExpressionBudget.text(ExpressionBudget.MAX_TEXT + 1);
            return null;
        })).isInstanceOf(ExpressionBudget.BudgetExceededException.class).hasMessageStartingWith("rule expression");
        // Outside an evaluation nothing is charged: the library's functions are plain Java to a Java caller.
        ExpressionBudget.steps(ExpressionBudget.MAX_STEPS + 1);
    }
}
