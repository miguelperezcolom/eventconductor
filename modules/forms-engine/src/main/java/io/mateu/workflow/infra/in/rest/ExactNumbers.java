package io.mateu.workflow.infra.in.rest;

import com.fasterxml.jackson.annotation.JacksonAnnotationsInside;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.util.ArrayList;
import java.util.LinkedHashMap;

/**
 * On the {@code Map<String, Object>} of answers of a request body: its decimals are read with the digits they were
 * sent with instead of through a {@code double}. Said on the field, and not on the application's JSON mapper, which
 * in an embedded forms engine is the application's own. The workflow engine's {@code ExactDecimals} is the same for
 * its variables; the two modules do not depend on each other.
 */
@Retention(RetentionPolicy.RUNTIME)
@JacksonAnnotationsInside
@JsonDeserialize(contentUsing = ExactNumbers.Reader.class)
@interface ExactNumbers {

    /** Any JSON value as the default reading gives it, but for its decimals, which are {@code BigDecimal}. */
    final class Reader extends ValueDeserializer<Object> {

        @Override
        public Object deserialize(JsonParser parser, DeserializationContext context) {
            switch (parser.currentToken()) {
                case VALUE_NUMBER_FLOAT -> {
                    return parser.isNaN() ? parser.getNumberValue() : parser.getDecimalValue();
                }
                case START_OBJECT -> {
                    var map = new LinkedHashMap<String, Object>();
                    while (parser.nextToken() == JsonToken.PROPERTY_NAME) {
                        var name = parser.currentName();
                        parser.nextToken();
                        map.put(name, deserialize(parser, context));
                    }
                    return map;
                }
                case START_ARRAY -> {
                    var list = new ArrayList<>();
                    while (parser.nextToken() != JsonToken.END_ARRAY) {
                        list.add(deserialize(parser, context));
                    }
                    return list;
                }
                default -> {
                    return context.readValue(parser, Object.class);
                }
            }
        }
    }
}
