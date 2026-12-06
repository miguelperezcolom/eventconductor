package io.mateu.workflow.connectorgen;

import java.util.List;
import java.util.Set;

/**
 * What to generate from an OpenAPI document.
 *
 * @param id                the connector id; null takes it from the document's title
 * @param version           the connector version (from 1)
 * @param title             the connector title; null takes the document's
 * @param baseUrl           the API's base URL; null takes the document's first server
 * @param operations        only these operations (operationIds, or the generated names); empty means no filter
 * @param tags              only operations with one of these tags; empty means no filter
 * @param paths             only operations under a path matching one of these globs ({@code /v1/customers*},
 *                          {@code *} matches anything, {@code /**} any depth); empty means no filter
 * @param includeDeprecated keep operations the document marks deprecated (left out by default)
 * @param maxOutputs        at most this many outputs per operation (the response's top-level properties,
 *                          required ones first); the rest are listed in the file's notes
 */
public record GenerationOptions(String id, int version, String title, String baseUrl, Set<String> operations,
                                Set<String> tags, List<String> paths, boolean includeDeprecated, int maxOutputs) {

    public static final int DEFAULT_MAX_OUTPUTS = 12;

    public GenerationOptions {
        operations = operations == null ? Set.of() : Set.copyOf(operations);
        tags = tags == null ? Set.of() : Set.copyOf(tags);
        paths = paths == null ? List.of() : List.copyOf(paths);
        if (version < 1) {
            throw new IllegalArgumentException("The connector version is a whole number from 1 (was " + version + ").");
        }
        if (maxOutputs < 0) {
            throw new IllegalArgumentException("maxOutputs may not be negative (was " + maxOutputs + ").");
        }
    }

    /** Everything from the document, version 1. */
    public static GenerationOptions defaults() {
        return new GenerationOptions(null, 1, null, null, Set.of(), Set.of(), List.of(), false, DEFAULT_MAX_OUTPUTS);
    }

    public GenerationOptions withId(String newId) {
        return new GenerationOptions(newId, version, title, baseUrl, operations, tags, paths, includeDeprecated, maxOutputs);
    }

    public GenerationOptions withOperations(Set<String> newOperations) {
        return new GenerationOptions(id, version, title, baseUrl, newOperations, tags, paths, includeDeprecated, maxOutputs);
    }

    public GenerationOptions withTags(Set<String> newTags) {
        return new GenerationOptions(id, version, title, baseUrl, operations, newTags, paths, includeDeprecated, maxOutputs);
    }

    public GenerationOptions withPaths(List<String> newPaths) {
        return new GenerationOptions(id, version, title, baseUrl, operations, tags, newPaths, includeDeprecated, maxOutputs);
    }

    public GenerationOptions withBaseUrl(String newBaseUrl) {
        return new GenerationOptions(id, version, title, newBaseUrl, operations, tags, paths, includeDeprecated, maxOutputs);
    }

    public GenerationOptions withVersion(int newVersion) {
        return new GenerationOptions(id, newVersion, title, baseUrl, operations, tags, paths, includeDeprecated, maxOutputs);
    }

    public GenerationOptions withTitle(String newTitle) {
        return new GenerationOptions(id, version, newTitle, baseUrl, operations, tags, paths, includeDeprecated, maxOutputs);
    }

    public GenerationOptions withIncludeDeprecated(boolean include) {
        return new GenerationOptions(id, version, title, baseUrl, operations, tags, paths, include, maxOutputs);
    }

    public GenerationOptions withMaxOutputs(int newMaxOutputs) {
        return new GenerationOptions(id, version, title, baseUrl, operations, tags, paths, includeDeprecated, newMaxOutputs);
    }
}
