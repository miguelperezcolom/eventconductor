package io.mateu.workflow.worker.camel;

import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskFailure;
import io.mateu.workflow.worker.api.TaskHandler;
import io.mateu.workflow.worker.camel.CamelWorkerProperties.Endpoint;
import io.mateu.workflow.worker.camel.CamelWorkerProperties.Exchange;
import org.apache.camel.ExchangePattern;
import org.apache.camel.ProducerTemplate;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sends one message to a configured Camel endpoint. A missing variable or a body that cannot be written
 * is a non-retryable failure; anything the endpoint throws, and a send or reply that takes longer than
 * the endpoint's {@code timeout}, is an ordinary exception, so the step's {@code retries} apply.
 */
public class CamelSendHandler implements TaskHandler<Map<String, Object>, Map<String, Object>> {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)}");

    private final String name;
    private final Endpoint endpoint;
    private final ProducerTemplate producer;
    private final org.apache.camel.Endpoint target;
    private final RateLimit rate;

    public CamelSendHandler(String name, Endpoint endpoint, org.apache.camel.CamelContext camel, ProducerTemplate producer) {
        this.name = name;
        this.endpoint = endpoint;
        this.producer = producer;
        var owner = "workflow.camel.endpoints." + name;
        if (endpoint.getUri() == null || endpoint.getUri().isBlank()) {
            throw new IllegalArgumentException(owner + ".uri is required");
        }
        if (endpoint.getExchange() == Exchange.IN_ONLY && endpoint.getResult() != null) {
            throw new IllegalArgumentException(owner + ".result needs exchange: in-out (an in-only send has no reply)");
        }
        if (endpoint.getTimeout() == null || endpoint.getTimeout().isNegative() || endpoint.getTimeout().isZero()) {
            throw new IllegalArgumentException(owner + ".timeout must be positive");
        }
        this.rate = RateLimit.parse(endpoint.getRate(), owner);
        try {
            // Resolves the component and parses the URI now: a typo or a missing component fails the startup.
            this.target = camel.getEndpoint(endpoint.getUri());
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(owner + ".uri: " + rootMessage(e)
                    + " (is the component, e.g. camel-sftp or camel-jms, on the classpath?)", e);
        }
        if (target == null) {
            throw new IllegalArgumentException(owner + ".uri: no Camel component for this URI on the classpath");
        }
    }

    @Override
    public Map<String, Object> handle(Map<String, Object> variables, TaskContext context) throws Exception {
        var values = variables == null ? Map.<String, Object>of() : variables;
        var body = body(values);
        var headers = new LinkedHashMap<String, Object>();
        endpoint.getHeaders().forEach((header, template) -> headers.put(header, render(template, values)));

        if (rate != null && !rate.acquire(endpoint.getTimeout())) {
            throw new IllegalStateException("camel endpoint '" + name + "' is at its rate limit (" + endpoint.getRate()
                    + "): no slot within " + endpoint.getTimeout());
        }
        var pattern = endpoint.getExchange() == Exchange.IN_OUT ? ExchangePattern.InOut : ExchangePattern.InOnly;
        var future = producer.asyncSend(target, exchange -> {
            exchange.setPattern(pattern);
            exchange.getIn().setBody(body);
            exchange.getIn().getHeaders().putAll(headers);
        });
        org.apache.camel.Exchange done;
        try {
            done = future.get(endpoint.getTimeout().toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            throw new IllegalStateException("camel endpoint '" + name + "' did not answer within " + endpoint.getTimeout());
        } catch (ExecutionException e) {
            throw new IllegalStateException("camel endpoint '" + name + "' failed: " + rootMessage(e), e.getCause());
        }
        if (done.getException() != null) {
            throw new IllegalStateException("camel endpoint '" + name + "' failed: " + rootMessage(done.getException()),
                    done.getException());
        }

        var output = new LinkedHashMap<String, Object>();
        var messageId = done.getIn().getMessageId();
        if (messageId != null) {
            output.put("camelMessageId", messageId);
        }
        if (endpoint.getResult() != null) {
            output.put(endpoint.getResult(), reply(done.getMessage()));
        }
        return output;
    }

    private Object body(Map<String, Object> values) {
        Object value;
        if (endpoint.getBody() == null) {
            value = values;
        } else {
            value = values.get(endpoint.getBody());
            if (value == null) {
                throw new TaskFailure("MISSING_PARAMETER", "the process has no variable '" + endpoint.getBody() + "'", false);
            }
        }
        try {
            return CamelPayloads.write(value, endpoint.getFormat(), endpoint.getXmlRoot());
        } catch (IllegalArgumentException e) {
            throw new TaskFailure("BAD_BODY", e.getMessage(), false);
        }
    }

    private Object reply(org.apache.camel.Message message) {
        var body = message.getBody();
        if (body == null) {
            return null;
        }
        if (!(body instanceof String) && !(body instanceof byte[]) && endpoint.getFormat() == CamelPayloads.Format.JSON
                && (body instanceof Map || body instanceof Iterable || body instanceof Number || body instanceof Boolean)) {
            return body; // already a value (a direct: route of the application)
        }
        try {
            return CamelPayloads.read(message.getBody(String.class), endpoint.getFormat());
        } catch (IllegalArgumentException e) {
            throw new TaskFailure("BAD_REPLY", "camel endpoint '" + name + "': " + e.getMessage(), false);
        }
    }

    /** {@code ${var}} → the variable's value; a missing variable is non-retryable. */
    static String render(String template, Map<String, Object> values) {
        if (template == null) {
            return null;
        }
        var matcher = PLACEHOLDER.matcher(template);
        var out = new StringBuilder();
        while (matcher.find()) {
            var value = values.get(matcher.group(1));
            if (value == null) {
                throw new TaskFailure("MISSING_PARAMETER", "the process has no variable '" + matcher.group(1) + "'", false);
            }
            matcher.appendReplacement(out, Matcher.quoteReplacement(String.valueOf(value)));
        }
        matcher.appendTail(out);
        return out.toString();
    }

    private static String rootMessage(Throwable e) {
        var root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage();
    }
}
