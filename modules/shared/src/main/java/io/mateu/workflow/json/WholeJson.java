package io.mateu.workflow.json;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;

/**
 * Reads text as JSON only when the <em>whole</em> text is one JSON value.
 *
 * <p>Process variables are strings, and several places read one as structure when it "looks like" JSON.
 * Jackson, by default, stops at the end of the first value and ignores whatever follows, so a plain
 * {@code readValue} turns {@code [4711] Login fails on Safari} into the list {@code [4711]} and
 * {@code {"a":1} <- sample} into the object {@code {"a":1}}: the rest of the text is silently gone. Every
 * such place reads through here instead, where anything after the first value is a parse error — and the
 * caller's "not JSON, keep the text" branch is what handles it.
 */
public final class WholeJson {

    private static final ObjectReader VALUE = reader(new ObjectMapper());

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

    private WholeJson() {
    }
}
