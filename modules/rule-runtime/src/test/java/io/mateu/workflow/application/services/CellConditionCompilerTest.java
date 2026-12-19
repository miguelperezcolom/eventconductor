package io.mateu.workflow.application.services;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CellConditionCompilerTest {

    private final CellConditionCompiler compiler = new CellConditionCompiler();

    @Test
    void wildcardAndBlankCellsMatchAlways() {
        assertThat(compiler.compile("order.total", "*")).isNull();
        assertThat(compiler.compile("order.total", "  ")).isNull();
        assertThat(compiler.compile("order.total", null)).isNull();
    }

    @Test
    void operatorCellsKeepTheOperator() {
        assertThat(compiler.compile("order.total", "> 100")).isEqualTo("order.total > 100");
        assertThat(compiler.compile("order.total", ">=100")).isEqualTo("order.total >= 100");
        assertThat(compiler.compile("order.total", "!= 5")).isEqualTo("order.total != 5");
        assertThat(compiler.compile("order.total", "<= 10")).isEqualTo("order.total <= 10");
    }

    @Test
    void numericCellsCompileToNumericEquality() {
        assertThat(compiler.compile("order.total", "100")).isEqualTo("order.total == 100");
        // B: an exact (BigDecimal) literal, as a fact with a fraction is held
        assertThat(compiler.compile("order.total", "99.5")).isEqualTo("order.total == 99.5B");
        assertThat(compiler.compile("order.total", "-3")).isEqualTo("order.total == -3");
    }

    /** The same test a fact goes through, so a cell and a variable holding the same text are the same kind of value. */
    @Test
    void whatIsNotAPlainDecimalLiteralIsText() {
        assertThat(compiler.compile("seat", "12F")).isEqualTo("seat == '12F'");
        assertThat(compiler.compile("seat", "12D")).isEqualTo("seat == '12D'");
        assertThat(compiler.compile("code", "0123")).isEqualTo("code == '0123'");
        assertThat(compiler.compile("ref", "1E5")).isEqualTo("ref == '1E5'");
        assertThat(compiler.compile("x", "NaN")).isEqualTo("x == 'NaN'");
    }

    @Test
    void quotedCellsAreKeptAsWritten() {
        assertThat(compiler.compile("customer.category", "'VIP'")).isEqualTo("customer.category == 'VIP'");
    }

    @Test
    void plainLiteralsCompileToStringEquality() {
        assertThat(compiler.compile("customer.category", "VIP")).isEqualTo("customer.category == 'VIP'");
        assertThat(compiler.compile("customer.name", "O'Brien")).isEqualTo("customer.name == 'O\\'Brien'");
    }
}
