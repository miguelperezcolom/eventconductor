package io.mateu.workflow.template.functions;

import io.mateu.workflow.json.WholeJson;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.google.re2j.Pattern;
import io.mateu.workflow.expression.ExpressionBudget;
import io.mateu.workflow.expression.ExpressionSandbox;
import org.apache.commons.jexl3.JexlContext;
import org.apache.commons.jexl3.JexlScript;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.Period;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * The function library every expression and template in a definition can call, without a prefix:
 * {@code ${sum(items, i -> i.price * i.qty)}}, {@code ${formatDate(checkIn, 'dd MMM yyyy')}}.
 *
 * <p>It is what makes data shaping possible without a worker — the {@code TRANSFORM} step's
 * {@code set:}, an HTTP body, a REPLY, a trigger's variables, a guard. The functions are pure (except
 * {@link #uuid()}), never reach outside the values they are given, and are the only place a lambda
 * may appear: {@link io.mateu.workflow.analysis.LambdaGuard} refuses one anywhere but as an
 * argument of a function listed in {@link #NAMES}, so a lambda can neither be called directly nor
 * escape, and an expression still cannot loop.
 *
 * <p><b>The work is metered.</b> Every item a function reads from a list, a map or a range and every call of
 * a lambda is a step, and every piece of text a function produces is counted, against the evaluation's
 * {@link ExpressionBudget}: nested lambdas multiply against one budget, and a range is charged for its size
 * before anything is read from it, so {@code sum(1..2000000000)} fails instead of filling the heap.
 *
 * <p><b>Process variables are text.</b> A variable holding a JSON array or object is read as that
 * structure wherever a list or a map is expected, so {@code sum(items, i -> i.price)} works on the
 * {@code items} a worker reported. Numbers given as text are read as numbers.
 *
 * <p>An instance is created per evaluation with its context (JEXL instantiates a namespace class with a
 * {@link JexlContext} constructor), so a lambda body reads the process variables as well as its own
 * parameters: {@code filter(items, i -> i.price > threshold)}.
 */
public final class TemplateFunctions {

    /** Every function of the library: the names a lambda may be an argument of. */
    public static final Set<String> NAMES = io.mateu.workflow.analysis.FunctionLibrary.NAMES;

    private final JexlContext context;

    public TemplateFunctions(JexlContext context) {
        this.context = context;
    }

    // ---------------------------------------------------------------------------------- collections

    /** Each item through {@code fn}. */
    public List<Object> map(Object items, JexlScript fn) {
        var out = new ArrayList<>();
        for (var item : list(items, "map")) {
            out.add(call(fn, item));
        }
        return out;
    }

    /** The items for which {@code fn} is truthy. */
    public List<Object> filter(Object items, JexlScript fn) {
        var out = new ArrayList<>();
        for (var item : list(items, "filter")) {
            if (truthy(call(fn, item))) {
                out.add(item);
            }
        }
        return out;
    }

    /** The first item for which {@code fn} is truthy, or null. */
    public Object find(Object items, JexlScript fn) {
        for (var item : list(items, "find")) {
            if (truthy(call(fn, item))) {
                return item;
            }
        }
        return null;
    }

    /** The sum of the items (numbers, or text that reads as one); 0 for none. Exact, not floating point. */
    public Number sum(Object items) {
        var total = BigDecimal.ZERO;
        for (var item : list(items, "sum")) {
            if (item != null) {
                total = total.add(number(item, "sum"));
            }
        }
        return normalize(total);
    }

    /** The sum of {@code fn} over the items. */
    public Number sum(Object items, JexlScript fn) {
        return sum(map(items, fn));
    }

    /** The smallest item (numbers compare as numbers, anything else as text); null for none. */
    public Object min(Object items) {
        return extreme(list(items, "min"), -1);
    }

    /** The item with the smallest {@code fn}; null for none. */
    public Object min(Object items, JexlScript fn) {
        return extremeBy(list(items, "min"), fn, -1);
    }

    /** The largest item; null for none. */
    public Object max(Object items) {
        return extreme(list(items, "max"), 1);
    }

    /** The item with the largest {@code fn}; null for none. */
    public Object max(Object items, JexlScript fn) {
        return extremeBy(list(items, "max"), fn, 1);
    }

    /** How many items. */
    public int count(Object items) {
        // A range (or any other collection) answers without being read: nothing to charge, nothing to copy.
        if (items instanceof Collection<?> collection) {
            return collection.size();
        }
        return list(items, "count").size();
    }

    /** How many items {@code fn} is truthy for. */
    public int count(Object items, JexlScript fn) {
        return filter(items, fn).size();
    }

    /** The items grouped by the text of {@code fn}, in order of first appearance: key → list. */
    public Map<String, List<Object>> groupBy(Object items, JexlScript fn) {
        var groups = new LinkedHashMap<String, List<Object>>();
        for (var item : list(items, "groupBy")) {
            groups.computeIfAbsent(keyText(call(fn, item)), key -> new ArrayList<>()).add(item);
        }
        return groups;
    }

    /** The items sorted by {@code fn}, ascending; stable. Nulls last. */
    public List<Object> sortBy(Object items, JexlScript fn) {
        return sortBy(items, fn, "asc");
    }

    /** The items sorted by {@code fn}; {@code order} is {@code asc} or {@code desc}. Nulls last either way. */
    public List<Object> sortBy(Object items, JexlScript fn, String order) {
        boolean descending;
        if ("desc".equalsIgnoreCase(order)) {
            descending = true;
        } else if (order == null || "asc".equalsIgnoreCase(order)) {
            descending = false;
        } else {
            throw new IllegalArgumentException("sortBy: order must be 'asc' or 'desc', not '" + order + "'");
        }
        var keyed = new ArrayList<Object[]>();
        for (var item : list(items, "sortBy")) {
            keyed.add(new Object[]{call(fn, item), item});
        }
        Comparator<Object[]> byKey = (a, b) -> compare(a[0], b[0]);
        keyed.sort((a, b) -> {
            if (a[0] == null || b[0] == null) {
                return a[0] == null ? (b[0] == null ? 0 : 1) : -1;
            }
            return descending ? byKey.compare(b, a) : byKey.compare(a, b);
        });
        var out = new ArrayList<>(keyed.size());
        keyed.forEach(pair -> out.add(pair[1]));
        return out;
    }

    /** The items without repeats, first occurrence kept. */
    public List<Object> distinct(Object items) {
        var seen = new java.util.HashSet<>();
        var out = new ArrayList<>();
        for (var item : list(items, "distinct")) {
            if (seen.add(key(item))) {
                out.add(item);
            }
        }
        return out;
    }

    /** The items without repeats of {@code fn}, first occurrence kept. */
    public List<Object> distinct(Object items, JexlScript fn) {
        var seen = new LinkedHashSet<>();
        var out = new ArrayList<>();
        for (var item : list(items, "distinct")) {
            if (seen.add(key(call(fn, item)))) {
                out.add(item);
            }
        }
        return out;
    }

    /** What an item is told apart by: a decimal by its value ({@code 1.10} is {@code 1.1}), anything else as it is. */
    private static Object key(Object value) {
        return value instanceof BigDecimal decimal ? decimal.stripTrailingZeros() : value;
    }

    /** The name of a group: the same, as text. */
    private static String keyText(Object value) {
        if (value instanceof BigDecimal decimal) {
            var stripped = decimal.stripTrailingZeros();
            // At least one decimal, as the key of a decimal has always read (5.0).
            return io.mateu.workflow.json.WholeJson.plain(stripped.scale() < 1 && stripped.scale() > -MAX_NUMBER_DIGITS
                    ? stripped.setScale(1) : stripped);
        }
        return String.valueOf(value);
    }

    /** A list of lists made one list (one level); an item that is not a list is kept as it is. */
    public List<Object> flatten(Object items) {
        var out = new ArrayList<>();
        for (var item : list(items, "flatten")) {
            if (item instanceof Collection<?> || (item != null && item.getClass().isArray())) {
                out.addAll(list(item, "flatten"));
            } else {
                out.add(item);
            }
        }
        return out;
    }

    /** The items in lists of {@code size} (the last one may be shorter). */
    public List<List<Object>> chunk(Object items, Object size) {
        var n = number(size, "chunk").intValue();
        if (n < 1) {
            throw new IllegalArgumentException("chunk: the size must be at least 1, not " + n);
        }
        var all = list(items, "chunk");
        var out = new ArrayList<List<Object>>();
        for (int i = 0; i < all.size(); i += n) {
            out.add(new ArrayList<>(all.subList(i, Math.min(i + n, all.size()))));
        }
        return out;
    }

    /** Joins the items' text with {@code separator}; nulls are left out. */
    public String join(Object items, String separator) {
        var glue = separator == null ? "" : separator;
        var parts = new ArrayList<String>();
        for (var item : list(items, "join")) {
            if (item != null) {
                var part = text(item);
                // Charged part by part, so a join that would not fit stops before it is put together.
                ExpressionBudget.text((long) part.length() + glue.length());
                parts.add(part);
            }
        }
        return String.join(glue, parts);
    }

    // ----------------------------------------------------------------------------------------- maps

    /** A map's keys, in order. */
    public List<String> keys(Object map) {
        return new ArrayList<>(map(map, "keys").keySet());
    }

    /** A map's values, in order. */
    public List<Object> values(Object map) {
        return new ArrayList<>(map(map, "values").values());
    }

    /** Only the named keys of a map (a list of names, or the names as further arguments). */
    public Map<String, Object> pick(Object map, Object... names) {
        var wanted = names(names, "pick");
        var out = new LinkedHashMap<String, Object>();
        map(map, "pick").forEach((key, value) -> {
            if (wanted.contains(key)) {
                out.put(key, value);
            }
        });
        return out;
    }

    /** A map without the named keys (a list of names, or the names as further arguments). */
    public Map<String, Object> omit(Object map, Object... names) {
        var unwanted = names(names, "omit");
        var out = new LinkedHashMap<String, Object>();
        map(map, "omit").forEach((key, value) -> {
            if (!unwanted.contains(key)) {
                out.put(key, value);
            }
        });
        return out;
    }

    /** The maps merged, shallowly, a later one's keys winning; null maps are skipped. */
    public Map<String, Object> merge(Object... maps) {
        var out = new LinkedHashMap<String, Object>();
        if (maps != null) {
            for (var map : maps) {
                if (map != null) {
                    out.putAll(map(map, "merge"));
                }
            }
        }
        return out;
    }

    // ---------------------------------------------------------------------------------------- dates

    /**
     * A date or instant formatted with a {@code DateTimeFormatter} pattern, in English, in UTC — an
     * ISO instant ({@code 2026-12-06T10:00:00Z}), date-time with or without offset, date, or epoch
     * milliseconds.
     */
    public String formatDate(Object value, String pattern) {
        return formatDate(value, pattern, "UTC");
    }

    /** The same, in the time zone {@code zone} (an id such as {@code Europe/Madrid}). */
    public String formatDate(Object value, String pattern, String zone) {
        if (value == null) {
            return null;
        }
        var formatter = formatter(pattern, "formatDate");
        var temporal = temporal(value, "formatDate");
        var zoneId = zone(zone, "formatDate");
        if (temporal instanceof Instant instant) {
            return formatter.format(instant.atZone(zoneId));
        }
        if (temporal instanceof OffsetDateTime offset) {
            return formatter.format(offset.atZoneSameInstant(zoneId));
        }
        return formatter.format(temporal);
    }

    /**
     * Text read with a {@code DateTimeFormatter} pattern, back as ISO: an instant when the pattern has a
     * time ({@code 2026-12-06T09:00:00Z}, the text taken in UTC), a date ({@code 2026-12-06}) when not.
     */
    public String parseDate(String text, String pattern) {
        return parseDate(text, pattern, "UTC");
    }

    /** The same, the text taken in the time zone {@code zone}. */
    public String parseDate(String text, String pattern, String zone) {
        if (text == null) {
            return null;
        }
        var formatter = formatter(pattern, "parseDate");
        var zoneId = zone(zone, "parseDate");
        try {
            var parsed = formatter.parseBest(text, ZonedDateTime::from, LocalDateTime::from, LocalDate::from);
            if (parsed instanceof ZonedDateTime zoned) {
                return zoned.toInstant().toString();
            }
            if (parsed instanceof LocalDateTime local) {
                return local.atZone(zoneId).toInstant().toString();
            }
            return parsed.toString();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("parseDate: '" + text + "' does not match '" + pattern + "'", e);
        }
    }

    /**
     * A date or instant moved by an ISO-8601 amount — a period ({@code P1D}, {@code P2M}, {@code -P1W})
     * or a duration ({@code PT2H}, {@code P1DT12H}) — as ISO text of the same kind. A date takes periods
     * only.
     */
    public String addDuration(Object value, String amount) {
        if (value == null) {
            return null;
        }
        var temporal = temporal(value, "addDuration");
        if (amount == null || amount.isBlank()) {
            throw new IllegalArgumentException("addDuration: no amount");
        }
        boolean hasTime = amount.toUpperCase(Locale.ROOT).contains("T");
        try {
            if (temporal instanceof LocalDate date) {
                if (hasTime) {
                    throw new IllegalArgumentException("addDuration: a date takes a period (P1D, P1M), not '" + amount + "'");
                }
                return date.plus(Period.parse(amount)).toString();
            }
            if (temporal instanceof Instant instant) {
                // A period's months and years depend on the calendar: applied in UTC.
                return hasTime ? instant.plus(Duration.parse(amount)).toString()
                        : instant.atZone(ZoneOffset.UTC).plus(Period.parse(amount)).toInstant().toString();
            }
            if (temporal instanceof OffsetDateTime offset) {
                return (hasTime ? offset.plus(Duration.parse(amount)) : offset.plus(Period.parse(amount))).toString();
            }
            var local = (LocalDateTime) temporal;
            return (hasTime ? local.plus(Duration.parse(amount)) : local.plus(Period.parse(amount))).toString();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("addDuration: '" + amount + "' is not an ISO-8601 period or duration", e);
        }
    }

    // ----------------------------------------------------------------------------------------- text

    public String lower(Object value) {
        return value == null ? null : ExpressionBudget.produced(text(value).toLowerCase(Locale.ROOT));
    }

    public String upper(Object value) {
        return value == null ? null : ExpressionBudget.produced(text(value).toUpperCase(Locale.ROOT));
    }

    public String trim(Object value) {
        return value == null ? null : ExpressionBudget.produced(text(value).strip());
    }

    /** Text split on a literal separator (not a pattern); empty parts are kept. */
    public List<String> split(Object value, String separator) {
        if (value == null) {
            return List.of();
        }
        if (separator == null || separator.isEmpty()) {
            throw new IllegalArgumentException("split: the separator is empty");
        }
        var out = new ArrayList<String>();
        var text = text(value);
        ExpressionBudget.text(text.length());
        int from = 0;
        int at;
        while ((at = text.indexOf(separator, from)) >= 0) {
            ExpressionBudget.steps(1);
            out.add(text.substring(from, at));
            from = at + separator.length();
        }
        out.add(text.substring(from));
        return out;
    }

    /**
     * Every match of a pattern replaced ({@code $1} for a group). RE2 syntax, linear in the length of the
     * text — no lookaround or backreferences, as for {@code =~}.
     */
    public String regexReplace(Object value, String pattern, String replacement) {
        if (value == null) {
            return null;
        }
        return ExpressionSandbox.replaceMatches(text(value), Pattern.compile(pattern),
                replacement == null ? "" : replacement, false);
    }

    // ----------------------------------------------------------------------------------- encodings

    /**
     * Text percent-encoded (UTF-8, RFC 3986: a space is {@code %20}, never {@code +}), safe as one path segment,
     * a query value or a form value: {@code /values/${urlEncode(range)}:append}.
     */
    public String urlEncode(Object value) {
        if (value == null) {
            return null;
        }
        return ExpressionBudget.produced(percentEncode(text(value)));
    }

    /** {@link #urlEncode} for text already in hand: everything but RFC 3986's unreserved characters is encoded. */
    public static String percentEncode(String text) {
        return java.net.URLEncoder.encode(text, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20").replace("*", "%2A").replace("%7E", "~");
    }

    /**
     * A map as an {@code application/x-www-form-urlencoded} body: members percent-encoded, null members left out,
     * nested maps and lists in bracket notation ({@code metadata[bookingId]=B-1}, {@code items[0]=a}) — the form
     * Stripe and Rails-style APIs read. Members go in the order they were declared — as written in the map literal
     * or the connector, or as the JSON was — so the same body renders the same text every time.
     */
    public String formEncode(Object map) {
        if (map == null) {
            return "";
        }
        var pairs = new ArrayList<String>();
        formPairs(null, ExpressionBudget.weighed(map instanceof Map<?, ?> ? map : map(map, "formEncode")), pairs);
        return ExpressionBudget.produced(String.join("&", pairs));
    }

    private void formPairs(String prefix, Object value, List<String> pairs) {
        if (value == null) {
            return;
        }
        if (value instanceof Map<?, ?> map) {
            // Members go in the map's own order — the order they were declared in: map literals, parsed JSON and
            // the definition's YAML are all insertion-ordered (LinkedHashMap). Only a map with no order of its own
            // (a HashMap from elsewhere) falls back to name order, so the same body still renders the same text.
            var entries = new ArrayList<Map.Entry<?, ?>>(map.entrySet());
            if (!(map instanceof java.util.SequencedMap<?, ?>)) {
                entries.sort(Comparator.comparing(entry -> String.valueOf(entry.getKey())));
            }
            entries.forEach(entry -> formPairs(prefix == null ? String.valueOf(entry.getKey())
                    : prefix + "[" + entry.getKey() + "]", entry.getValue(), pairs));
        } else if (value instanceof Collection<?> || value.getClass().isArray()) {
            int index = 0;
            for (var item : value instanceof Collection<?> list ? list : java.util.Arrays.asList(arrayItems(value))) {
                formPairs(prefix + "[" + index++ + "]", item, pairs);
            }
        } else if (prefix != null) {
            pairs.add(urlEncode(prefix) + "=" + urlEncode(value));
        }
    }

    private static Object[] arrayItems(Object array) {
        var items = new Object[java.lang.reflect.Array.getLength(array)];
        for (int i = 0; i < items.length; i++) {
            items[i] = java.lang.reflect.Array.get(array, i);
        }
        return items;
    }

    /** Text (UTF-8) as standard base64 — for a MIME encoded word, a basic credential built by hand, and the like. */
    public String base64(Object value) {
        if (value == null) {
            return null;
        }
        return ExpressionBudget.produced(
                java.util.Base64.getEncoder().encodeToString(text(value).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }

    // ----------------------------------------------------------------------------------------- json

    /**
     * JSON text read as a value (a map, a list, a number, …); the whole text must be that one value. What is structure already is returned as it is:
     * a template reads a variable that holds a JSON object or array as that structure.
     */
    public Object jsonParse(Object value) {
        if (!(value instanceof CharSequence)) {
            return value;
        }
        var text = value.toString();
        ExpressionBudget.text(text.length());
        try {
            return WholeJson.read(text);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("jsonParse: not valid JSON (" + e.getOriginalMessage() + ")", e);
        }
    }

    /** A value as compact JSON text. */
    public String jsonStringify(Object value) {
        try {
            return json(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("jsonStringify: the value is not representable as JSON", e);
        }
    }

    /** A random UUID. */
    public String uuid() {
        return UUID.randomUUID().toString();
    }

    // -------------------------------------------------------------------------------------- helpers

    private Object call(JexlScript fn, Object item) {
        if (fn == null) {
            throw new IllegalArgumentException("a function (x -> …) is required");
        }
        ExpressionBudget.steps(1);
        return fn.execute(context, item);
    }

    /**
     * A value as JSON, weighed before it is written: a structure that is cheap to hold — a million references
     * to one string — is not cheap to write.
     */
    private static String json(Object value) throws JsonProcessingException {
        ExpressionBudget.weighed(value);
        return ExpressionBudget.produced(io.mateu.workflow.json.WholeJson.write(value));
    }

    static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0;
        }
        if (value instanceof CharSequence s) {
            return !s.isEmpty();
        }
        if (value instanceof Collection<?> c) {
            return !c.isEmpty();
        }
        if (value instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        return true;
    }

    /** A list, from a list, an array, or text holding a JSON array; null is the empty list. */
    static List<Object> list(Object value, String function) {
        if (value == null) {
            return List.of();
        }
        // Every item a function is about to read is a step, charged before any is read or copied: a range
        // (1..2000000000) knows its size without holding its items, and must never be made to hold them.
        if (value instanceof List<?> list) {
            ExpressionBudget.steps(list.size());
            @SuppressWarnings("unchecked") var items = (List<Object>) list;
            return items;
        }
        if (value instanceof Collection<?> collection) {
            ExpressionBudget.steps(collection.size());
            return new ArrayList<>(collection);
        }
        if (value.getClass().isArray()) {
            ExpressionBudget.steps(java.lang.reflect.Array.getLength(value));
            // JEXL's array literals are typed arrays: [1, 2] is an int[], [0.1, 0.2] a double[].
            var out = new ArrayList<>();
            for (int i = 0; i < java.lang.reflect.Array.getLength(value); i++) {
                out.add(java.lang.reflect.Array.get(value, i));
            }
            return out;
        }
        if (value instanceof CharSequence text) {
            var parsed = parseJson(text.toString());
            if (parsed instanceof List<?> list) {
                ExpressionBudget.steps(list.size());
                @SuppressWarnings("unchecked") var items = (List<Object>) list;
                return items;
            }
        }
        throw new IllegalArgumentException(function + ": expected a list, got " + describe(value));
    }

    /** A map, from a map or text holding a JSON object; null is the empty map. */
    static Map<String, Object> map(Object value, String function) {
        if (value == null) {
            return Map.of();
        }
        if (value instanceof Map<?, ?> map) {
            ExpressionBudget.steps(map.size());
            var out = new LinkedHashMap<String, Object>();
            map.forEach((key, item) -> out.put(String.valueOf(key), item));
            return out;
        }
        if (value instanceof CharSequence text) {
            var parsed = parseJson(text.toString());
            if (parsed instanceof Map<?, ?>) {
                return map(parsed, function);
            }
        }
        throw new IllegalArgumentException(function + ": expected a map, got " + describe(value));
    }

    private static Set<String> names(Object[] names, String function) {
        var out = new LinkedHashSet<String>();
        if (names == null) {
            return out;
        }
        for (var name : names) {
            if (name instanceof Collection<?> || (name != null && name.getClass().isArray())
                    || (name instanceof CharSequence text && text.toString().strip().startsWith("["))) {
                list(name, function).forEach(item -> out.add(String.valueOf(item)));
            } else if (name != null) {
                out.add(String.valueOf(name));
            }
        }
        return out;
    }

    private static Object parseJson(String text) {
        var trimmed = text.strip();
        if ((trimmed.startsWith("[") && trimmed.endsWith("]")) || (trimmed.startsWith("{") && trimmed.endsWith("}"))) {
            // Parsed again on every call: inside a lambda that is the variable's length, once per item.
            ExpressionBudget.text(trimmed.length());
            try {
                return io.mateu.workflow.json.WholeJson.read(trimmed);
            } catch (JsonProcessingException notJson) {
                return text;
            }
        }
        return text;
    }

    static BigDecimal number(Object value, String function) {
        if (value instanceof BigDecimal decimal) {
            return bounded(decimal, function);
        }
        if (value instanceof BigInteger integer) {
            return bounded(new BigDecimal(integer), function);
        }
        if (value instanceof Number n) {
            return new BigDecimal(n.toString());
        }
        if (value instanceof CharSequence text) {
            if (text.length() > io.mateu.workflow.expression.LinearTimeRegexArithmetic.MAX_NUMBER_TEXT) {
                // parsing alone takes time that grows faster than the text
                throw new IllegalArgumentException(function + ": a text of " + text.length() + " characters is not read"
                        + " as a number (at most " + io.mateu.workflow.expression.LinearTimeRegexArithmetic.MAX_NUMBER_TEXT
                        + ")");
            }
            try {
                return bounded(new BigDecimal(text.toString().strip()), function);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException(function + ": '" + text + "' is not a number");
            }
        }
        throw new IllegalArgumentException(function + ": expected a number, got " + describe(value));
    }

    /** The most digits, before or after the point, a number these functions do exact arithmetic on may have. */
    static final int MAX_NUMBER_DIGITS = 1_000;

    /**
     * Refuses a number whose exact arithmetic would not be bounded by its text. {@code 1e999999999} is twelve
     * characters — a worker can report it — and adding 1 to it exactly means writing out a thousand million
     * digits first. Any double fits ({@code 1.8e308}); nothing a business counts comes near.
     */
    private static BigDecimal bounded(BigDecimal number, String function) {
        if (Math.abs((long) number.scale()) > MAX_NUMBER_DIGITS || number.precision() > MAX_NUMBER_DIGITS
                || Math.abs((long) number.precision() - number.scale()) > MAX_NUMBER_DIGITS) {
            throw new IllegalArgumentException(function + ": the number is out of range (more than "
                    + MAX_NUMBER_DIGITS + " digits)");
        }
        return number;
    }

    /** An integral total as a long (when it fits), anything else as an exact decimal. */
    private static Number normalize(BigDecimal total) {
        var stripped = total.stripTrailingZeros();
        if (stripped.scale() <= 0) {
            try {
                return stripped.longValueExact();
            } catch (ArithmeticException tooBig) {
                return stripped;
            }
        }
        return stripped;
    }

    private Object extreme(List<Object> items, int sign) {
        Object best = null;
        for (var item : items) {
            if (item != null && (best == null || sign * compare(item, best) > 0)) {
                best = item;
            }
        }
        return best;
    }

    private Object extremeBy(List<Object> items, JexlScript fn, int sign) {
        Object best = null;
        Object bestKey = null;
        for (var item : items) {
            var key = call(fn, item);
            if (key != null && (bestKey == null || sign * compare(key, bestKey) > 0)) {
                best = item;
                bestKey = key;
            }
        }
        return best;
    }

    /** Numbers (or text that reads as one, on both sides) as numbers; anything else as text. */
    private static int compare(Object a, Object b) {
        var x = numberOrNull(a);
        var y = numberOrNull(b);
        if (x != null && y != null) {
            return x.compareTo(y);
        }
        return text(a).compareTo(text(b));
    }

    private static BigDecimal numberOrNull(Object value) {
        if (value instanceof Number || value instanceof CharSequence) {
            try {
                return number(value, "compare");
            } catch (IllegalArgumentException notANumber) {
                return null;
            }
        }
        return null;
    }

    private static String text(Object value) {
        if (value instanceof Map<?, ?> || value instanceof Collection<?>) {
            try {
                return json(value);
            } catch (JsonProcessingException e) {
                return String.valueOf(value);
            }
        }
        return value instanceof Number number ? io.mateu.workflow.json.WholeJson.plain(number) : String.valueOf(value);
    }

    private static DateTimeFormatter formatter(String pattern, String function) {
        if (pattern == null || pattern.isBlank()) {
            throw new IllegalArgumentException(function + ": no pattern");
        }
        try {
            return DateTimeFormatter.ofPattern(pattern, Locale.ENGLISH);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(function + ": '" + pattern + "' is not a date pattern (" + e.getMessage() + ")", e);
        }
    }

    private static ZoneId zone(String zone, String function) {
        try {
            return zone == null || zone.isBlank() ? ZoneOffset.UTC : ZoneId.of(zone);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(function + ": '" + zone + "' is not a time zone", e);
        }
    }

    /** An Instant, OffsetDateTime, LocalDateTime or LocalDate from ISO text or epoch milliseconds. */
    private static TemporalAccessor temporal(Object value, String function) {
        if (value instanceof Number millis) {
            return Instant.ofEpochMilli(millis.longValue());
        }
        if (value instanceof TemporalAccessor temporal
                && (temporal instanceof Instant || temporal instanceof OffsetDateTime
                || temporal instanceof LocalDateTime || temporal instanceof LocalDate)) {
            return temporal;
        }
        if (value instanceof ZonedDateTime zoned) {
            return zoned.toOffsetDateTime();
        }
        var text = String.valueOf(value).strip();
        try {
            if (text.endsWith("Z") || text.endsWith("z")) {
                return Instant.parse(text);
            }
            if (text.length() > 10 && hasOffset(text)) {
                return OffsetDateTime.parse(text);
            }
            if (text.contains("T")) {
                return LocalDateTime.parse(text);
            }
            return LocalDate.parse(text);
        } catch (DateTimeParseException e) {
            // A process variable is text, epoch milliseconds included. Thirteen digits (2001 to 2286) and no fewer:
            // 20261206 or a count of seconds is a mistake to report, not a day in 1970.
            if (text.length() == 13 && text.chars().allMatch(c -> c >= '0' && c <= '9')) {
                return Instant.ofEpochMilli(Long.parseLong(text));
            }
            throw new IllegalArgumentException(function + ": '" + text + "' is not an ISO date, date-time or instant", e);
        }
    }

    /** Whether ISO text ends in a numeric offset ({@code +01:00}, {@code -0500}) after its time. */
    private static boolean hasOffset(String text) {
        int t = text.indexOf('T');
        if (t < 0) {
            return false;
        }
        int sign = Math.max(text.lastIndexOf('+'), text.lastIndexOf('-'));
        return sign > t;
    }

    private static String describe(Object value) {
        var text = String.valueOf(value);
        if (text.length() > 60) {
            text = text.substring(0, 60) + "…";
        }
        return value.getClass().getSimpleName() + " '" + text + "'";
    }
}
