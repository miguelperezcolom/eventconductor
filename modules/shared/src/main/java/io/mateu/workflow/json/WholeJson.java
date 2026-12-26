package io.mateu.workflow.json;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;

import java.io.IOException;
import java.math.BigDecimal;

/**
 * Reads text as JSON only when the <em>whole</em> text is one JSON value.
 *
 * <p>Process variables are strings, and several places read one as structure when it "looks like" JSON.
 * Jackson, by default, stops at the end of the first value and ignores whatever follows, so a plain
 * {@code readValue} turns {@code [4711] Login fails on Safari} into the list {@code [4711]} and
 * {@code {"a":1} <- sample} into the object {@code {"a":1}}: the rest of the text is silently gone. Every
 * such place reads through here instead, where anything after the first value is a parse error — and the
 * caller's "not JSON, keep the text" branch is what handles it.
 *
 * <p>Decimals are read exactly, as {@link BigDecimal} with the digits they were written with ({@code 1.10} stays
 * {@code 1.10}), never through a {@code double}, and {@link #write} and {@link #plain} write numbers without an
 * exponent: an amount goes through the engine as it came.
 */
public final class WholeJson {

    /** The longest a number may get written out without its exponent; past it, it keeps the exponent. */
    private static final int MAX_PLAIN_DIGITS = 1_000;

    private static final ObjectMapper EXACT = mapper(false);
    private static final ObjectMapper DECIMALS_KEPT = mapper(true);

    private static ObjectMapper mapper(boolean keepDecimals) {
        return JsonMapper.builder()
                .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .addModule(new SimpleModule("plain-numbers")
                        .addSerializer(new PlainNumber<>(BigDecimal.class, keepDecimals))
                        .addSerializer(new PlainNumber<>(Double.class, keepDecimals))
                        .addSerializer(new PlainNumber<>(Float.class, keepDecimals)))
                .build();
    }

    private static final ObjectReader VALUE = reader(EXACT);

    /** A reader of untyped values over {@code mapper}'s configuration that refuses trailing content. */
    public static ObjectReader reader(ObjectMapper mapper) {
        return mapper.readerFor(Object.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    /**
     * The value {@code text} is (a map, a list, a string, a number, a boolean or null).
     *
     * @throws JsonProcessingException when the text is not JSON, or is a JSON value followed by anything else
     */
    public static Object read(String text) throws JsonProcessingException {
        return VALUE.readValue(text);
    }

    /**
     * The first JSON value of {@code text}, whatever follows it — for the readers that always took
     * it so; a text that may be anything goes through {@link #read}.
     *
     * @throws JsonProcessingException when the text does not begin with a JSON value
     */
    public static Object readFirst(String text) throws JsonProcessingException {
        return EXACT.readValue(text, Object.class);
    }

    /** {@code value} as compact JSON, its numbers without an exponent. */
    public static String write(Object value) throws JsonProcessingException {
        return EXACT.writeValueAsString(value);
    }

    /**
     * As {@link #write}, a decimal staying a decimal when it is whole: {@code 2.0E7} is {@code 20000000.0}, not
     * {@code 20000000}. For JSON whose signature is checked after being read and written again, which tells the two apart.
     */
    public static String writeKeepingDecimals(Object value) throws JsonProcessingException {
        return DECIMALS_KEPT.writeValueAsString(value);
    }

    /** A number as text without an exponent: {@code 12500000.50}, not {@code 1.25000005E7}. */
    public static String plain(Number number) {
        BigDecimal decimal;
        if (number instanceof BigDecimal exact) {
            decimal = exact;
        } else if (number instanceof Double d && Double.isFinite(d) || number instanceof Float f && Float.isFinite(f)) {
            decimal = new BigDecimal(number.toString());
        } else {
            return String.valueOf(number);
        }
        // 1e999999999 is twelve characters; written out it is a thousand million.
        return Math.abs((long) decimal.scale()) > MAX_PLAIN_DIGITS ? number.toString() : decimal.toPlainString();
    }

    private static final class PlainNumber<T extends Number> extends StdSerializer<T> {

        private final boolean keepDecimals;

        PlainNumber(Class<T> type, boolean keepDecimals) {
            super(type);
            this.keepDecimals = keepDecimals;
        }

        @Override
        public void serialize(T value, JsonGenerator generator, SerializerProvider provider) throws IOException {
            if (value instanceof Double d && !Double.isFinite(d)) {
                generator.writeNumber(d);   // NaN and the infinities, quoted, as Jackson writes them
            } else if (value instanceof Float f && !Float.isFinite(f)) {
                generator.writeNumber(f);
            } else {
                var text = plain(value);
                generator.writeNumber(keepDecimals && text.chars().allMatch(c -> c == '-' || Character.isDigit(c))
                        ? text + ".0" : text);
            }
        }
    }

    private WholeJson() {
    }
}
