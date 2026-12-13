package com.eventconductor.intellij.debug

import com.eventconductor.intellij.EcFiles
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFileFactory
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import com.intellij.util.xmlb.annotations.Attribute
import com.intellij.xdebugger.breakpoints.XBreakpoint
import com.intellij.xdebugger.breakpoints.XBreakpointProperties
import com.intellij.xdebugger.breakpoints.XBreakpointType
import com.intellij.xdebugger.breakpoints.XLineBreakpoint
import com.intellij.xdebugger.breakpoints.XLineBreakpointType
import com.intellij.xdebugger.breakpoints.ui.XBreakpointCustomPropertiesPanel
import com.intellij.xdebugger.evaluation.XDebuggerEditorsProviderBase
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import javax.swing.JComponent

/** A step breakpoint's own setting: stop on the n-th time only (DAP `hitCondition`). The condition is the platform's. */
class WorkflowBreakpointProperties : XBreakpointProperties<WorkflowBreakpointProperties>() {
    @get:Attribute("hitCount") var hitCount: String? = null
    override fun getState() = this
    override fun loadState(state: WorkflowBreakpointProperties) { hitCount = state.hitCount }
}

/**
 * A breakpoint on a line of a workflow definition (`*.ec.yaml`, `.ec`, …): the runner maps it to the step whose item
 * holds the line and stops before that step runs. Its condition is an expression over the process variables.
 */
class WorkflowLineBreakpointType : XLineBreakpointType<WorkflowBreakpointProperties>(ID, "EventConductor Step Breakpoints") {
    override fun canPutAt(file: VirtualFile, line: Int, project: Project): Boolean = EcFiles.isWorkflow(file)
    override fun createBreakpointProperties(file: VirtualFile, line: Int) = WorkflowBreakpointProperties()
    override fun getEditorsProvider(breakpoint: XLineBreakpoint<WorkflowBreakpointProperties>, project: Project) = WorkflowEditorsProvider
    override fun createCustomPropertiesPanel(project: Project): XBreakpointCustomPropertiesPanel<XLineBreakpoint<WorkflowBreakpointProperties>> =
        HitCountPanel()
    override fun getDisplayText(breakpoint: XLineBreakpoint<WorkflowBreakpointProperties>): String =
        "Step at ${breakpoint.presentableFilePath}:${breakpoint.line + 1}"

    companion object { const val ID = "eventconductor-step" }
}

/** "Step failures": stop when a step fails, before retries or compensation (DAP exception filter `failure`). */
class WorkflowFailureBreakpointType :
    XBreakpointType<XBreakpoint<XBreakpointProperties<*>>, XBreakpointProperties<*>>(ID, "EventConductor Step Failures") {
    override fun getDisplayText(breakpoint: XBreakpoint<XBreakpointProperties<*>>): String = "Step failures (before retry / compensation)"
    override fun createDefaultBreakpoint(creator: XBreakpointType.XBreakpointCreator<XBreakpointProperties<*>>): XBreakpoint<XBreakpointProperties<*>> =
        creator.createBreakpoint(null).also { it.isEnabled = false }

    companion object { const val ID = "eventconductor-failure" }
}

private class HitCountPanel : XBreakpointCustomPropertiesPanel<XLineBreakpoint<WorkflowBreakpointProperties>>() {
    private val field = JBTextField(6)
    override fun getComponent(): JComponent = FormBuilder.createFormBuilder()
        .addLabeledComponent(JBLabel("Hit count (stop on the n-th time):"), field).panel
    override fun loadFrom(breakpoint: XLineBreakpoint<WorkflowBreakpointProperties>) { field.text = breakpoint.properties?.hitCount.orEmpty() }
    override fun saveTo(breakpoint: XLineBreakpoint<WorkflowBreakpointProperties>) {
        breakpoint.properties?.hitCount = field.text.trim().ifEmpty { null }
    }
}

/** Conditions, watches and Evaluate are typed as plain text: the engine's expression language, checked by the runner. */
object WorkflowEditorsProvider : XDebuggerEditorsProviderBase() {
    override fun getFileType(): FileType = PlainTextFileType.INSTANCE
    override fun createExpressionCodeFragment(project: Project, text: String, context: PsiElement?, isPhysical: Boolean): PsiFile =
        PsiFileFactory.getInstance(project).createFileFromText("expression.txt", PlainTextFileType.INSTANCE, text, System.currentTimeMillis(), isPhysical)
}
