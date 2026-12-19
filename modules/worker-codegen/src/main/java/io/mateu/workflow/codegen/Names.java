package io.mateu.workflow.codegen;

import java.util.Set;

/**
 * Turns the free-form names in a contract (id, group, error code, attribute name) into the Java
 * names the generated code uses. The rules are deliberately boring and total: any input yields a
 * legal Java identifier, and a name that is already one is left untouched, so a well-behaved
 * contract reads exactly as written.
 */
final class Names {

    private static final Set<String> RESERVED = Set.of(
            "abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class",
            "const", "continue", "default", "do", "double", "else", "enum", "extends", "final",
            "finally", "float", "for", "goto", "if", "implements", "import", "instanceof", "int",
            "interface", "long", "native", "new", "package", "private", "protected", "public",
            "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this",
            "throw", "throws", "transient", "try", "void", "volatile", "while", "true", "false",
            "null", "var", "record", "yield", "_");

    /**
     * Names a record component may not have: its accessor would clash with a method of
     * {@code Object} (JLS §8.10.1).
     */
    private static final Set<String> NOT_A_COMPONENT = Set.of(
            "clone", "finalize", "getClass", "hashCode", "notify", "notifyAll", "toString", "wait");

    private Names() {
    }

    /** {@code confirm-booking} → {@code ConfirmBooking}; {@code SOLD_OUT} → {@code SoldOut}. */
    static String pascal(String raw) {
        var out = new StringBuilder();
        for (var part : raw.split("[^A-Za-z0-9]+")) {
            if (part.isEmpty()) {
                continue;
            }
            var allUpper = part.equals(part.toUpperCase());
            out.append(Character.toUpperCase(part.charAt(0)));
            out.append(allUpper ? part.substring(1).toLowerCase() : part.substring(1));
        }
        return legal(out.toString(), "Task");
    }

    /** {@code place-order} → {@code placeOrder}. */
    static String camel(String raw) {
        var pascal = pascal(raw);
        return Character.toLowerCase(pascal.charAt(0)) + pascal.substring(1);
    }

    /** A contract's group as a dotted, lowercase, legal package suffix: {@code Booking Ops} → {@code booking.ops}. */
    static String groupPackage(String group) {
        var segments = new StringBuilder();
        for (var part : group.split("[^A-Za-z0-9]+")) {
            if (part.isEmpty()) {
                continue;
            }
            if (segments.length() > 0) {
                segments.append('.');
            }
            var lower = part.toLowerCase();
            if (Character.isDigit(lower.charAt(0)) || RESERVED.contains(lower)) {
                segments.append('_');
            }
            segments.append(lower);
        }
        return segments.length() == 0 ? "_" : segments.toString();
    }

    /**
     * A legal identifier for a record component, keeping an already-legal name as-is so binding by
     * name needs no {@code @JsonProperty}. Returns the same string when the attribute name is
     * already a fine Java field name. A name Java reserves for something else ({@code notify},
     * {@code wait}, {@code hashCode}…: a record component may not be called like a method of
     * {@code Object}) gets a trailing underscore, and binds by {@code @JsonProperty} like any other
     * renamed attribute.
     */
    static String fieldIdentifier(String attributeName) {
        if (NOT_A_COMPONENT.contains(attributeName)) {
            return attributeName + "_";
        }
        if (isLegalIdentifier(attributeName)) {
            return attributeName;
        }
        var out = new StringBuilder();
        var upperNext = false;
        for (var i = 0; i < attributeName.length(); i++) {
            var c = attributeName.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                out.append(upperNext ? Character.toUpperCase(c) : c);
                upperNext = false;
            } else {
                upperNext = out.length() > 0;
            }
        }
        var field = legal(out.toString(), "value").transform(s ->
                Character.toLowerCase(s.charAt(0)) + s.substring(1));
        // Lower-casing the first letter can land on a reserved word again (Class -> class).
        return RESERVED.contains(field) || NOT_A_COMPONENT.contains(field) ? field + "_" : field;
    }

    /**
     * Free text (a description, an id) made safe inside a Java comment: it cannot close the comment
     * ({@code *}{@code /}), and a backslash cannot start a Unicode escape — which the compiler
     * translates everywhere, comments included, so a Windows path under a users folder alone would
     * not compile. Line breaks become spaces: the generated comments are one-liners.
     */
    static String comment(String text) {
        return text.replace("\\", "&#92;").replace("*/", "*&#47;")
                .replaceAll("[\\r\\n]+", " ");
    }

    static boolean isLegalIdentifier(String s) {
        if (s == null || s.isEmpty() || RESERVED.contains(s)
                || !Character.isJavaIdentifierStart(s.charAt(0))) {
            return false;
        }
        for (var i = 1; i < s.length(); i++) {
            if (!Character.isJavaIdentifierPart(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static String legal(String candidate, String fallback) {
        if (candidate.isEmpty()) {
            return fallback;
        }
        if (Character.isJavaIdentifierStart(candidate.charAt(0)) && !RESERVED.contains(candidate)) {
            return candidate;
        }
        return "_" + candidate;
    }
}
