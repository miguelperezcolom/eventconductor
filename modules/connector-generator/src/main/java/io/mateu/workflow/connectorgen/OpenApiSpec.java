package io.mateu.workflow.connectorgen;

import com.fasterxml.jackson.databind.JsonNode;

import java.net.URI;

/**
 * A loaded OpenAPI document.
 *
 * @param document the parsed document
 * @param source   how to name it in messages and in the generated file's header: a file name, or the URL
 *                 without its query and user info (which may hold a token)
 * @param location the URL it was fetched from, which a relative server URL resolves against; null for a file
 */
public record OpenApiSpec(JsonNode document, String source, URI location) {
}
