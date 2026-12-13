package com.eventconductor.intellij.implementation

import com.eventconductor.intellij.implementation.ActionImplementations.Entry
import com.eventconductor.intellij.implementation.ActionImplementations.Source
import com.eventconductor.intellij.implementation.ActionImplementations.Target
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope

/**
 * A finder that knows a language's PSI, contributed by an optional dependency (the Java one is in
 * eventconductor-java.xml, so the plugin still loads in IDEs without Java). Its entries win over the text reading's.
 */
interface ImplementationFinder {
    /** The code behind [target] in [scope]. Called in a read action, in smart mode. */
    fun find(project: Project, target: Target, scope: GlobalSearchScope): List<Entry>

    companion object {
        val EP_NAME = ExtensionPointName<ImplementationFinder>("io.mateu.eventconductor.implementationFinder")

        /** `<file url>:<1-based line>` of an element (its navigation element: a class's name, a method's name). */
        fun refOf(element: PsiElement): String? {
            val target = element.navigationElement ?: element
            val file = target.containingFile ?: return null
            val vf = file.virtualFile ?: return null
            val document = PsiDocumentManager.getInstance(file.project).getDocument(file) ?: return null
            return "${vf.url}:${document.getLineNumber(target.textOffset.coerceIn(0, document.textLength)) + 1}"
        }
    }
}

/**
 * The code behind a definition's ACTION steps, over the whole project — every module, so a separate worker service
 * opened in the same project counts: the text reading of [ActionImplementations] on every Java / Kotlin source,
 * refined by the PSI finders when the index is ready.
 */
object ProjectImplementations {

    private val EXCLUDED = Regex("""/(?:target|build|out|bin|node_modules|\.gradle|generated|generated-sources)/""")

    /** The project's Java and Kotlin sources (not build output, not generated). Call in a read action. */
    fun sources(project: Project): List<Source> {
        val scope = GlobalSearchScope.projectScope(project)
        val documents = FileDocumentManager.getInstance()
        return listOf("java", "kt").flatMap { FilenameIndex.getAllFilesByExt(project, it, scope) }
            .filter { !EXCLUDED.containsMatchIn(it.path) && it.length < 1_000_000 }
            .take(10_000)
            .mapNotNull { vf ->
                val text = documents.getCachedDocument(vf)?.text ?: runCatching { VfsUtilCore.loadText(vf) }.getOrNull()
                text?.let { Source(vf.url, it) }
            }
    }

    /** The implementations of every ACTION step of a definition text. Call in a read action. */
    fun find(project: Project, definitionText: String, sources: List<Source> = sources(project)): Map<String, List<Entry>> {
        val steps = ActionImplementations.actionSteps(ActionImplementations.parseDefinition(definitionText))
        if (steps.isEmpty()) return emptyMap()
        val text = ActionImplementations.findAll(sources, steps)
        return steps.associate { step ->
            step.id to merge(psi(project, ActionImplementations.target(step.id, step.task)), text[step.id].orEmpty())
        }
    }

    /** The implementations of one step. Call in a read action. */
    fun findOne(project: Project, stepId: String, task: String?, sources: List<Source> = sources(project)): List<Entry> {
        val target = ActionImplementations.target(stepId, task)
        return merge(psi(project, target), ActionImplementations.find(sources, target))
    }

    private fun psi(project: Project, target: Target): List<Entry> {
        if (DumbService.isDumb(project)) return emptyList()
        val scope = GlobalSearchScope.projectScope(project)
        return ImplementationFinder.EP_NAME.extensionList.flatMap {
            try { it.find(project, target, scope) } catch (e: com.intellij.openapi.progress.ProcessCanceledException) { throw e } catch (e: Exception) { emptyList() }
        }.filter { !EXCLUDED.containsMatchIn(it.ref) }
    }

    /** PSI entries first; a text entry is kept unless it is the same place, or the same class or method. */
    fun merge(psi: List<Entry>, text: List<Entry>): List<Entry> {
        val out = psi.distinctBy { it.ref + "|" + it.label }.toMutableList()
        for (entry in text) {
            if (out.any { it.ref == entry.ref || (!entry.weak && !it.weak && it.label == entry.label) }) continue
            out += entry
        }
        return out.sortedBy { if (it.weak) 1 else 0 }
    }

    fun fileOf(ref: String): VirtualFile? = VirtualFileManager.getInstance().findFileByUrl(ActionImplementations.parseRef(ref).path)

    /** Opens the code behind a ref. Call on the EDT. */
    fun navigate(project: Project, ref: String) {
        val location = ActionImplementations.parseRef(ref)
        val file = fileOf(ref) ?: return
        OpenFileDescriptor(project, file, maxOf(0, location.line - 1), 0).navigate(true)
    }
}
