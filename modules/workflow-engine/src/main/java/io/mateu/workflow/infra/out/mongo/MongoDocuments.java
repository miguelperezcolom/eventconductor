package io.mateu.workflow.infra.out.mongo;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.bson.Document;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * How the Mongo stores keep what they keep: one document per value, {@code _id} its id, {@code json} the
 * value itself as JSON, and next to it only the fields a query needs — promoted, typed (times as BSON dates,
 * UTC), and indexed where a query reads them. The value is read back from {@code json} alone, so a promoted
 * field is never a second source of truth, and a map key with a dot or a dollar in it (variables have them)
 * is never a BSON field name.
 */
public final class MongoDocuments {

    static final String JSON = "json";

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false)
            .configure(SerializationFeature.FAIL_ON_EMPTY_BEANS, false)
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
            .setVisibility(PropertyAccessor.ALL, JsonAutoDetect.Visibility.NONE)
            .setVisibility(PropertyAccessor.FIELD, JsonAutoDetect.Visibility.ANY)
            .setVisibility(PropertyAccessor.CREATOR, JsonAutoDetect.Visibility.ANY)
            .setAnnotationIntrospector(new StateIntrospector());

    /**
     * A document is the value's state, field by field: a {@code @JsonIgnore} meant for the value's API
     * representation (a derived {@code isIteration()} hiding the {@code iteration} field with it) must not
     * drop a field here. Only the events an aggregate has not sent yet stay out — a save sends them.
     */
    private static final class StateIntrospector extends com.fasterxml.jackson.databind.introspect.JacksonAnnotationIntrospector {
        @Override
        public boolean hasIgnoreMarker(com.fasterxml.jackson.databind.introspect.AnnotatedMember member) {
            return member instanceof com.fasterxml.jackson.databind.introspect.AnnotatedField field
                    && field.getDeclaringClass() == io.mateu.workflow.ddd.AggregateRoot.class;
        }
    }

    private MongoDocuments() {
    }

    /** A document for {@code value}, with {@code fields} promoted next to it (LocalDateTime/Instant become dates). */
    public static Document of(String id, Object value, Object... fields) {
        var document = new Document("_id", id);
        document.put(JSON, toJson(value));
        for (int i = 0; i + 1 < fields.length; i += 2) {
            document.put((String) fields[i], bson(fields[i + 1]));
        }
        return document;
    }

    public static com.fasterxml.jackson.databind.node.ObjectNode tree(Object value) {
        return MAPPER.valueToTree(value);
    }

    public static com.fasterxml.jackson.databind.JsonNode node(Object value) {
        return MAPPER.valueToTree(value);
    }

    public static com.fasterxml.jackson.databind.node.ObjectNode tree(String json) {
        try {
            return (com.fasterxml.jackson.databind.node.ObjectNode) MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot read a document from MongoDB", e);
        }
    }

    public static <T> T treeToValue(com.fasterxml.jackson.databind.JsonNode node, Class<T> type) {
        try {
            return MAPPER.treeToValue(node, type);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot read " + type.getName() + " from MongoDB", e);
        }
    }

    public static <T> T read(Document document, Class<T> type) {
        return document == null ? null : fromJson(document.getString(JSON), type);
    }

    public static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot write " + value.getClass().getName() + " for MongoDB", e);
        }
    }

    public static <T> T fromJson(String json, Class<T> type) {
        try {
            return json == null ? null : MAPPER.readValue(json, type);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot read " + type.getName() + " from MongoDB", e);
        }
    }

    public static <T> T fromJson(String json, TypeReference<T> type) {
        try {
            return json == null ? null : MAPPER.readValue(json, type);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot read " + type.getType() + " from MongoDB", e);
        }
    }

    /** A value as BSON stores it: times as dates (the engine's LocalDateTime read as UTC), everything else as is. */
    public static Object bson(Object value) {
        if (value instanceof LocalDateTime time) {
            return Date.from(time.toInstant(ZoneOffset.UTC));
        }
        if (value instanceof Instant instant) {
            return Date.from(instant);
        }
        if (value instanceof Enum<?> e) {
            return e.name();
        }
        return value;
    }

    public static LocalDateTime localDateTime(Date date) {
        return date == null ? null : LocalDateTime.ofInstant(date.toInstant(), ZoneOffset.UTC);
    }

    public static Query byId(String id) {
        return Query.query(Criteria.where("_id").is(id));
    }

    public static Map<String, Object> fields(Object... pairs) {
        var map = new LinkedHashMap<String, Object>();
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            map.put((String) pairs[i], bson(pairs[i + 1]));
        }
        return map;
    }
}
