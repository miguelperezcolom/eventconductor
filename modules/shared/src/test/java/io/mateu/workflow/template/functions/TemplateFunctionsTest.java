package io.mateu.workflow.template.functions;

import io.mateu.workflow.template.Templates;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The function library, as definitions use it: through templates, over variables that are JSON text. */
class TemplateFunctionsTest {

    private static final Map<String, Object> VARS = Map.of(
            "items", "[{\"sku\":\"A\",\"price\":120,\"qty\":2},{\"sku\":\"B\",\"price\":9.99,\"qty\":1},"
                    + "{\"sku\":\"C\",\"price\":300,\"qty\":1}]",
            "guests", "[{\"name\":\"Ada\",\"country\":\"ES\"},{\"name\":\"Bo\",\"country\":\"FR\"},"
                    + "{\"name\":\"Cy\",\"country\":\"ES\"}]",
            "threshold", "100",
            "booking", "{\"id\":\"B-1\",\"guest\":\"Ada\",\"raw\":\"x\"}",
            "checkIn", "2026-12-06",
            "at", "2026-12-06T09:30:00Z",
            "csv", "a,b,,c");

    private static Object eval(String expression) {
        return Templates.render("${" + expression + "}", VARS);
    }

    @Test
    void collectionsWithLambdas() {
        assertThat(eval("map(items, i -> i.sku)")).isEqualTo(List.of("A", "B", "C"));
        assertThat(eval("map(filter(items, i -> i.price > 100), i -> i.sku)")).isEqualTo(List.of("A", "C"));
        assertThat(eval("find(items, i -> i.sku == 'B').qty")).isEqualTo(1);
        assertThat(eval("find(items, i -> i.sku == 'Z')")).isNull();
        assertThat(eval("count(items)")).isEqualTo(3);
        assertThat(eval("count(items, i -> i.qty > 1)")).isEqualTo(1);
    }

    @Test
    void lambdasReadTheExpressionsVariables() {
        // threshold is a process variable (text), compared as a number inside the lambda.
        assertThat(eval("count(items, i -> i.price > threshold)")).isEqualTo(2);
    }

    @Test
    void sumsAreExact() {
        assertThat(eval("sum(items, i -> i.price * i.qty)")).isEqualTo(new BigDecimal("549.99"));
        assertThat(eval("sum([1, 2, '3'])")).isEqualTo(6L);
        assertThat(eval("sum([0.1, 0.2])")).isEqualTo(new BigDecimal("0.3"));
        assertThat(eval("sum([])")).isEqualTo(0L);
    }

    @Test
    void minAndMax() {
        assertThat(eval("max(items, i -> i.price).sku")).isEqualTo("C");
        assertThat(eval("min(items, i -> i.price).sku")).isEqualTo("B");
        assertThat(eval("max([3, '10', 2])")).isEqualTo("10");
        assertThat(eval("min(['b', 'a'])")).isEqualTo("a");
        assertThat(eval("max([])")).isNull();
    }

    @Test
    void groupSortDistinct() {
        @SuppressWarnings("unchecked")
        var groups = (Map<String, List<Map<String, Object>>>) eval("groupBy(guests, g -> g.country)");
        assertThat(groups.keySet()).containsExactly("ES", "FR");
        assertThat(groups.get("ES")).extracting(g -> g.get("name")).containsExactly("Ada", "Cy");
        assertThat(eval("map(sortBy(items, i -> i.price), i -> i.sku)")).isEqualTo(List.of("B", "A", "C"));
        assertThat(eval("map(sortBy(items, i -> i.price, 'desc'), i -> i.sku)")).isEqualTo(List.of("C", "A", "B"));
        assertThat(eval("distinct([1, 2, 1, 3])")).isEqualTo(List.of(1, 2, 3));
        assertThat(eval("map(distinct(guests, g -> g.country), g -> g.name)")).isEqualTo(List.of("Ada", "Bo"));
        assertThatThrownBy(() -> eval("sortBy(items, i -> i.price, 'up')"))
                .isInstanceOf(Templates.TemplateException.class).hasMessageContaining("asc");
    }

    @Test
    void flattenChunkJoinSplit() {
        assertThat(eval("flatten([[1, 2], [3], 4])")).isEqualTo(List.of(1, 2, 3, 4));
        assertThat(eval("chunk([1, 2, 3, 4, 5], 2)")).isEqualTo(List.of(List.of(1, 2), List.of(3, 4), List.of(5)));
        assertThat(eval("join(map(guests, g -> g.name), ', ')")).isEqualTo("Ada, Bo, Cy");
        assertThat(eval("split(csv, ',')")).isEqualTo(List.of("a", "b", "", "c"));
        assertThatThrownBy(() -> eval("chunk([1], 0)")).isInstanceOf(Templates.TemplateException.class);
    }

    @Test
    void maps() {
        assertThat(eval("keys(booking)")).isEqualTo(List.of("id", "guest", "raw"));
        assertThat(eval("values(pick(booking, 'id'))")).isEqualTo(List.of("B-1"));
        assertThat(eval("pick(booking, ['id', 'guest'])")).isEqualTo(Map.of("id", "B-1", "guest", "Ada"));
        assertThat(eval("omit(booking, 'raw')")).isEqualTo(Map.of("id", "B-1", "guest", "Ada"));
        var merged = new java.util.LinkedHashMap<String, Object>();
        merged.put("id", "B-1");
        merged.put("guest", "Ada");
        merged.put("raw", null);
        merged.put("vip", true);
        assertThat(eval("merge(booking, {'raw': null, 'vip': true})")).isEqualTo(merged);
    }

    @Test
    void dates() {
        assertThat(eval("formatDate(checkIn, 'dd MMM yyyy')")).isEqualTo("06 Dec 2026");
        assertThat(eval("formatDate(at, 'HH:mm')")).isEqualTo("09:30");
        assertThat(eval("formatDate(at, 'HH:mm', 'Europe/Madrid')")).isEqualTo("10:30");
        assertThat(eval("formatDate('2026-12-06T09:30:00+02:00', 'HH:mm')")).isEqualTo("07:30");
        assertThat(eval("parseDate('06/12/2026', 'dd/MM/yyyy')")).isEqualTo("2026-12-06");
        assertThat(eval("parseDate('06/12/2026 10:00', 'dd/MM/yyyy HH:mm', 'Europe/Madrid')"))
                .isEqualTo("2026-12-06T09:00:00Z");
        assertThat(eval("addDuration(checkIn, 'P2D')")).isEqualTo("2026-12-08");
        assertThat(eval("addDuration(at, 'PT90M')")).isEqualTo("2026-12-06T11:00:00Z");
        assertThat(eval("addDuration(at, 'P1M')")).isEqualTo("2027-01-06T09:30:00Z");
        assertThat(eval("addDuration('2026-12-06T09:30', '-P1D')")).isEqualTo("2026-12-05T09:30");
        assertThatThrownBy(() -> eval("addDuration(checkIn, 'PT1H')"))
                .isInstanceOf(Templates.TemplateException.class).hasMessageContaining("period");
        assertThatThrownBy(() -> eval("formatDate('yesterday', 'yyyy')"))
                .isInstanceOf(Templates.TemplateException.class).hasMessageContaining("ISO");
    }

    @Test
    void text() {
        assertThat(eval("upper('ada')")).isEqualTo("ADA");
        assertThat(eval("lower('ADA')")).isEqualTo("ada");
        assertThat(eval("trim('  x ')")).isEqualTo("x");
        assertThat(eval("regexReplace('call 600-123-456', '(\\\\d+)-(\\\\d+)-(\\\\d+)', '$1$2$3')")).isEqualTo("call 600123456");
        // RE2: catastrophic backtracking is not possible, and lookaround is refused.
        assertThat(eval("regexReplace('aaaaaaaaaaaaaaaaaaaaaaaaaaaaab', '(a+)+$', 'x')")).isEqualTo("aaaaaaaaaaaaaaaaaaaaaaaaaaaaab");
        assertThatThrownBy(() -> eval("regexReplace('a', '(?=a)', 'x')")).isInstanceOf(Templates.TemplateException.class);
    }

    @Test
    void json() {
        assertThat(eval("jsonParse('{\"a\":[1,2]}').a")).isEqualTo(List.of(1, 2));
        // As text (a structured leaf would read the JSON text back as structure, like any variable).
        assertThat(Templates.renderText("${jsonStringify(pick(booking, 'id'))}", VARS)).isEqualTo("{\"id\":\"B-1\"}");
        assertThat((String) eval("uuid()")).hasSize(36);
        assertThatThrownBy(() -> eval("jsonParse('{nope')")).isInstanceOf(Templates.TemplateException.class);
    }

    @Test
    void encodings() {
        assertThat(eval("urlEncode('Bookings 2026!A:F')")).isEqualTo("Bookings%202026%21A%3AF");
        assertThat(eval("urlEncode('ana+tag@example.com')")).isEqualTo("ana%2Btag%40example.com");
        assertThat(eval("urlEncode(nothing)")).isNull();
        assertThat(eval("formEncode({'email': 'ana+tag@example.com', 'name': 'Ana Ruiz', 'phone': nothing,"
                + " 'metadata': {'bookingId': 'B-1'}, 'expand': ['latest_charge'], 'amount': 12000})"))
                .isEqualTo("email=ana%2Btag%40example.com&name=Ana%20Ruiz&metadata%5BbookingId%5D=B-1"
                        + "&expand%5B0%5D=latest_charge&amount=12000");
        assertThat(eval("formEncode(nothing)")).isEqualTo("");
        assertThat(eval("base64('Reserva confirmada ✓')")).isEqualTo(java.util.Base64.getEncoder()
                .encodeToString("Reserva confirmada ✓".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        // Inside a text template, as a connector's form body uses it.
        assertThat(Templates.renderText("${formEncode({'id': 'B-1'})}", VARS)).isEqualTo("id=B-1");
    }

    @Test
    void aFormBodyKeepsTheDeclaredOrderEveryTime() {
        // Stripe-style: more members than a small HashMap keeps in insertion order by accident, nested metadata too.
        var template = "${formEncode({'amount': 20000, 'currency': 'eur', 'customer': 'cus_1',"
                + " 'payment_method': 'pm_card_visa', 'confirm': true, 'off_session': true, 'capture_method': 'manual',"
                + " 'description': 'Deposit for B-1', 'receipt_email': 'ana@example.com', 'statement_descriptor': 'HOTEL MAR',"
                + " 'metadata': {'stay': '3 nights', 'bookingId': 'B-1', 'agent': 'front-desk'}})}";
        var expected = "amount=20000&currency=eur&customer=cus_1&payment_method=pm_card_visa&confirm=true"
                + "&off_session=true&capture_method=manual&description=Deposit%20for%20B-1"
                + "&receipt_email=ana%40example.com&statement_descriptor=HOTEL%20MAR"
                + "&metadata%5Bstay%5D=3%20nights&metadata%5BbookingId%5D=B-1&metadata%5Bagent%5D=front-desk";

        var first = Templates.renderText(template, VARS);
        var second = Templates.renderText(template, VARS);

        assertThat(first).isEqualTo(expected);
        assertThat(second).isEqualTo(first);
        // A map that arrives as JSON (a worker's output, a variable) keeps the order of its text.
        assertThat(eval("formEncode(jsonParse('{\"zeta\": 1, \"alpha\": 2, \"mid\": {\"z\": 3, \"a\": 4}}'))"))
                .isEqualTo("zeta=1&alpha=2&mid%5Bz%5D=3&mid%5Ba%5D=4");
        // A map literal is ordered wherever it is serialised, not only in a form.
        assertThat(Templates.renderText("${jsonStringify({'zeta': 1, 'alpha': 2, 'mid': 3})}", VARS)).isEqualTo("{\"zeta\":1,\"alpha\":2,\"mid\":3}");
    }

    @Test
    void aWrongShapeSaysWhatWasExpected() {
        assertThatThrownBy(() -> eval("sum(threshold)"))
                .isInstanceOf(Templates.TemplateException.class).hasMessageContaining("sum: expected a list");
        assertThatThrownBy(() -> eval("keys(items)"))
                .isInstanceOf(Templates.TemplateException.class).hasMessageContaining("keys: expected a map");
        assertThatThrownBy(() -> eval("sum(['x'])"))
                .isInstanceOf(Templates.TemplateException.class).hasMessageContaining("not a number");
    }

    @Test
    void missingValuesAreEmptyNotErrors() {
        assertThat(eval("count(nothing)")).isEqualTo(0);
        assertThat(eval("map(nothing, i -> i.x)")).isEqualTo(List.of());
        assertThat(eval("upper(nothing)")).isNull();
    }

    /** Text is a list when all of it is a JSON array: "[1] and [2]" used to count as the one-element list [1]. */
    @Test
    void textThatOnlyStartsWithAJsonArrayIsNotAList() {
        var vars = Map.<String, Object>of("notes", "[1] and [2]", "numbers", "[1, 2]");

        assertThat(Templates.render("${count(numbers)}", vars)).isEqualTo(2);
        assertThatThrownBy(() -> Templates.render("${count(notes)}", vars))
                .hasMessageContaining("expected a list");
    }

    @Test
    void jsonParseTakesWhatIsStructureAlready() {
        assertThat(eval("jsonParse(booking).guest")).isEqualTo("Ada");
        assertThat(eval("count(jsonParse(items))")).isEqualTo(3);
        assertThat(Templates.render("${jsonParse(booking).guest}", Map.of("booking", Map.of("guest", "Ada")))).isEqualTo("Ada");
        assertThat(Templates.render("${jsonParse(text)}", Map.of("text", "[1,2]"))).isEqualTo(List.of(1, 2));
    }

    @Test
    void aTextOfDigitsIsEpochMilliseconds() {
        var vars = Map.<String, Object>of("millis", "1796549400000", "number", 1796549400000L);
        assertThat(Templates.render("${formatDate(millis, 'yyyy-MM-dd HH:mm', 'UTC')}", vars)).isEqualTo("2026-12-06T09:30".replace('T', ' '));
        assertThat(Templates.render("${formatDate(millis, 'yyyy-MM-dd', 'UTC')}", vars))
                .isEqualTo(Templates.render("${formatDate(number, 'yyyy-MM-dd', 'UTC')}", vars));
        assertThatThrownBy(() -> eval("formatDate('12.5', 'yyyy')")).hasMessageContaining("not an ISO date");
        assertThatThrownBy(() -> eval("formatDate('tomorrow', 'yyyy')")).hasMessageContaining("not an ISO date");
    }

    @Test
    void aDecimalIsTheSameWhateverItsTrailingZeros() {
        var vars = Map.<String, Object>of("prices", "[1.10,1.1,5.00,5.0,2]");
        assertThat(Templates.render("${distinct(prices)}", vars))
                .isEqualTo(List.of(new BigDecimal("1.10"), new BigDecimal("5.00"), 2));
        assertThat(Templates.render("${keys(groupBy(prices, p -> p))}", vars)).isEqualTo(List.of("1.1", "5.0", "2"));
    }

    @Test
    void decimalsAreWrittenAsTheyWereSent() {
        var vars = Map.<String, Object>of("text", "{\"total\":12500000.50}");
        assertThat(Templates.render("Total: ${jsonParse(text).total}", vars)).isEqualTo("Total: 12500000.50");
        assertThat(Templates.render("Sent: ${jsonStringify(jsonParse(text))}", vars)).isEqualTo("Sent: {\"total\":12500000.50}");
    }

    /** Digits that are not epoch milliseconds are a mistake to report, not a day in 1970. */
    @org.junit.jupiter.api.Test
    void aCompactDateIsNotReadAsEpochMilliseconds() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> io.mateu.workflow.template.Templates.render(
                "${formatDate(day, 'yyyy-MM-dd')}", java.util.Map.of("day", "20261206")))
                .hasStackTraceContaining("20261206");
        org.assertj.core.api.Assertions.assertThat(io.mateu.workflow.template.Templates.render(
                "${formatDate(day, 'yyyy-MM-dd')}", java.util.Map.of("day", "1765013400000"))).isEqualTo("2025-12-06");
    }

    /** A text and a number are two items, as they were; the decimals of a value are one, whatever their zeros. */
    @org.junit.jupiter.api.Test
    void distinctTellsATextFromTheDecimalItLooksLike() {
        org.assertj.core.api.Assertions.assertThat((java.util.List<?>) eval("distinct(jsonParse('[\"1.1\", 1.1, 1.10]'))")).hasSize(2);
    }
}
