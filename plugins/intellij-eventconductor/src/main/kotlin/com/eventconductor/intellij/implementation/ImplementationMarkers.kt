package com.eventconductor.intellij.implementation

import com.eventconductor.intellij.EcFiles
import com.eventconductor.intellij.debug.StepBlocks
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProvider
import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler
import com.intellij.icons.AllIcons
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.util.PsiModificationTracker
import java.awt.event.MouseEvent

/** The ACTION steps of a workflow file whose `id` value is [element] (a leaf on the step's `id` line), if any. */
internal object ActionIds {

    data class ActionAt(val id: String, val task: String?, val idLine: Int)

    fun actions(file: PsiFile): List<ActionAt> = CachedValuesManager.getCachedValue(file) {
        val text = file.text
        val blocks = StepBlocks.parse(text)
        val used = HashSet<Int>()
        val actions = ActionImplementations.actionSteps(ActionImplementations.parseDefinition(text)).mapNotNull { action ->
            val block = blocks.withIndex().firstOrNull { (i, b) -> b.id == action.id && i !in used } ?: return@mapNotNull null
            used += block.index
            ActionAt(action.id, action.task, block.value.idLine)
        }
        CachedValueProvider.Result.create(actions, file)
    }

    fun at(element: PsiElement): ActionAt? {
        if (element.firstChild != null) return null
        val file = element.containingFile ?: return null
        val vf = file.virtualFile ?: return null
        if (!EcFiles.isWorkflow(vf)) return null
        val document = PsiDocumentManager.getInstance(file.project).getDocument(file) ?: return null
        val line = document.getLineNumber(element.textRange.startOffset)
        val raw = element.text.trim().removeSurrounding("\"").removeSurrounding("'")
        return actions(file).firstOrNull { it.idLine == line && it.id == raw }
    }

    /** The code behind an ACTION, cached until the next PSI change anywhere. */
    fun implementations(file: PsiFile, action: ActionAt): List<ActionImplementations.Entry> {
        val all = CachedValuesManager.getCachedValue(file) {
            CachedValueProvider.Result.create(java.util.concurrent.ConcurrentHashMap<String, List<ActionImplementations.Entry>>(), PsiModificationTracker.MODIFICATION_COUNT)
        }
        return all.getOrPut(action.id + "@" + action.task) { ProjectImplementations.findOne(file.project, action.id, action.task) }
    }
}

/**
 * A gutter icon on each ACTION step's `id` line: the code behind it (click: go to it; a list when several), or a muted
 * "create" one when nothing was found (click: Create implementation…). Searched off the EDT, as slow markers are.
 */
class ImplementationLineMarkerProvider : LineMarkerProvider {

    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? = null

    override fun collectSlowLineMarkers(elements: MutableList<out PsiElement>, result: MutableCollection<in LineMarkerInfo<*>>) {
        for (element in elements) {
            val action = ActionIds.at(element) ?: continue
            val file = element.containingFile
            val found = ActionIds.implementations(file, action)
            val tooltip = when (found.size) {
                0 -> "No code found for '${action.task ?: action.id}': create an implementation…"
                1 -> "Go to ${found[0].label} (${found[0].kind})"
                else -> "${found.size} implementations: " + found.joinToString(", ") { it.label }
            }
            val icon = if (found.isEmpty()) AllIcons.General.Add else AllIcons.Gutter.ImplementedMethod
            result += LineMarkerInfo(element, element.textRange, icon, { tooltip }, { event, at -> open(event, at, action, found) },
                GutterIconRenderer.Alignment.RIGHT, { tooltip })
        }
    }

    private fun open(event: MouseEvent, element: PsiElement, action: ActionIds.ActionAt, found: List<ActionImplementations.Entry>) {
        val project = element.project
        val vf = element.containingFile?.virtualFile ?: return
        when (found.size) {
            0 -> CreateImplementation.start(project, vf, action.id)
            1 -> ProjectImplementations.navigate(project, found[0].ref)
            else -> chooser(project, action, vf, found).show(com.intellij.ui.awt.RelativePoint(event))
        }
    }

    private fun chooser(project: com.intellij.openapi.project.Project, action: ActionIds.ActionAt, vf: com.intellij.openapi.vfs.VirtualFile,
                        found: List<ActionImplementations.Entry>) =
        JBPopupFactory.getInstance().createPopupChooserBuilder(found.map { "${it.label} · ${it.kind}" } + CREATE)
            .setTitle("Implementations of '${action.id}'")
            .setItemChosenCallback { chosen ->
                if (chosen == CREATE) CreateImplementation.start(project, vf, action.id)
                else found.firstOrNull { "${it.label} · ${it.kind}" == chosen }?.let { ProjectImplementations.navigate(project, it.ref) }
            }
            .createPopup()

    private companion object { const val CREATE = "Create implementation…" }
}

/** Ctrl/Cmd+click on an ACTION's `id` value: the code behind it. */
class ImplementationGotoDeclarationHandler : GotoDeclarationHandler {
    override fun getGotoDeclarationTargets(source: PsiElement?, offset: Int, editor: Editor?): Array<PsiElement>? {
        val element = source ?: return null
        val action = ActionIds.at(element) ?: return null
        val project = element.project
        return ActionIds.implementations(element.containingFile, action).mapNotNull { entry ->
            val vf = ProjectImplementations.fileOf(entry.ref) ?: return@mapNotNull null
            val psi = PsiManager.getInstance(project).findFile(vf) ?: return@mapNotNull null
            val document = PsiDocumentManager.getInstance(project).getDocument(psi) ?: return@mapNotNull null
            val line = (ActionImplementations.parseRef(entry.ref).line - 1).coerceIn(0, maxOf(0, document.lineCount - 1))
            val start = document.getLineStartOffset(line)
            val text = document.charsSequence
            var at = start
            while (at < document.getLineEndOffset(line) && text[at].isWhitespace()) at++
            psi.findElementAt(at)
        }.toTypedArray().takeIf { it.isNotEmpty() }
    }
}
