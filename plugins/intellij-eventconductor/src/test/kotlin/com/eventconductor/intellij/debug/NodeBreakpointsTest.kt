package com.eventconductor.intellij.debug

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.xdebugger.XDebuggerManager
import com.intellij.xdebugger.breakpoints.XBreakpointType

/** Node breakpoints on the graph are the EventConductor line breakpoints of the steps' items. */
class NodeBreakpointsTest : BasePlatformTestCase() {

    // 0-based lines:
    //  0 name / 1 steps / 2 start (flow) / 3-6 approve / 7-14 sub (PROCESS with an inline body: 10-11 inner) / 15 done
    private val definition = """
        name: Approval
        steps:
          - { id: start, type: START, name: Start }
          - id: approve
            type: USER_TASK
            name: Approve

          - id: sub
            type: PROCESS
            steps:
              - id: inner
                type: ACTION
              - { id: inner-end, type: END }
            preconditionStepId: approve
            name: Sub
          - { id: done, type: END, preconditionStepId: sub }
    """.trimIndent() + "\n"

    fun testStepBlocksMatchTheRunnersReading() {
        val blocks = StepBlocks.parse(definition)
        assertEquals(listOf("start", "approve", "sub", "inner", "inner-end", "done"), blocks.map { it.id })
        val approve = blocks.single { it.id == "approve" }
        assertEquals(StepBlocks.Block("approve", 3, 3, 5, 0), approve)
        assertEquals("a blank line after an item is in no step", null, StepBlocks.stepAt(blocks, 6))
        assertEquals("start", StepBlocks.stepAt(blocks, 2)?.id)
        assertEquals("inner", StepBlocks.stepAt(blocks, 11)?.id)
        assertEquals("the innermost item wins", "inner-end", StepBlocks.stepAt(blocks, 12)?.id)
        assertEquals("the PROCESS's own lines after its body", "sub", StepBlocks.stepAt(blocks, 13)?.id)
        assertEquals("done", StepBlocks.stepAt(blocks, 15)?.id)
        assertNull(StepBlocks.stepAt(blocks, 0))
        assertTrue(StepBlocks.parse("steps: [ unclosed").isEmpty())
        assertTrue(StepBlocks.parse("").isEmpty())
    }

    fun testNodeBreakpointsAndTheirToggle() {
        val blocks = StepBlocks.parse(definition)
        assertEquals(listOf("approve", "start"), StepBlocks.nodeBreakpoints(blocks, listOf(5, 2, 4, 0)))
        assertEquals(StepBlocks.Toggle(emptyList(), 3), StepBlocks.toggle(blocks, "approve", listOf(2)))
        assertEquals(StepBlocks.Toggle(listOf(4, 5), null), StepBlocks.toggle(blocks, "approve", listOf(5, 4, 2)))
        assertNull(StepBlocks.toggle(blocks, "nope", emptyList()))
    }

    fun testATogglePutsTheBreakpointOnTheIdLineAndTakesItAway() {
        val file = myFixture.configureByText("approval.ec.yaml", definition).virtualFile
        val nodes = NodeBreakpoints(project, file)
        val manager = XDebuggerManager.getInstance(project).breakpointManager
        val type = XBreakpointType.EXTENSION_POINT_NAME.findExtension(WorkflowLineBreakpointType::class.java)!!
        fun lines() = manager.getBreakpoints(type).filter { it.fileUrl == file.url }.map { it.line }.sorted()

        assertEquals(emptyList<String>(), nodes.current())
        nodes.toggle("approve")
        assertEquals(listOf(3), lines())
        assertEquals(listOf("approve"), nodes.current())

        // A line breakpoint typed in the YAML, deeper in the item, is the node's breakpoint too.
        com.intellij.openapi.application.WriteAction.run<Throwable> {
            manager.addLineBreakpoint(type, file.url, 11, WorkflowBreakpointProperties())
        }
        assertEquals(listOf("approve", "inner"), nodes.current())

        nodes.toggle("approve")
        assertEquals(listOf(11), lines())

        // Disabled: no dot; the toggle enables it again rather than adding a second one.
        nodes.toggle("inner")
        assertEquals(emptyList<Int>(), lines())
        nodes.toggle("done")
        manager.getBreakpoints(type).single { it.fileUrl == file.url }.isEnabled = false
        assertEquals(emptyList<String>(), nodes.current())
        nodes.toggle("done")
        assertEquals(listOf(15), lines())
        assertEquals(listOf("done"), nodes.current())

        nodes.toggle("nope") // an unknown step changes nothing
        assertEquals(listOf(15), lines())
        com.intellij.openapi.application.WriteAction.run<Throwable> {
            manager.getBreakpoints(type).filter { it.fileUrl == file.url }.forEach { manager.removeBreakpoint(it) }
        }
    }
}
