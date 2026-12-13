package com.eventconductor.intellij.debug

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XBreakpointType
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.nodes.MappingNode
import org.yaml.snakeyaml.nodes.Node
import org.yaml.snakeyaml.nodes.ScalarNode
import org.yaml.snakeyaml.nodes.SequenceNode
import java.io.StringReader

/**
 * Where each step of a definition is written, 0-based lines: the line of its `id` and the lines its item spans in
 * `steps` (inline PROCESS bodies included, one level deeper). The same reading as the runner's StepLines and the VS
 * Code extension's nodeBreakpoints.ts: a line breakpoint anywhere in a step's item is that step's breakpoint.
 */
internal object StepBlocks {

    data class Block(val id: String, val idLine: Int, val startLine: Int, val endLine: Int, val depth: Int)

    /** Every step, in document order; none when the text does not parse. */
    fun parse(text: String): List<Block> {
        val root = try { Yaml(LoaderOptions()).compose(StringReader(text)) } catch (e: Exception) { return emptyList() }
        val found = mutableListOf<Block>()
        fun visit(steps: Node?, depth: Int) {
            if (steps !is SequenceNode) return
            for (item in steps.value) {
                if (item !is MappingNode) continue
                val id = valueOf(item, "id") as? ScalarNode
                if (id != null && id.value.isNotEmpty()) {
                    // The end mark of a block item is where what follows begins: back off the whitespace before it.
                    var end = item.endMark.index
                    val start = item.startMark.index
                    while (end > start && text[end - 1].isWhitespace()) end--
                    found += Block(id.value, id.startMark.line, item.startMark.line, lineAt(text, maxOf(start, end - 1)), depth)
                }
                visit(valueOf(item, "steps"), depth + 1)
            }
        }
        if (root is MappingNode) visit(valueOf(root, "steps"), 0)
        return found.sortedBy { it.idLine }
    }

    private fun valueOf(mapping: MappingNode, key: String): Node? =
        mapping.value.firstOrNull { (it.keyNode as? ScalarNode)?.value == key }?.valueNode

    private fun lineAt(text: String, index: Int): Int {
        var line = 0
        for (i in 0 until minOf(index, text.length)) if (text[i] == '\n') line++
        return line
    }

    /** The innermost step whose item holds [line]. */
    fun stepAt(blocks: List<Block>, line: Int): Block? =
        blocks.filter { line in it.startLine..it.endLine }.maxByOrNull { it.depth }

    /** The step ids with a breakpoint, given the (enabled) breakpoint lines of the file. */
    fun nodeBreakpoints(blocks: List<Block>, lines: Collection<Int>): List<String> =
        lines.mapNotNull { stepAt(blocks, it)?.id }.distinct().sorted()

    /** What a click on a node's dot does: remove every breakpoint inside the step, or add one on its `id` line. */
    data class Toggle(val removeLines: List<Int>, val addLine: Int?)

    fun toggle(blocks: List<Block>, stepId: String, lines: Collection<Int>): Toggle? {
        val block = blocks.firstOrNull { it.id == stepId } ?: return null
        val inside = lines.filter { stepAt(blocks, it)?.id == stepId }.sorted()
        return if (inside.isNotEmpty()) Toggle(inside, null) else Toggle(emptyList(), block.idLine)
    }
}

/** A definition file's node breakpoints, kept as EventConductor line breakpoints in the IDE's breakpoint manager. */
internal class NodeBreakpoints(private val project: Project, private val file: VirtualFile) {

    private fun type(): WorkflowLineBreakpointType =
        XBreakpointType.EXTENSION_POINT_NAME.findExtension(WorkflowLineBreakpointType::class.java)!!

    private fun lineBreakpoints(): List<XLineBreakpoint<WorkflowBreakpointProperties>> =
        XDebuggerManager.getInstance(project).breakpointManager.getBreakpoints(type()).filter { it.fileUrl == file.url }

    private fun blocks(): List<StepBlocks.Block> = runReadAction {
        FileDocumentManager.getInstance().getDocument(file)?.text?.let { StepBlocks.parse(it) } ?: emptyList()
    }

    /** The step ids that have an enabled breakpoint on a line of their item. */
    fun current(): List<String> = StepBlocks.nodeBreakpoints(blocks(), lineBreakpoints().filter { it.isEnabled }.map { it.line })

    /** Adds or removes the step's breakpoint. Call on the EDT. */
    fun toggle(stepId: String) {
        // Decided on the enabled ones, as the dot shows them; a disabled breakpoint on the id line is enabled again.
        val existing = lineBreakpoints()
        val toggle = StepBlocks.toggle(blocks(), stepId, existing.filter { it.isEnabled }.map { it.line }) ?: return
        val manager = XDebuggerManager.getInstance(project).breakpointManager
        ApplicationManager.getApplication().runWriteAction {
            existing.filter { it.isEnabled && it.line in toggle.removeLines }.forEach { manager.removeBreakpoint(it) }
            toggle.addLine?.let { line ->
                val disabled = existing.firstOrNull { it.line == line }
                if (disabled != null) disabled.isEnabled = true
                else manager.addLineBreakpoint(type(), file.url, line, WorkflowBreakpointProperties())
            }
        }
    }
}
