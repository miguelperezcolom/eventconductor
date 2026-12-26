package io.mateu.workflow.expression;

import org.apache.commons.jexl3.JexlBuilder;
import org.apache.commons.jexl3.JexlEngine;
import org.apache.commons.jexl3.JexlException;
import org.apache.commons.jexl3.MapContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * A process variable is text, so a guard compares a text with a number: as exact decimals, with the text on either
 * side. What is not a text in decimal notation against a number is compared as JEXL always has.
 */
class DecimalTextComparisonTest {

    private final JexlEngine jexl = new JexlBuilder().arithmetic(new LinearTimeRegexArithmetic(true)).strict(true).create();

    private static Map<String, Object> variables() {
        var variables = new HashMap<String, Object>();
        variables.put("amount", "1200.50");
        variables.put("whole", "1200");
        variables.put("negative", "-0.5");
        variables.put("trailing", "1.10");
        variables.put("exponent", "1.25E7");
        variables.put("padded", " 7.5 ");
        variables.put("id", "9007199254740993");
        variables.put("neighbour", 9007199254740992L);
        variables.put("huge", "123456789012345678901234567890");
        variables.put("hugeNumber", new BigInteger("123456789012345678901234567890"));
        variables.put("cents", "1234567890123456.78");
        variables.put("decimal", new BigDecimal("1200.50"));
        variables.put("tenth", 0.1d);
        variables.put("tenthText", "0.1");
        variables.put("word", "abc");
        variables.put("empty", "");
        variables.put("yes", "true");
        variables.put("nothing", null);
        variables.put("prices", List.of(new BigDecimal("1.10"), new BigDecimal("2.00")));
        return variables;
    }

    private Object eval(String expression) {
        return jexl.createExpression(expression).evaluate(new MapContext(variables()));
    }

    @ParameterizedTest(name = "{0} is {1}")
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            # a decimal text and a whole number
            amount > 1000                 | true
            amount >= 1000                | true
            amount < 1000                 | false
            amount <= 1000                | false
            amount == 1000                | false
            amount != 1000                | true
            1000 < amount                 | true
            1000 <= amount                | true
            1000 > amount                 | false
            1000 >= amount                | false
            1000 == amount                | false
            1000 != amount                | true
            amount > 1200                 | true
            amount < 1201                 | true
            negative < 0                  | true
            negative > -1                 | true
            padded > 7                    | true
            exponent == 12500000          | true
            # and a decimal number
            amount > 1200.49              | true
            amount == 1200.5              | true
            1200.5 == amount              | true
            amount != 1200.5              | false
            amount >= 1200.5              | true
            amount == decimal             | true
            tenthText == tenth            | true
            trailing == 1.1               | true
            1.1 == trailing               | true
            trailing <= 1.1               | true
            # digits a double does not hold
            id == 9007199254740993        | true
            id == neighbour               | false
            id != neighbour               | true
            id > neighbour                | true
            neighbour < id                | true
            huge == hugeNumber            | true
            huge > 1                      | true
            cents == 1234567890123456.78B | true
            cents > 1234567890123456.77B  | true
            # what worked, as it did: a whole text
            whole == 1200                 | true
            whole > 1000                  | true
            whole < 1000                  | false
            1200 == whole                 | true
            # two texts, as texts
            amount == '1200.50'           | true
            amount == '1200.5'            | false
            trailing == '1.1'             | false
            whole > '1000'                | true
            '9' > '10'                    | true
            # two numbers
            1.10 == 1.1                   | true
            2 > 1.5                       | true
            1 == 1.0                      | true
            # booleans and null
            yes == true                   | true
            yes == 'true'                 | true
            nothing == null               | true
            amount == null                | false
            amount != null                | true
            nothing > 1                   | false
            # membership of a decimal, whatever its zeros
            1.1 =~ prices                 | true
            2.0 =~ prices                 | true
            1.2 =~ prices                 | false
            1.2 !~ prices                 | true
            """)
    void compares(String expression, boolean expected) {
        assertThat(eval(expression)).isEqualTo(expected);
    }

    @Test
    void aTextThatIsNotANumberIsStillRefusedByAnOrdering() {
        assertThatThrownBy(() -> eval("word > 1000")).isInstanceOf(JexlException.class);
    }

    @ParameterizedTest(name = "{0} as JEXL has it")
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            word == 1000
            word != 1000
            empty == 0
            empty > 1000
            empty < 1000
            word > 1000
            word == 1.5
            yes == 1
            yes > 0
            word == true
            nothing == 0
            true == 1
            """)
    void leavesEverythingElseToJexl(String expression) {
        var plain = new JexlBuilder().arithmetic(new org.apache.commons.jexl3.JexlArithmetic(true)).strict(true).create();
        assertThat(outcome(jexl, expression)).isEqualTo(outcome(plain, expression));
    }

    private static Object outcome(JexlEngine engine, String expression) {
        try {
            return engine.createExpression(expression).evaluate(new MapContext(variables()));
        } catch (JexlException refused) {
            return "refused";
        }
    }
}
