package io.mateu.workflow.application.services;

import io.mateu.workflow.expression.LinearTimeRegexArithmetic;

/**
 * The shared arithmetic, with one rule of its own: a text equals a number only when the text is that
 * number, written as one ({@link PlainNumbers}).
 *
 * <p>JEXL's {@code ==} reads the text operand as a number whenever the other one is a number, and reads it
 * leniently — {@code '0123' == 123} and {@code '1E5' == 100000} are true. In a workflow guard that is the
 * point, since every variable there is a string. In a rule the facts are typed before the rule sees them,
 * so a fact that is still text is text <em>because</em> it was not a plain number: the code {@code 0123}
 * must not be answered by the decision-table row for 123, nor the row for {@code 0123} answer the number
 * 123. Equality therefore applies the test that typed the facts and compiled the cells, and the three
 * always agree.
 *
 * <p>Ordering ({@code <}, {@code >=}, …) is left as it is: asking whether something is greater than a
 * number is asking for a number, and {@code zip > 5000} goes on working for {@code 08001}.
 */
final class RuleArithmetic extends LinearTimeRegexArithmetic {

    RuleArithmetic() {
        super(true);
    }

    @Override
    public boolean equals(Object left, Object right) {
        if (left instanceof String text && right instanceof Number) {
            var number = PlainNumbers.parse(text.trim());
            return number != null && super.equals(number, right);
        }
        if (right instanceof String text && left instanceof Number) {
            var number = PlainNumbers.parse(text.trim());
            return number != null && super.equals(left, number);
        }
        return super.equals(left, right);
    }
}
