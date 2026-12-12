package io.mateu.workflow.domain.services;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.dialect.Dialect;
import com.networknt.schema.dialect.Dialects;
import com.networknt.schema.keyword.AnnotationKeyword;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * An event's data checked against the payload schema of the AsyncAPI message its trigger names
 * ({@code EventTrigger.messageSchema}): JSON Schema draft-07, AsyncAPI's own keywords read as annotations, local
 * {@code $ref}s resolved into the {@code components} the schema carries. Compiled schemas are cached by their text.
 */
public final class MessageSchemas {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SchemaRegistry REGISTRY = SchemaRegistry.withDialect(dialect());
    private static final Map<String, Schema> CACHE = new ConcurrentHashMap<>();

    private MessageSchemas() {
    }

    private static Dialect dialect() {
        var builder = Dialect.builder(Dialects.getDraft7());
        for (var keyword : List.of("discriminator", "externalDocs", "deprecated", "components", "$defs", "examples", "x-parser-schema-id")) {
            builder.keyword(new AnnotationKeyword(keyword));
        }
        return builder.build();
    }

    /** What is wrong with {@code data} (already parsed: a map, list, text or number); empty when it fits or there is no schema. */
    public static List<String> problems(Map<String, Object> schema, Object data) {
        if (schema == null || schema.isEmpty()) {
            return List.of();
        }
        try {
            var text = JSON.writeValueAsString(schema);
            var compiled = CACHE.computeIfAbsent(text, t -> REGISTRY.getSchema(t, InputFormat.JSON));
            if (CACHE.size() > 500) CACHE.clear();
            var problems = new ArrayList<String>();
            for (var error : compiled.validate(JSON.writeValueAsString(data), InputFormat.JSON)) {
                problems.add(String.valueOf(error.getInstanceLocation()).replaceFirst("^\\$", "data") + ": "
                        + error.getMessage().replaceFirst("^\\$[^:]*: ", ""));
            }
            return problems;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return List.of("the message could not be read as JSON: " + e.getOriginalMessage());
        }
    }
}
