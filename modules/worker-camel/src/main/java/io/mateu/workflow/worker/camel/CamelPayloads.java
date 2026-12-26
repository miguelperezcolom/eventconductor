package io.mateu.workflow.worker.camel;

import io.mateu.workflow.json.WholeJson;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.csv.CsvMapper;
import com.fasterxml.jackson.dataformat.csv.CsvSchema;
import com.fasterxml.jackson.dataformat.xml.XmlMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Writes a process value as a message body and reads a message body back, in one of the payload formats
 * worker-camel and trigger-camel share. A value that is already text is sent as it is — except JSON text
 * with {@code xml} or {@code csv}, which is converted (process variables travel as text).
 */
public final class CamelPayloads {

    /** How a body is written and read. */
    public enum Format {
        /** Objects and arrays as JSON; a body that is a JSON object or array is parsed, anything else stays text. */
        JSON,
        /** Text both ways. */
        TEXT,
        /** An object as an XML document (root element {@code xmlRoot}); an XML body is read into an object. */
        XML,
        /** A list of objects as CSV with a header row; a CSV body (header row first) is read into a list of objects. */
        CSV
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    /** No DTDs, no external entities: an XML body comes from outside (XXE). */
    private static final XmlMapper XML = hardenedXml();
    private static final CsvMapper CSV = new CsvMapper();

    private CamelPayloads() {
    }

    private static XmlMapper hardenedXml() {
        var input = javax.xml.stream.XMLInputFactory.newFactory();
        input.setProperty(javax.xml.stream.XMLInputFactory.SUPPORT_DTD, false);
        input.setProperty(javax.xml.stream.XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        return new XmlMapper(new com.fasterxml.jackson.dataformat.xml.XmlFactory(input));
    }

    /** The body for a value; {@link IllegalArgumentException} when the value does not fit the format. */
    public static String write(Object value, Format format, String xmlRoot) {
        if (value instanceof String text) {
            if ((format == Format.XML || format == Format.CSV) && looksLikeJson(text)) {
                // Process variables travel as text: a list or object kept as JSON is converted, not sent as JSON.
                try {
                    value = WholeJson.read(text.strip());
                } catch (JsonProcessingException notJson) {
                    return text;
                }
            } else {
                return text;
            }
        }
        try {
            return switch (format) {
                case TEXT -> String.valueOf(value);
                case JSON -> JSON.writeValueAsString(value);
                case XML -> XML.writer().withRootName(xmlRoot == null || xmlRoot.isBlank() ? "message" : xmlRoot)
                        .writeValueAsString(value);
                case CSV -> csv(value);
            };
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("could not write the body as " + format + ": " + e.getOriginalMessage(), e);
        }
    }

    /** The value of a body: parsed for JSON (when it is JSON), XML and CSV; text otherwise. */
    public static Object read(String text, Format format) {
        if (text == null) {
            return null;
        }
        switch (format) {
            case TEXT:
                return text;
            case JSON: {
                var trimmed = text.strip();
                if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                    try {
                        return WholeJson.read(trimmed);
                    } catch (JsonProcessingException notJson) {
                        return text;
                    }
                }
                return text;
            }
            case XML:
                try {
                    return XML.readValue(text, Object.class);
                } catch (JsonProcessingException e) {
                    throw new IllegalArgumentException("the body is not XML: " + e.getOriginalMessage(), e);
                }
            case CSV:
                try (var rows = CSV.readerFor(Map.class).with(CsvSchema.emptySchema().withHeader()).<Map<String, String>>readValues(text)) {
                    var list = new ArrayList<Map<String, String>>();
                    rows.forEachRemaining(list::add);
                    return list;
                } catch (Exception e) {
                    throw new IllegalArgumentException("the body is not CSV with a header row: " + e.getMessage(), e);
                }
            default:
                throw new IllegalStateException(String.valueOf(format));
        }
    }

    private static boolean looksLikeJson(String text) {
        var trimmed = text.strip();
        return trimmed.startsWith("{") || trimmed.startsWith("[");
    }

    private static String csv(Object value) throws JsonProcessingException {
        Object rows = value;
        if (value instanceof Map<?, ?> single) {
            rows = List.of(single);
        }
        if (!(rows instanceof List<?> list) || list.stream().anyMatch(row -> !(row instanceof Map))) {
            throw new IllegalArgumentException("a CSV body is a list of objects (rows), not " + value.getClass().getSimpleName());
        }
        var columns = new LinkedHashMap<String, Boolean>();
        for (var row : list) {
            ((Map<?, ?>) row).keySet().forEach(key -> columns.put(String.valueOf(key), true));
        }
        var schema = CsvSchema.builder();
        columns.keySet().forEach(schema::addColumn);
        return CSV.writer(schema.build().withHeader()).writeValueAsString(list);
    }
}
