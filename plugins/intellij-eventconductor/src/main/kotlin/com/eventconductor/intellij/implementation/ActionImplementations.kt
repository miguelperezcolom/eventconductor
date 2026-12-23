package com.eventconductor.intellij.implementation

import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml

/**
 * "Go to implementation" / "Create implementation" for ACTION steps — the pure half (no IDE API), unit-tested
 * directly. The VS Code extension's implementations.ts reads code the same way; keep the two in step.
 *
 * How a step is bound to code (guides/workers.md, reference/task-contracts.md "How a worker finds the handler"): a
 * dispatched task resolves by its `task:` reference (`greet@2` exactly, `greet` the highest version) or, with no
 * `task:`, by the step id. What serves it, strongest first: a class implementing the generated `<Id>V<n>Task`
 * interface of a `.task.yaml` contract; a `TaskHandler` passed to `new TaskRegistration<>("<id>", <n>, …, handler)`, or
 * to a factory of the code's own inside a method declared to return `TaskRegistration` (`task("<id>", …, handler)` in a
 * `@Bean`); and,
 * weaker, the id as a string literal in a `case` label / Kotlin `when` branch or an `equals` / `==` comparison.
 */
object ActionImplementations {

    /** One piece of code behind a step, as the graph shows it. [ref] is `<file url>:<1-based line>`. */
    data class Entry(val label: String, val kind: String, val ref: String, val weak: Boolean = false)

    /** A source file: its URL (or path) and text. */
    data class Source(val path: String, val text: String)

    /** The id a worker looks up, and the version when the step's reference pins one. */
    data class Target(val id: String, val version: Int? = null)

    data class Location(val path: String, val line: Int)

    fun target(stepId: String, task: String?): Target {
        val ref = task?.trim().orEmpty()
        if (ref.isEmpty()) return Target(stepId)
        val at = ref.lastIndexOf('@')
        if (at > 0 && ref.substring(at + 1).let { it.isNotEmpty() && it.all(Char::isDigit) }) return Target(ref.substring(0, at), ref.substring(at + 1).toInt())
        return Target(ref)
    }

    /** `confirm-booking` → `ConfirmBooking` (worker-codegen's Names.pascal). */
    fun pascal(raw: String): String {
        val out = raw.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }.joinToString("") { part ->
            val allUpper = part == part.uppercase()
            part.substring(0, 1).uppercase() + (if (allUpper) part.substring(1).lowercase() else part.substring(1))
        }
        if (out.isEmpty()) return "Task"
        return if (out[0].isJavaIdentifierStart()) out else "_$out"
    }

    fun camel(raw: String): String = pascal(raw).let { it.substring(0, 1).lowercase() + it.substring(1) }

    private val RESERVED = setOf("abstract", "assert", "boolean", "break", "byte", "case", "catch", "char", "class", "const",
        "continue", "default", "do", "double", "else", "enum", "extends", "final", "finally", "float", "for", "goto", "if",
        "implements", "import", "instanceof", "int", "interface", "long", "native", "new", "package", "private",
        "protected", "public", "return", "short", "static", "strictfp", "super", "switch", "synchronized", "this", "throw",
        "throws", "transient", "try", "void", "volatile", "while", "true", "false", "null", "var", "record", "yield")

    /** `Booking Ops` → `booking.ops` (worker-codegen's Names.groupPackage). */
    fun groupPackage(group: String): String {
        val parts = group.split(Regex("[^A-Za-z0-9]+")).filter { it.isNotEmpty() }.map {
            val lower = it.lowercase()
            if (lower[0].isDigit() || lower in RESERVED) "_$lower" else lower
        }
        return if (parts.isEmpty()) "_" else parts.joinToString(".")
    }

    private fun lineAt(text: String, index: Int): Int {
        var line = 1
        for (i in 0 until minOf(index, text.length)) if (text[i] == '\n') line++
        return line
    }

    private fun baseName(path: String) = path.substringAfterLast('/').substringAfterLast('\\')

    private val CLASS_DECLARATION = Regex("""\b(?:class|record|interface|object|enum)\s+([A-Z_$][\w$]*)""")

    /** Where each class / record / object / interface is declared, by simple name. */
    fun classIndex(files: List<Source>): Map<String, List<Location>> {
        val index = LinkedHashMap<String, MutableList<Location>>()
        for (file in files) for (m in CLASS_DECLARATION.findAll(file.text)) {
            index.getOrPut(m.groupValues[1]) { mutableListOf() } += Location(file.path, lineAt(file.text, m.range.first))
        }
        return index
    }

    /** The arguments of the call whose `(` is at [open], split at top-level commas. */
    fun callArguments(text: String, open: Int): List<String> {
        val args = mutableListOf<String>()
        var depth = 0
        var start = open + 1
        var quote = 0.toChar()
        var i = open
        while (i < text.length) {
            val c = text[i]
            if (quote != 0.toChar()) {
                if (c == '\\') i++ else if (c == quote) quote = 0.toChar()
            } else if (c == '"' || c == '\'') {
                quote = c
            } else if (c == '(' || c == '[' || c == '{' || (c == '<' && i > 0 && (text[i - 1].isLetterOrDigit() || text[i - 1] == '_'))) {
                depth++
            } else if (c == ')' || c == ']' || c == '}' || (c == '>' && depth > 1 && i > 0 && text[i - 1] != '-')) {
                depth--
                if (depth == 0) { args += text.substring(start, i).trim(); return args }
            } else if (c == ',' && depth == 1) {
                args += text.substring(start, i).trim(); start = i + 1
            }
            i++
        }
        return args
    }

    private fun declaredType(text: String, variable: String): String? {
        val v = Regex.escape(variable)
        Regex("""\b([A-Z][\w$]*(?:\.[A-Z][\w$]*)*)(?:<[^<>()]*(?:<[^<>()]*>[^<>()]*)*>)?\s+$v\s*[,)=;]""").find(text)?.let { return it.groupValues[1] }
        return Regex("""\b$v\s*:\s*([A-Z][\w$]*(?:\.[A-Z][\w$]*)*)""").find(text)?.groupValues?.get(1)
    }

    private fun enclosingClass(text: String, index: Int): String? =
        CLASS_DECLARATION.findAll(text).takeWhile { it.range.first <= index }.lastOrNull()?.groupValues?.get(1)

    private fun methodLine(file: Source, fromLine: Int, method: String): Int? {
        val re = Regex("""(?m)^[ \t]*(?:[\w$<>\[\],.?@ \t]+[ \t]+)?(?:fun[ \t]+)?${Regex.escape(method)}[ \t]*\(""")
        return re.findAll(file.text).map { it to lineAt(file.text, it.range.first) }
            .firstOrNull { (m, line) -> line >= fromLine && !Regex("""^\s*(?:return|new)\b""").containsMatchIn(m.value) }?.second
    }

    private data class Resolved(val label: String, val ref: String?)

    private fun resolveHandler(text: String, at: Int, handler: String, index: Map<String, List<Location>>, files: List<Source>): Resolved? {
        var type: String? = null
        var method: String? = null
        val reference = Regex("""^([\w$.]+)\s*::\s*([\w$]+)$""").find(handler)
        if (reference != null) {
            method = reference.groupValues[2]
            val owner = reference.groupValues[1]
            type = when {
                owner == "this" -> enclosingClass(text, at)
                owner.substringAfterLast('.').firstOrNull()?.isUpperCase() == true -> owner
                else -> declaredType(text, owner)
            }
        } else if ("->" in handler || handler.startsWith("{")) {
            return null
        } else {
            val created = Regex("""^(?:new\s+)?([A-Z][\w$]*(?:\.[A-Z][\w$]*)*)\s*(?:<[^>]*>)?\s*\(""").find(handler)
            type = created?.groupValues?.get(1) ?: if (Regex("""^[a-z_$][\w$]*$""").matches(handler)) declaredType(text, handler) else null
        }
        val simple = type?.substringAfterLast('.') ?: return null
        val label = if (method != null) "$simple.$method" else simple
        val declared = index[simple]?.firstOrNull() ?: return Resolved(label, null)
        if (method != null) {
            val line = files.firstOrNull { it.path == declared.path }?.let { methodLine(it, declared.line, method) }
            return Resolved(label, "${declared.path}:${line ?: declared.line}")
        }
        return Resolved(label, "${declared.path}:${declared.line}")
    }

    data class FactoryCall(val index: Int, val open: Int, val callee: String)

    /**
     * The calls, inside a method declared to return `TaskRegistration` (Java `TaskRegistration<…> name(…) {`, Kotlin
     * `fun name(…): TaskRegistration<…>`), whose first argument is the string literal [id]: a registration built by a
     * factory of the code's own (`task("encode-key", …)`). `new TaskRegistration(…)` itself is left to the direct match.
     */
    fun factoryRegistrations(text: String, id: String): List<FactoryCall> {
        val bodies = mutableListOf<IntRange>()
        val java = Regex("""\bTaskRegistration\s*(?:<[^{};]*?>)?\s+[\w$]+\s*\([^)]*\)\s*(?:throws\s[^{;]*)?\{""")
        for (m in java.findAll(text)) {
            val start = m.range.last
            bodies += start until matchingBrace(text, start)
        }
        val kotlin = Regex("""\bfun\s+(?:<[^>]*>\s*)?[\w$.]+\s*\([^)]*\)\s*:\s*TaskRegistration\b[^{=\n]*(?:<[^{=]*>)?\s*([{=])""")
        for (m in kotlin.findAll(text)) {
            val start = m.range.last
            if (m.groupValues[1] == "{") bodies += start until matchingBrace(text, start)
            else {
                val rest = text.substring(start + 1)
                val end = Regex("""\n[ \t]*(?:@|fun\b|val\b|var\b|override\b|private\b|internal\b|public\b|\})""").find(rest)?.range?.first
                bodies += start until (if (end == null) text.length else start + 1 + end)
            }
        }
        val call = Regex("""(?<![\w$.])((?:new\s+)?[A-Za-z_$][\w$.]*)\s*(?:<[^<>()]*>)?\s*\(\s*"${Regex.escape(id)}"\s*[,)]""")
        val out = mutableListOf<FactoryCall>()
        for (body in bodies) {
            val segment = text.substring(body.first, body.last + 1)
            for (m in call.findAll(segment)) {
                val callee = m.groupValues[1].replace(Regex("""^new\s+"""), "")
                if (Regex("""(?:^|\.)TaskRegistration$""").containsMatchIn(callee)) continue
                val index = body.first + m.range.first
                out += FactoryCall(index, index + m.value.indexOf('('), callee.substringAfterLast('.'))
            }
        }
        return out.sortedBy { it.index }.distinctBy { it.index }
    }

    /** The index of the `}` closing the `{` at [open] (strings skipped), or the end of [text]. */
    private fun matchingBrace(text: String, open: Int): Int {
        var depth = 0
        var quote: Char? = null
        var i = open
        while (i < text.length) {
            val c = text[i]
            if (quote != null) {
                if (c == '\\') { i += 2; continue }
                if (c == quote) quote = null
            } else if (c == '"' || c == '\'') quote = c
            else if (c == '{') depth++
            else if (c == '}' && --depth == 0) return i
            i++
        }
        return text.length
    }

    /** The code behind one target in the given sources (Java and Kotlin), strongest first. */
    fun find(files: List<Source>, target: Target, index: Map<String, List<Location>> = classIndex(files)): List<Entry> {
        data class Found(val entry: Entry, val rank: Int)
        val found = mutableListOf<Found>()
        val id = Regex.escape(target.id)
        val contract = pascal(target.id)
        val contractRe = Regex("""\b(?:class|record|object)\s+([A-Z_$][\w$]*)[^{;]*?\b(${Regex.escape(contract)}V(\d+)Task)\b""")
        val registrationRe = Regex("""\bTaskRegistration\b[^("';{}]{0,300}?\(\s*"$id"\s*,\s*(\d+)\s*,""")
        val caseRe = Regex("""\bcase\s+(?:"[^"\n]*"\s*,\s*)*"$id"\s*(?:,|:|->)""")
        val whenRe = Regex("""(?m)^[ \t]*(?:"[^"\n]*"\s*,\s*)*"$id"\s*(?:,[^\n]*?)?->""")
        val equalsRe = Regex(""""$id"\s*\.\s*equals(?:IgnoreCase)?\s*\(|\.equals(?:IgnoreCase)?\s*\(\s*"$id"\s*\)|[=!]=\s*"$id"|"$id"\s*[=!]=""")
        fun at(path: String, line: Int) = "$path:$line"

        for (file in files) {
            val text = file.text
            if (target.id !in text && "${contract}V" !in text) continue
            val name = baseName(file.path)
            for (m in contractRe.findAll(text)) {
                if (target.version != null && m.groupValues[3].toInt() != target.version) continue
                found += Found(Entry(m.groupValues[1], "implements ${m.groupValues[2]}", at(file.path, lineAt(text, m.range.first))), 0)
            }
            for (m in registrationRe.findAll(text)) {
                if (target.version != null && m.groupValues[1].toInt() != target.version) continue
                val line = lineAt(text, m.range.first)
                val open = m.range.first + Regex("""\(\s*"""").find(m.value)!!.range.first
                val args = callArguments(text, open)
                val handler = (if (args.size >= 6) args[5] else args.lastOrNull() ?: "").trim()
                val where = "$name:$line"
                val resolved = resolveHandler(text, m.range.first, handler, index, files)
                found += if (resolved != null) Found(Entry(resolved.label, "TaskHandler · $where", resolved.ref ?: at(file.path, line)), 1)
                else Found(Entry(where, if ("->" in handler) "TaskRegistration (lambda)" else "TaskRegistration", at(file.path, line)), 1)
            }
            for (call in factoryRegistrations(text, target.id)) {
                val args = callArguments(text, call.open)
                val version = args.getOrNull(1)?.takeIf { Regex("""^\d+$""").matches(it) }?.toInt()
                if (target.version != null && version != null && version != target.version) continue
                val handler = (args.lastOrNull() ?: "").trim()
                val line = lineAt(text, call.index)
                val where = "$name:$line"
                val resolved = if (args.size > 1) resolveHandler(text, call.index, handler, index, files) else null
                found += if (resolved != null) Found(Entry(resolved.label, "TaskHandler · $where", resolved.ref ?: at(file.path, line)), 1)
                else Found(Entry(where, "TaskRegistration via ${call.callee}()" + (if ("->" in handler) " (lambda)" else ""), at(file.path, line)), 1)
            }
            fun literal(re: Regex, kind: (MatchResult) -> String, rank: Int) {
                for (m in re.findAll(text)) {
                    val line = lineAt(text, m.range.first)
                    found += Found(Entry("$name:$line", kind(m), at(file.path, line), weak = true), rank)
                }
            }
            literal(caseRe, { "case \"${target.id}\"" }, 2)
            if (file.path.endsWith(".kt") || file.path.endsWith(".kts")) literal(whenRe, { "\"${target.id}\" ->" }, 2)
            literal(equalsRe, { if ("equals" in it.value) "\"${target.id}\".equals(…)" else "== \"${target.id}\"" }, 3)
        }
        val sorted = found.sortedBy { it.rank }
        val seen = HashSet<String>()
        val out = mutableListOf<Entry>()
        for (f in sorted) {
            if (!seen.add(f.entry.ref + "|" + f.entry.kind)) continue
            if (f.rank >= 2 && out.any { it.ref == f.entry.ref }) continue
            out += f.entry
        }
        return out
    }

    /** An ACTION step of a definition: its id, `task:`, and the whole step. */
    data class ActionStep(val id: String, val task: String?, val step: Map<String, Any?>)

    @Suppress("UNCHECKED_CAST")
    fun parseDefinition(text: String): Map<String, Any?>? =
        try { Yaml(LoaderOptions()).load<Any?>(text) as? Map<String, Any?> } catch (e: Exception) { null }

    /** A definition's ACTION steps, inline PROCESS bodies included. */
    @Suppress("UNCHECKED_CAST")
    fun actionSteps(definition: Map<String, Any?>?): List<ActionStep> {
        val out = mutableListOf<ActionStep>()
        fun visit(steps: Any?) {
            if (steps !is List<*>) return
            for (s in steps) {
                val step = s as? Map<String, Any?> ?: continue
                val id = step["id"]
                if (step["type"] == "ACTION" && id != null) out += ActionStep(id.toString(), step["task"]?.toString(), step)
                visit(step["steps"])
            }
        }
        visit(definition?.get("steps"))
        return out
    }

    fun findAll(files: List<Source>, steps: List<ActionStep>): Map<String, List<Entry>> {
        val index = classIndex(files)
        return steps.associate { it.id to find(files, target(it.id, it.task), index) }
    }

    // ── What a new implementation receives and returns ──────────────────────────────────────────────────────

    enum class FieldType(val java: String, val contract: String) {
        STRING("String", "string"), INTEGER("Long", "integer"), NUMBER("java.math.BigDecimal", "number"), BOOLEAN("Boolean", "boolean")
    }

    data class Field(val name: String, val type: FieldType = FieldType.STRING)

    /** [inputFrom]: mapping, definition (a guess from its variables) or none; [outputFrom]: mapping or none. */
    data class StepFields(val input: List<Field>, val output: List<Field>, val inputFrom: String, val outputFrom: String)

    private val CONTEXT_NAMES = setOf("process", "step", "now", "businessKey", "result", "item", "index", "true", "false", "null",
        "empty", "size", "not", "and", "or", "eq", "ne", "lt", "le", "gt", "ge", "div", "mod", "new", "var", "if", "else",
        "for", "while", "return", "function", "in", "matches", "this")
    private val IDENTIFIER = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

    /** The variables an expression reads: bare names (not members, functions or strings), `result.x` as x. */
    fun expressionVariables(expression: String): List<String> {
        val names = mutableListOf<String>()
        val stripped = expression.replace(Regex("""'(?:[^'\\]|\\.)*'|"(?:[^"\\]|\\.)*""""), " ")
        for (m in Regex("""(\.)?\b([A-Za-z_][A-Za-z0-9_]*)\b(\s*[(:])?""").findAll(stripped)) {
            val dot = m.groupValues[1]
            val name = m.groupValues[2]
            val call = m.groupValues[3]
            if (dot.isNotEmpty()) {
                val before = Regex("""([A-Za-z_][A-Za-z0-9_]*)\s*$""").find(stripped.substring(0, m.range.first))?.groupValues?.get(1)
                if (before == "result" && name !in names) names += name
                continue
            }
            if (call.isNotEmpty() || name in CONTEXT_NAMES || name[0].isDigit()) continue
            if (name !in names) names += name
        }
        return names
    }

    private fun templateExpressions(template: String): List<String> =
        Regex("""\$\{([^}]*)}""").findAll(template.replace("$\${", "")).map { it.groupValues[1] }.toList()

    /** Every variable a definition reads or writes, in order of first appearance. */
    fun definitionVariables(definition: Map<String, Any?>?): List<String> {
        val names = mutableListOf<String>()
        fun add(name: Any?) {
            if (name is String && IDENTIFIER.matches(name) && name !in CONTEXT_NAMES && !name.startsWith("__") && name !in names) names += name
        }
        val expressionKeys = setOf("expression", "preconditionExpression", "correlationExpression", "errorWhen", "while", "until", "lockKey", "replyExpression")
        fun visit(node: Any?, key: String?) {
            when (node) {
                is String -> {
                    templateExpressions(node).forEach { e -> expressionVariables(e).forEach(::add) }
                    if (key in expressionKeys) expressionVariables(node).forEach(::add)
                }
                is List<*> -> {
                    if (key in setOf("outputVariables", "messageVariables", "replyVariables")) node.forEach(::add)
                    node.forEach { visit(it, null) }
                }
                is Map<*, *> -> for ((k, v) in node) {
                    val name = k?.toString()
                    if ((name == "set" || name == "output") && v is Map<*, *>) v.keys.forEach(::add)
                    if (name == "untilVariable") add(v)
                    visit(v, name)
                }
            }
        }
        visit(definition?.get("steps"), null)
        return names
    }

    private fun constantType(value: Any?): FieldType = when (value) {
        is Boolean -> FieldType.BOOLEAN
        is Int, is Long, is java.math.BigInteger -> FieldType.INTEGER
        is Number -> FieldType.NUMBER
        else -> FieldType.STRING
    }

    /** The step's `input` / `output` mappings when declared; else the definition's variables for the input, nothing out. */
    fun stepFields(definition: Map<String, Any?>?, step: Map<String, Any?>): StepFields {
        val input = step["input"] as? Map<*, *>
        val output = step["output"] as? Map<*, *>
        val (inputFields, inputFrom) = if (input != null && input.isNotEmpty()) {
            input.entries.mapNotNull { (k, v) -> k?.toString()?.takeIf { IDENTIFIER.matches(it) }?.let { Field(it, constantType(v)) } } to "mapping"
        } else {
            val vars = definitionVariables(definition).map { Field(it) }
            vars to (if (vars.isEmpty()) "none" else "definition")
        }
        val outputFields = mutableListOf<Field>()
        output?.forEach { (k, v) ->
            val read = if (v is String) expressionVariables(v) else listOfNotNull(k?.toString())
            for (name in read) if (IDENTIFIER.matches(name) && outputFields.none { it.name == name }) outputFields += Field(name)
        }
        return StepFields(inputFields, outputFields, inputFrom, if (outputFields.isEmpty()) "none" else "mapping")
    }

    // ── The files a new implementation is made of ───────────────────────────────────────────────────────────

    enum class Kind { HANDLER, CONTRACT }

    data class CreateOptions(
        val kind: Kind,
        val packageName: String,
        val className: String,
        val taskId: String,
        val version: Int,
        val stepId: String,
        val workflowId: String?,
        val stepName: String?,
        val fields: StepFields,
        val group: String? = null,
        val basePackage: String? = null,
    )

    const val DEFAULT_BASE_PACKAGE = "io.mateu.workflow.tasks.generated"

    fun defaultClassName(id: String) = pascal(id) + "Handler"
    fun registrationClassName(className: String) = className.replace(Regex("(Handler|Task)$"), "") + "Registration"
    fun contractPackage(basePackage: String?, group: String?) = "${basePackage?.takeIf { it.isNotBlank() } ?: DEFAULT_BASE_PACKAGE}.${groupPackage(group ?: "tasks")}"

    private fun record(name: String, fields: List<Field>) =
        "    public record $name(${fields.joinToString(", ") { "${it.type.java} ${it.name}" }}) {}"

    private fun fieldComment(fields: StepFields, input: Boolean): String = if (input) when (fields.inputFrom) {
        "mapping" -> "the step's `input` mapping"
        "definition" -> "the definition's variables — a guess: keep the ones this step needs"
        else -> "TODO: the variables this step needs"
    } else if (fields.outputFrom == "mapping") "what the step's `output` mapping reads" else "TODO: the variables this step returns to the process"

    private fun describe(o: CreateOptions) =
        "the ACTION step `${o.stepId}`" + (o.workflowId?.let { " of workflow `$it`" } ?: "") + (o.stepName?.let { " ($it)" } ?: "")

    private fun pkg(o: CreateOptions) = if (o.packageName.isEmpty()) "" else "package ${o.packageName};\n\n"

    /** The handler of the "TaskHandler + registration" kind: worker-api only, so it runs embedded or in a Kafka worker. */
    fun handlerSource(o: CreateOptions): String = """${pkg(o)}import io.mateu.workflow.worker.api.TaskContext;
import io.mateu.workflow.worker.api.TaskHandler;
import org.springframework.stereotype.Component;

/**
 * Serves ${describe(o)}.
 *
 * <p>Depends only on worker-api: the same class runs embedded in the engine (worker-embedded) or in a remote worker
 * service (worker-kafka) — move or copy it there as is, with {@link ${registrationClassName(o.className)}}.
 */
@Component
public class ${o.className} implements TaskHandler<${o.className}.Input, ${o.className}.Output> {

    /** What the step receives (${fieldComment(o.fields, true)}). */
${record("Input", o.fields.input)}

    /** What the step returns to the process (${fieldComment(o.fields, false)}). */
${record("Output", o.fields.output)}

    @Override
    public Output handle(Input input, TaskContext context) throws Exception {
        // TODO: the step's work. Throw a TaskFailure to fail it with a business code; any other exception is retried.
        throw new UnsupportedOperationException("TODO: implement step '${o.stepId}'");
    }
}
"""

    /** The registration of the "TaskHandler + registration" kind, in a class of its own. */
    fun registrationSource(o: CreateOptions): String {
        val bound = if (o.taskId == o.stepId) " (the step id: the step has no `task:`)" else " (the step's `task:`)"
        return """${pkg(o)}import io.mateu.workflow.worker.api.TaskRegistration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Binds {@link ${o.className}} to `${o.taskId}`$bound,
 * version ${o.version}. Whichever transport the service has (worker-embedded, worker-kafka) collects every
 * TaskRegistration bean, so this class moves with the handler to a remote worker unchanged.
 */
@Configuration
public class ${registrationClassName(o.className)} {

    @Bean
    TaskRegistration<${o.className}.Input, ${o.className}.Output> ${camel(o.taskId)}V${o.version}Registration(${o.className} handler) {
        return new TaskRegistration<>("${o.taskId}", ${o.version}, null, ${o.className}.Input.class, ${o.className}.Output.class, handler);
    }
}
"""
    }

    /** The `.task.yaml` of the "task contract" kind. */
    fun contractYaml(o: CreateOptions): String {
        fun attributes(fields: List<Field>) = fields.joinToString("") { "  ${it.name}:\n    type: ${it.type.contract}\n" }
        val sb = StringBuilder()
        sb.append("# The task contract of ${describe(o).replace("`", "")}. The workflow-maven-plugin's\n")
        sb.append("# generate-worker-sources goal turns it into ${pascal(o.taskId)}V${o.version}Task (and its Input/Output records) under\n")
        sb.append("# target/generated-sources; the same contract serves embedded and remote (Kafka) workers alike.\n")
        sb.append("id: ${o.taskId}\nversion: ${o.version}\ngroup: ${o.group ?: "tasks"}\n")
        o.stepName?.let { sb.append("description: ${quoteYaml(it)}\n") }
        if (o.fields.input.isNotEmpty()) sb.append("input:  # ${fieldComment(o.fields, true)}\n").append(attributes(o.fields.input))
        else sb.append("# input: TODO the variables this step needs\n")
        if (o.fields.output.isNotEmpty()) sb.append("output:\n").append(attributes(o.fields.output))
        else sb.append("# output: TODO the variables this step returns to the process\n")
        return sb.toString()
    }

    private fun quoteYaml(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    /** The handler of the "task contract" kind: implements the interface the Maven goal generates. */
    fun contractHandlerSource(o: CreateOptions): String {
        val base = "${pascal(o.taskId)}V${o.version}"
        val generated = contractPackage(o.basePackage, o.group)
        val input = if (o.fields.input.isNotEmpty()) "${base}Input" else "Void"
        val output = if (o.fields.output.isNotEmpty()) "${base}Output" else "Void"
        val imports = (listOf("$generated.${base}Task") +
            (if (o.fields.input.isNotEmpty()) listOf("$generated.${base}Input") else emptyList()) +
            (if (o.fields.output.isNotEmpty()) listOf("$generated.${base}Output") else emptyList()) +
            listOf("io.mateu.workflow.worker.api.TaskContext", "org.springframework.stereotype.Component"))
            .filter { o.packageName.isEmpty() || it.substringBeforeLast('.') != o.packageName }
            .joinToString("\n") { "import $it;" }
        return """${pkg(o)}$imports

/**
 * Serves ${describe(o)}: task contract `${o.taskId}@${o.version}` (tasks/${o.taskId}.task.yaml).
 *
 * <p>${base}Task is generated by the workflow-maven-plugin (generate-worker-sources) and registered by the generated
 * auto-configuration, so this class needs no registration of its own and runs unchanged embedded (worker-embedded) or
 * in a remote worker service (worker-kafka) that has the same contract.
 */
@Component
public class ${o.className} implements ${base}Task {

    @Override
    public $output handle($input input, TaskContext context) throws Exception {
        // TODO: the step's work. Throw one of ${base}Task's errors (or a TaskFailure) to fail it with a business code.
        throw new UnsupportedOperationException("TODO: implement step '${o.stepId}'");
    }
}
"""
    }

    data class NewFile(val path: String, val content: String)

    /** What a create writes, relative to the module root. */
    fun files(o: CreateOptions, sourceRoot: String = "src/main/java", resourcesRoot: String = "src/main/resources"): List<NewFile> {
        val dir = sourceRoot + if (o.packageName.isEmpty()) "" else "/" + o.packageName.replace('.', '/')
        return when (o.kind) {
            Kind.HANDLER -> listOf(NewFile("$dir/${o.className}.java", handlerSource(o)),
                NewFile("$dir/${registrationClassName(o.className)}.java", registrationSource(o)))
            Kind.CONTRACT -> listOf(NewFile("$resourcesRoot/tasks/${o.taskId}.task.yaml", contractYaml(o)),
                NewFile("$dir/${o.className}.java", contractHandlerSource(o)))
        }
    }

    // ── Where it goes ───────────────────────────────────────────────────────────────────────────────────────

    data class BuildInfo(val basePackage: String?, val group: String?, val wired: Boolean)

    fun buildInfo(text: String): BuildInfo {
        fun tag(name: String) = Regex("<${Regex.escape(name)}>\\s*([^<\\s]+)\\s*</${Regex.escape(name)}>").find(text)?.groupValues?.get(1)
        return BuildInfo(tag("ec.basePackage") ?: tag("basePackage") ?: tag("eventconductor.generate.basePackage"), tag("ec.group"),
            Regex("task-(?:module|service)-parent|generate-worker-sources").containsMatchIn(text))
    }

    private fun packageOf(text: String) = Regex("""(?m)^\s*package\s+([\w.]+)\s*;?""").find(text)?.groupValues?.get(1)

    /** Where the module's handlers are, else the application's package, else the shortest one, else com.example. */
    fun defaultPackage(moduleFiles: List<Source>): String {
        val withPackage = moduleFiles.mapNotNull { f -> packageOf(f.text)?.let { f to it } }
        withPackage.firstOrNull { (f, _) -> Regex("""\bimplements\s+[^{]*\b(?:TaskHandler|\w+V\d+Task)\b|\bTaskRegistration\s*<""").containsMatchIn(f.text) }?.let { return it.second }
        withPackage.firstOrNull { (f, _) -> Regex("""@(?:SpringBootApplication|WorkflowEmbeddedApplication|EnableAutoConfiguration)\b""").containsMatchIn(f.text) }?.let { return it.second }
        return withPackage.map { it.second }.sortedWith(compareBy<String> { it.split('.').size }.thenBy { it }).firstOrNull() ?: "com.example"
    }

    fun isJavaPackage(name: String) = name.isEmpty() || Regex("""^[A-Za-z_$][\w$]*(?:\.[A-Za-z_$][\w$]*)*$""").matches(name)
    fun isJavaClassName(name: String) = Regex("""^[A-Z_$][\w$]*$""").matches(name)

    /** `<url or path>:<line>` → its two halves. */
    fun parseRef(ref: String): Location {
        val m = Regex("""^(.*):(\d+)$""").find(ref) ?: return Location(ref, 1)
        return Location(m.groupValues[1], m.groupValues[2].toInt())
    }
}
