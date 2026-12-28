package io.mateu.workflow.infra.out.rest;

import io.mateu.workflow.application.out.RuleSource;
import io.mateu.workflow.application.services.RuleJsonMapper;
import io.mateu.workflow.domain.Rule;
import io.mateu.workflow.http.WholeAnswer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Fetches rules from the catalog's REST read API ({@code GET /rules},
 * {@code GET /rules/&#123;id&#125;}). Plain JDK HttpClient — no framework needed.
 * Usually wrapped in a CachingRuleSource.
 */
public class RestRuleSource implements RuleSource {

    private static final Logger log = LoggerFactory.getLogger(RestRuleSource.class);
    /** {@code user:password@} after the scheme, up to the last @ before the path. */
    private static final Pattern USER_INFO = Pattern.compile("^([a-zA-Z][a-zA-Z0-9+.-]*://)[^/?#]*@");

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private final String baseUrl;
    private final RuleJsonMapper ruleJsonMapper;
    /** The {@code Authorization} header of every request; null for a catalog that asks for none. */
    private final String authorization;

    public RestRuleSource(String baseUrl, RuleJsonMapper ruleJsonMapper) {
        this(baseUrl, ruleJsonMapper, null);
    }

    /** With the {@code Authorization} header to send: see {@link #basic} and {@link #bearer}. */
    public RestRuleSource(String baseUrl, RuleJsonMapper ruleJsonMapper, String authorization) {
        var url = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        // The user and password have settings of their own.
        this.baseUrl = USER_INFO.matcher(url).replaceFirst("$1");
        if (!this.baseUrl.equals(url)) {
            log.warn("The user and password written in rules.catalog.url are not used:"
                    + " set rules.catalog.username and rules.catalog.password");
        }
        this.ruleJsonMapper = ruleJsonMapper;
        this.authorization = authorization;
    }

    /** HTTP Basic, for the constructor. */
    public static String basic(String username, String password) {
        return "Basic " + Base64.getEncoder().encodeToString(
                (username + ":" + (password == null ? "" : password)).getBytes(StandardCharsets.UTF_8));
    }

    /** A bearer token, for the constructor. */
    public static String bearer(String token) {
        var trimmed = token.strip();
        if (!trimmed.chars().allMatch(c -> c > ' ' && c < 127)) {
            throw new IllegalArgumentException("rules.catalog.token has characters a token cannot have");
        }
        return "Bearer " + trimmed;
    }

    @Override
    public Optional<Rule> findById(String id) {
        var response = get("/rules/" + id);
        if (response.statusCode() == 404) {
            return Optional.empty();
        }
        checkOk(response);
        return Optional.of(ruleJsonMapper.toRule(response.body()));
    }

    @Override
    public List<Rule> findAll() {
        var response = get("/rules");
        checkOk(response);
        return ruleJsonMapper.toRuleList(response.body());
    }

    private HttpResponse<String> get(String path) {
        try {
            var request = HttpRequest.newBuilder(URI.create(baseUrl + path))
                    .timeout(Duration.ofSeconds(30))
                    .GET();
            if (authorization != null) {
                request.header("Authorization", authorization);
            }
            return WholeAnswer.send(httpClient, request.build());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while calling the rule catalog", e);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("The address in rules.catalog.url, or the rule id asked for, does not make a valid URL");
        } catch (Exception e) {
            throw new IllegalStateException("Cannot reach the rule catalog at " + baseUrl, e);
        }
    }

    private void checkOk(HttpResponse<String> response) {
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Rule catalog returned " + response.statusCode() + " for " + response.uri()
                    + (response.statusCode() != 401 && response.statusCode() != 403 ? "" : authorization == null
                    ? ": it asks for credentials (rules.catalog.username and rules.catalog.password, or rules.catalog.token)"
                    : ": it did not accept the credentials in rules.catalog"));
        }
    }
}
