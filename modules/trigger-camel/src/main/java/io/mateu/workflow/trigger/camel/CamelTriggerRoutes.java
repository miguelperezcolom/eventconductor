package io.mateu.workflow.trigger.camel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.domain.aggregates.InboundEvent;
import io.mateu.workflow.time.EngineClock;
import io.mateu.workflow.worker.camel.CamelPayloads;
import io.mateu.workflow.worker.camel.CamelPayloads.Format;
import io.mateu.workflow.trigger.camel.CamelTriggersProperties.Trigger;
import org.apache.camel.CamelContext;
import org.apache.camel.Exchange;
import org.apache.camel.Route;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.spi.SupervisingRouteController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * One route per configured trigger: {@code from(uri)} → an {@link InboundEvent} handed to the engine on
 * the consumer's thread. The event's source is {@code camel://<name>} and its id the configured header
 * (or Camel's message id; for files, name + length + modified time), so the engine's receipts make a
 * redelivered message a duplicate.
 *
 * <p>The hand-over is synchronous: when the engine refuses or is unreachable the exception goes back to
 * Camel's consumer — a JMS message is redelivered (transacted / client-ack), a file is left in place —
 * instead of being acknowledged and lost.
 */
public class CamelTriggerRoutes extends RouteBuilder {

    public static final String DEFAULT_TYPE = "eventconductor.camel.message";
    public static final String ROUTE_PREFIX = "eventconductor-trigger-";
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Map<String, Trigger> triggers;
    private final Consumer<InboundEvent> engine;
    private final boolean autoStartup;

    public CamelTriggerRoutes(Map<String, Trigger> triggers, Consumer<InboundEvent> engine, boolean autoStartup) {
        this.triggers = new LinkedHashMap<>(triggers == null ? Map.of() : triggers);
        this.engine = engine;
        this.autoStartup = autoStartup;
        this.triggers.forEach((name, trigger) -> {
            var owner = "workflow.camel.triggers." + name;
            if (!name.matches("[a-z0-9][a-z0-9-]*")) {
                throw new IllegalArgumentException(owner + ": a trigger name is lower case letters, digits and '-'");
            }
            if (blank(trigger.getFrom())) {
                throw new IllegalArgumentException(owner + ".from is required");
            }
            if (blank(trigger.getDestination())) {
                throw new IllegalArgumentException(owner + ".destination is required");
            }
            if (blank(trigger.getType())) {
                throw new IllegalArgumentException(owner + ".type must not be blank");
            }
        });
    }

    /** Checks every consumer URI against the context's components, then adds the routes. */
    public void addTo(CamelContext camel) throws Exception {
        check(camel);
        camel.addRoutes(this);
    }

    /** Fails on a consumer URI the context's components do not take. */
    void check(CamelContext camel) {
        triggers.forEach((name, trigger) -> {
            try {
                camel.getEndpoint(trigger.getFrom());
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("workflow.camel.triggers." + name + ".from: " + rootMessage(e)
                        + " (is the component, e.g. camel-jms or camel-sftp, on the classpath?)", e);
            }
        });
    }

    /**
     * Adds the routes to a context that may be running already, one by one. A supervising route controller takes them
     * on, but does not start the ones added this late unless it has an initial delay: they are started through it, and
     * one that does not start is left to it.
     */
    void add(CamelContext camel) throws Exception {
        var supervising = camel.getRouteController() instanceof SupervisingRouteController controller ? controller : null;
        // They do not start in a context told not to start its routes, which is what a supervised one always says.
        var starts = autoStartup && (camel.isAutoStartup() || supervising != null);
        for (var trigger : triggers.entrySet()) {
            camel.addRoutes(new CamelTriggerRoutes(Map.of(trigger.getKey(), trigger.getValue()), engine, starts));
            if (starts && supervising != null && camel.isStarted()) {
                start(trigger.getKey(), camel, supervising);
            }
        }
    }

    private void start(String name, CamelContext camel, SupervisingRouteController supervising) throws Exception {
        var id = ROUTE_PREFIX + name;
        // Not one that the supervision is told to leave out: Camel starts it as an ordinary route.
        var supervised = camel.getRoute(id).getProperties().containsKey(Route.SUPERVISED);
        if (supervised && supervising.getInitialDelay() > 0) {
            return;
        }
        try {
            supervising.startRoute(id);
        } catch (Exception e) {
            if (!supervised) {
                throw e;
            }
            log.warn("Camel trigger '{}' did not start and is supervised: Camel tries it again ({})", name, rootMessage(e));
        }
    }

    @Override
    public void configure() {
        triggers.forEach((name, trigger) -> from(trigger.getFrom())
                .routeId(ROUTE_PREFIX + name)
                .autoStartup(autoStartup)
                .process(exchange -> engine.accept(event(name, trigger, exchange))));
    }

    List<String> names() {
        return List.copyOf(triggers.keySet());
    }

    static InboundEvent event(String name, Trigger trigger, Exchange exchange) {
        var message = exchange.getIn();
        String id = trigger.getIdHeader() == null ? defaultId(message)
                : message.getHeader(trigger.getIdHeader(), String.class);
        if (blank(id)) {
            throw new IllegalStateException("camel trigger '" + name + "': the message has no id"
                    + (trigger.getIdHeader() == null ? "" : " (header " + trigger.getIdHeader() + " is missing)"));
        }
        var key = trigger.getKeyHeader() == null ? null : message.getHeader(trigger.getKeyHeader(), String.class);
        var headers = new LinkedHashMap<String, Object>();
        message.getHeaders().forEach((header, value) -> {
            if (value instanceof CharSequence || value instanceof Number || value instanceof Boolean) {
                headers.put(header, value instanceof CharSequence ? value.toString() : value);
            }
        });
        var data = new LinkedHashMap<String, Object>();
        data.put("trigger", name);
        data.put("body", body(message.getBody() == null ? null : message.getBody(String.class), trigger.getFormat()));
        data.put("headers", headers);
        String json;
        try {
            json = JSON.writeValueAsString(data);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("camel trigger '" + name + "': could not write the event: " + e.getOriginalMessage(), e);
        }
        return new InboundEvent(trigger.getDestination(), id, "camel://" + name, trigger.getType(), key,
                EngineClock.instant().toString(), key, "application/json", json, Map.of());
    }

    /**
     * Camel's message id, except for the file components (file, ftp, sftp), whose message id is random per
     * poll: there it is {@code <name>:<length>:<modified millis>}, so the same file seen again is a duplicate
     * and a replaced file of the same name is new — as with {@code trigger-files}.
     */
    static String defaultId(org.apache.camel.Message message) {
        var fileName = message.getHeader("CamelFileName", String.class);
        if (fileName != null) {
            return fileName + ":" + message.getHeader("CamelFileLength", "", String.class) + ":"
                    + message.getHeader("CamelFileLastModified", "", String.class);
        }
        return message.getMessageId();
    }

    /** The body as Camel's type converters read it (a file, a stream, bytes, text), in the trigger's format. */
    static Object body(String text, Format format) {
        return CamelPayloads.read(text, format);
    }

    private static String rootMessage(Throwable e) {
        var root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage();
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
