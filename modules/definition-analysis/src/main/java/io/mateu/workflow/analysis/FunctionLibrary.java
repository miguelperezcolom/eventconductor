package io.mateu.workflow.analysis;

import java.util.Set;

/**
 * The names of the function library every expression and template can call without a prefix
 * ({@code io.mateu.workflow.template.functions.TemplateFunctions} implements them). Kept here, beside the
 * rules, so the Maven plugin knows them without the engine on its classpath — for {@link LambdaGuard},
 * and for tooling that completes or documents them.
 */
public final class FunctionLibrary {

    /** Every function of the library. */
    public static final Set<String> NAMES = Set.of(
            "map", "filter", "find", "sum", "min", "max", "count", "groupBy", "sortBy", "distinct",
            "flatten", "chunk", "keys", "values", "pick", "omit", "merge", "formatDate", "parseDate",
            "addDuration", "lower", "upper", "trim", "split", "join", "regexReplace", "jsonParse",
            "jsonStringify", "urlEncode", "formEncode", "base64", "uuid");

    private FunctionLibrary() {
    }
}
