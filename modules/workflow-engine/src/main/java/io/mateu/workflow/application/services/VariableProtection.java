package io.mateu.workflow.application.services;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.mateu.workflow.crypto.SensitiveNames;
import io.mateu.workflow.crypto.SensitivePayloads;
import io.mateu.workflow.crypto.VariableEncryption;
import io.mateu.workflow.crypto.VariableEnvelope;
import io.mateu.workflow.domain.aggregates.Variable;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

import static io.mateu.core.infra.JsonSerializer.listFromJson;
import static io.mateu.core.infra.JsonSerializer.pojoFromJson;
import static io.mateu.core.infra.JsonSerializer.toJson;

/**
 * Sealing and opening at the engine's boundaries — the one place the repositories, the outbox, the
 * relay and the broker publishers go through, so the domain keeps working on plaintext and every write
 * that leaves the process is sealed the same way (see VARIABLE-ENCRYPTION-PLAN.md).
 *
 * <ul>
 *   <li>A list of variables (a process's or a step's row): the value of each sensitive one sealed, the
 *       names in clear.</li>
 *   <li>A blob that may embed values in shapes no policy can name (a sync reply, a forEach scope or
 *       collected output): sealed whole when the process has anything sensitive.</li>
 *   <li>An event (an outbox row, a broker message): every {@code {name, value}} in it sealed, by the
 *       policy of the process it names.</li>
 * </ul>
 *
 * Opening needs no policy: anything sealed is opened, anything else passes through.
 */
@Component
public class VariableProtection {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final SensitiveVariablePolicies policies;

    /** Whether a value that does not open is left sealed, to be shown masked, instead of failing. */
    private final boolean toShow;

    @org.springframework.beans.factory.annotation.Autowired
    public VariableProtection(SensitiveVariablePolicies policies) {
        this(policies, false);
    }

    private VariableProtection(SensitiveVariablePolicies policies, boolean toShow) {
        this.policies = policies;
        this.toShow = toShow;
    }

    /**
     * This one for what is only listed or shown: a value that does not open stays sealed, and every view shows a
     * sealed value masked. Never for a process somebody is going to act on.
     */
    public VariableProtection toShow() {
        return new VariableProtection(policies, true);
    }

    private String opened(String value) {
        return toShow ? encryption().openIfPossible(value) : encryption().open(value);
    }

    /**
     * A value as it is stored or sent. Inside the engine every value is in clear, so one that looks sealed and does
     * not open is somebody's text: it is sealed as the text it is, or whoever reads it back would take it for a value
     * whose key is missing. Without keys it cannot be told apart later, and is refused.
     */
    private String kept(String value, boolean sensitive) {
        if (VariableEnvelope.isSealed(value) && !encryption().opens(value)) {
            if (!encryption().enabled()) {
                throw notReadable("A value");
            }
            return encryption().sealText(value);
        }
        return sensitive ? encryption().seal(value) : value;
    }

    private static io.mateu.workflow.input.InputLimits.InputRejectedException notReadable(String what) {
        return new io.mateu.workflow.input.InputLimits.InputRejectedException(what + " starts with '"
                + VariableEnvelope.PREFIX + "', which marks an encrypted value, and does not open with the keys configured here");
    }

    /** Refuses, at a door, variables that look sealed and do not open here. */
    public void refuseUnreadable(List<Variable> variables) {
        if (variables == null) {
            return;
        }
        for (var variable : variables) {
            if (variable != null && VariableEnvelope.isSealed(variable.value()) && !encryption().opens(variable.value())) {
                throw notReadable("The value of variable '" + variable.name() + "'");
            }
        }
    }

    /** No policies, no encryption — for code built outside Spring. */
    public static VariableProtection none() {
        return new VariableProtection(SensitiveVariablePolicies.none());
    }

    public SensitiveVariablePolicies policies() {
        return policies;
    }

    private VariableEncryption encryption() {
        return policies.encryption();
    }

    /**
     * Whether these names call for sealing. Fails closed: a process whose definition declares sensitive
     * variables is never written in clear because the keys went missing (the startup check normally stops
     * that engine first; this holds when it could not run, e.g. the database was down at boot).
     */
    private boolean active(SensitiveNames names) {
        if (names == null || names.isEmpty()) {
            return false;
        }
        if (!encryption().enabled()) {
            throw new io.mateu.workflow.crypto.EncryptionConfigurationException("Refusing to store sensitive variables "
                    + names.patterns() + " in clear: no encryption key is configured (workflow.encryption.keys.<id>).");
        }
        return true;
    }

    // ── variables ─────────────────────────────────────────────────────────────────

    /** The variables as their row stores them: JSON, sensitive values sealed. */
    public String variablesJson(List<Variable> variables, SensitiveNames names) {
        boolean active = active(names);
        if (variables == null || !active && variables.stream().noneMatch(v -> v != null && VariableEnvelope.isSealed(v.value()))) {
            return toJson(variables);
        }
        var sealed = new ArrayList<Variable>(variables.size());
        for (var variable : variables) {
            sealed.add(variable == null ? null
                    : new Variable(variable.name(), kept(variable.value(), active && names.test(variable.name()))));
        }
        return toJson(sealed);
    }

    /** The variables of a row, opened. */
    public List<Variable> variablesFromJson(String json) {
        var variables = listFromJson(json, Variable.class);
        if (variables == null || !SensitivePayloads.containsSealed(json)) {
            return variables;
        }
        return open(variables);
    }

    /** The variables with every sealed value opened. */
    public List<Variable> open(List<Variable> variables) {
        if (variables == null) {
            return null;
        }
        var opened = new ArrayList<Variable>(variables.size());
        for (var variable : variables) {
            opened.add(variable != null && VariableEnvelope.isSealed(variable.value())
                    ? new Variable(variable.name(), opened(variable.value()))
                    : variable);
        }
        return opened;
    }

    /** The {@code dtos.Variable}s with every sealed value opened. */
    public List<io.mateu.workflow.dtos.Variable> openDtos(List<io.mateu.workflow.dtos.Variable> variables) {
        if (variables == null || variables.stream().noneMatch(v -> v != null && VariableEnvelope.isSealed(v.value()))) {
            return variables;
        }
        return variables.stream()
                .map(v -> v != null && VariableEnvelope.isSealed(v.value())
                        ? new io.mateu.workflow.dtos.Variable(v.name(), encryption().open(v.value())) : v)
                .toList();
    }

    /** The {@code dtos.Variable}s with the sensitive values sealed. */
    public List<io.mateu.workflow.dtos.Variable> sealDtos(List<io.mateu.workflow.dtos.Variable> variables, SensitiveNames names) {
        boolean active = active(names);
        if (variables == null) {
            return null;
        }
        return variables.stream()
                .map(v -> v != null && (active && names.test(v.name()) || VariableEnvelope.isSealed(v.value()))
                        ? new io.mateu.workflow.dtos.Variable(v.name(), kept(v.value(), active && names.test(v.name()))) : v)
                .toList();
    }

    // ── blobs ─────────────────────────────────────────────────────────────────────

    /** A blob sealed whole when the process has anything sensitive; as it is otherwise. */
    public String sealBlob(String blob, SensitiveNames names) {
        return blob == null ? null : kept(blob, active(names));
    }

    /** A blob opened when it was sealed. */
    public String openBlob(String blob) {
        return opened(blob);
    }

    /** The label of an iteration read back, masked when it is made from a sensitive variable. */
    public String label(String stored, String stepJson, String processId) {
        var label = openBlob(stored);
        if (label == null || !VariableEnvelope.isSealed(stored) || io.mateu.workflow.analysis.SensitiveVariableRules.MASK.equals(label)) {
            return label;
        }
        var step = pojoFromJson(stepJson, io.mateu.workflow.domain.aggregates.Step.class);
        // A compensation's run carries the label of the iteration it undoes, and not the forEach it came from.
        return step == null || step.forEach() == null
                || io.mateu.workflow.domain.services.MultiInstance.labelIsSensitive(step.forEach(), policies.ofProcessId(processId))
                ? io.mateu.workflow.analysis.SensitiveVariableRules.MASK : label;
    }

    // ── events ────────────────────────────────────────────────────────────────────

    /** An outbox payload or a message body: the variables in it sealed, by the policy of the process it names. */
    public String sealPayload(String json, SensitiveNames names) {
        return asText(active(names) ? sealLogLine(SensitivePayloads.sealVariables(json, names, encryption())) : json);
    }

    /** A line for the process log on its way there may quote a value; it is masked where it is stored, not before. */
    private String sealLogLine(String json) {
        if (json == null || !json.contains("\"messageType\"")) {
            return json;
        }
        try {
            var tree = JSON.readTree(json);
            return sealLogLine(tree) ? JSON.writeValueAsString(tree) : json;
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Could not read a payload to seal it: " + e.getClass().getSimpleName());
        }
    }

    private boolean sealLogLine(com.fasterxml.jackson.databind.JsonNode tree) {
        if (!isLogLine(tree)) {
            return false;
        }
        ((com.fasterxml.jackson.databind.node.ObjectNode) tree).put("message", encryption().seal(tree.get("message").asText()));
        return true;
    }

    private static boolean isLogLine(com.fasterxml.jackson.databind.JsonNode tree) {
        return tree.isObject() && tree.has("taskExecutionId") && tree.has("messageType") && tree.path("message").isTextual();
    }

    /** {@code json} with what looks sealed in it and is not {@link #kept} as the text it is. */
    private String asText(String json) {
        if (!SensitivePayloads.containsSealed(json)) {
            return json;
        }
        try {
            var tree = JSON.readTree(json);
            return SensitivePayloads.replaceSealedLooking(tree, text -> kept(text, false)) ? JSON.writeValueAsString(tree) : json;
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Could not read a payload to seal it: " + e.getClass().getSimpleName());
        }
    }

    private static String processIdOf(String json) {
        try {
            var id = JSON.readTree(json).get("processId");
            return id == null || !id.isTextual() ? null : id.asText();
        } catch (java.io.IOException e) {
            return null; // the opening says what is wrong with it
        }
    }

    /** A payload with every sealed value opened. */
    public String openPayload(String json) {
        if (SensitivePayloads.containsSealed(json)) {
            policies.sealedValueSeen(processIdOf(json));
        }
        return SensitivePayloads.open(json, encryption());
    }

    /**
     * An event about to leave the engine (a broker message): a copy with the variables it carries sealed,
     * by the policy of the process — or definition — it names; the event itself when nothing is sealed.
     */
    public <E> E sealEvent(E event) {
        return sealEvent(event, true);
    }

    /** {@link #sealEvent}, for an event put aside as it came: a value whose key is missing here must open later. */
    public <E> E sealEventAsReceived(E event) {
        return sealEvent(event, false);
    }

    /**
     * An event sent with its values open, for a reader that does not open them. Only a text that looks sealed and is
     * not goes sealed: whoever does open what it reads gets that text back, instead of failing on it.
     */
    @SuppressWarnings("unchecked")
    public <E> E keepText(E event) {
        if (event == null || !encryption().enabled()) {
            return event;
        }
        var json = toJson(event);
        var kept = asText(json);
        return kept.equals(json) ? event : (E) pojoFromJson(kept, event.getClass());
    }

    @SuppressWarnings("unchecked")
    private <E> E sealEvent(E event, boolean ownText) {
        if (event == null || !encryption().enabled()) {
            return event;
        }
        var json = toJson(event);
        if (json == null || (!SensitivePayloads.containsSealed(json) && !json.contains("\"value\"") && !json.contains("\"variableMapping\"") && !json.contains("\"messageType\""))) {
            return event;
        }
        try {
            var tree = JSON.readTree(json);
            var names = policies.ofPayload(tree);
            boolean changed = !names.isEmpty() && SensitivePayloads.sealVariablesIn(tree, names, encryption());
            changed |= !names.isEmpty() && sealLogLine(tree);
            if (ownText && SensitivePayloads.containsSealed(json)) {
                changed |= SensitivePayloads.replaceSealedLooking(tree, text -> kept(text, false));
            }
            if (!changed) {
                return event;
            }
            return (E) pojoFromJson(JSON.writeValueAsString(tree), event.getClass());
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Could not seal the variables of a " + event.getClass().getSimpleName()
                    + ": " + e.getClass().getSimpleName());
        }
    }

    /**
     * An event as a log line may print it: its {@code toString()} when nothing is encrypted (no definition
     * can declare sensitive variables then); otherwise its type and JSON with every sensitive or sealed
     * value replaced by the mask — the engine never logs a sensitive value, in clear or sealed.
     */
    public String describe(Object event) {
        if (event == null || !encryption().enabled()) {
            return String.valueOf(event);
        }
        try {
            var tree = JSON.readTree(toJson(event));
            var names = policies.ofPayload(tree);
            mask(tree, names);
            if (!names.isEmpty() && isLogLine(tree)) {
                ((com.fasterxml.jackson.databind.node.ObjectNode) tree).put("message", io.mateu.workflow.analysis.SensitiveVariableRules.MASK);
            }
            return event.getClass().getSimpleName() + JSON.writeValueAsString(tree);
        } catch (Exception e) {
            return event.getClass().getSimpleName() + "[unprintable]";
        }
    }

    /** Masks, in place, the value of every sensitive variable and every sealed value of a tree. */
    public static void mask(com.fasterxml.jackson.databind.JsonNode node, java.util.function.Predicate<String> sensitive) {
        if (node instanceof com.fasterxml.jackson.databind.node.ObjectNode object) {
            var name = object.get("name");
            var value = object.get("value");
            if (name != null && name.isTextual() && value != null && !value.isNull() && sensitive.test(name.asText())) {
                object.put("value", io.mateu.workflow.analysis.SensitiveVariableRules.MASK);
            }
            if (object.get("variableMapping") instanceof com.fasterxml.jackson.databind.node.ObjectNode mapping) {
                var mapped = new ArrayList<String>();
                mapping.fieldNames().forEachRemaining(mapped::add);
                mapped.stream().filter(sensitive).forEach(n -> mapping.put(n, io.mateu.workflow.analysis.SensitiveVariableRules.MASK));
            }
            var fields = new ArrayList<String>();
            object.fieldNames().forEachRemaining(fields::add);
            for (var field : fields) {
                var child = object.get(field);
                if (child.isTextual() && VariableEnvelope.isSealed(child.asText())) {
                    object.put(field, io.mateu.workflow.analysis.SensitiveVariableRules.MASK);
                } else if (child.isContainerNode()) {
                    mask(child, sensitive);
                }
            }
        } else if (node instanceof com.fasterxml.jackson.databind.node.ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                var child = array.get(i);
                if (child.isTextual() && VariableEnvelope.isSealed(child.asText())) {
                    array.set(i, com.fasterxml.jackson.databind.node.TextNode.valueOf(
                            io.mateu.workflow.analysis.SensitiveVariableRules.MASK));
                } else if (child.isContainerNode()) {
                    mask(child, sensitive);
                }
            }
        }
    }

    /** An event that came in (from the broker, a worker, the outbox): a copy with every sealed value opened. */
    @SuppressWarnings("unchecked")
    public <E> E openEvent(E event) {
        if (event == null) {
            return null;
        }
        var json = toJson(event);
        if (!SensitivePayloads.containsSealed(json)) {
            return event;
        }
        return (E) pojoFromJson(openPayload(json), event.getClass());
    }
}
