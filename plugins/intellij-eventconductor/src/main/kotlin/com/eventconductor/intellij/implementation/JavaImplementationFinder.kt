package com.eventconductor.intellij.implementation

import com.eventconductor.intellij.implementation.ActionImplementations.Entry
import com.eventconductor.intellij.implementation.ActionImplementations.Target
import com.intellij.openapi.project.Project
import com.intellij.psi.JavaPsiFacade
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiLambdaExpression
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiMethodReferenceExpression
import com.intellij.psi.PsiNewExpression
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiShortNamesCache
import com.intellij.psi.search.searches.ClassInheritorsSearch
import com.intellij.psi.search.searches.ReferencesSearch

/**
 * The Java PSI reading (registered only when the Java plugin is there, eventconductor-java.xml): the inheritors of
 * the generated `<Id>V<n>Task` interfaces, and the handlers passed to `new TaskRegistration<>("<id>", <n>, …)`,
 * resolved through the PSI (a method reference to its method, a variable or an expression to its class). Kotlin
 * inheritors of a Java interface come along through their light classes; everything else is the text reading's.
 */
class JavaImplementationFinder : ImplementationFinder {

    override fun find(project: Project, target: Target, scope: GlobalSearchScope): List<Entry> {
        val out = mutableListOf<Entry>()
        val all = GlobalSearchScope.allScope(project)
        val base = ActionImplementations.pascal(target.id)
        val names = PsiShortNamesCache.getInstance(project)
        val versions = target.version?.let { listOf(it) } ?: (1..50).toList()
        for (version in versions) {
            for (contract in names.getClassesByName("${base}V${version}Task", all)) {
                if (!contract.isInterface) continue
                for (implementation in ClassInheritorsSearch.search(contract, scope, true).findAll()) {
                    if (implementation.isInterface) continue
                    val ref = ImplementationFinder.refOf(implementation) ?: continue
                    out += Entry(implementation.name ?: continue, "implements ${contract.name}", ref)
                }
            }
        }

        val facade = JavaPsiFacade.getInstance(project)
        val registration = facade.findClass(REGISTRATION, all) ?: return out
        val constants = facade.constantEvaluationHelper
        for (reference in ReferencesSearch.search(registration, scope).findAll()) {
            val created = reference.element.parent as? PsiNewExpression ?: continue
            val args = created.argumentList?.expressions ?: continue
            if (args.size < 2 || constant(constants, args[0]) != target.id) continue
            val version = (constant(constants, args[1]) as? Number)?.toInt()
            if (target.version != null && version != target.version) continue
            val file = created.containingFile
            val line = PsiDocumentManager.getInstance(project).getDocument(file)?.getLineNumber(created.textOffset)?.plus(1) ?: continue
            val where = "${file.name}:$line"
            val here = ImplementationFinder.refOf(created) ?: continue
            when (val handler = args.last()) {
                // Unresolved (incomplete code, a missing library): nothing here, the text reading still has its say.
                is PsiMethodReferenceExpression -> (handler.resolve() as? PsiMethod)?.let { method ->
                    out += Entry("${method.containingClass?.name ?: "?"}.${method.name}", "TaskHandler · $where", ImplementationFinder.refOf(method) ?: here)
                }
                is PsiLambdaExpression -> out += Entry(where, "TaskRegistration (lambda)", here)
                else -> handlerClass(handler)?.takeIf { it.qualifiedName != HANDLER }?.let { type ->
                    out += Entry(type.name ?: where, "TaskHandler · $where", ImplementationFinder.refOf(type) ?: here)
                }
            }
        }
        return out
    }

    /** A constant's value; a final variable initialised with a literal too, when the JDK is not there to evaluate. */
    private fun constant(constants: com.intellij.psi.PsiConstantEvaluationHelper, expression: com.intellij.psi.PsiExpression): Any? {
        constants.computeConstantExpression(expression)?.let { return it }
        val variable = (expression as? com.intellij.psi.PsiReferenceExpression)?.resolve() as? com.intellij.psi.PsiVariable
        return ((variable?.initializer ?: expression) as? com.intellij.psi.PsiLiteralExpression)?.value
    }

    /** The class of a handler expression: its type, or, for a variable, its declared type element. */
    private fun handlerClass(handler: com.intellij.psi.PsiExpression): com.intellij.psi.PsiClass? {
        (handler.type as? PsiClassType)?.resolve()?.let { return it }
        val variable = (handler as? com.intellij.psi.PsiReferenceExpression)?.resolve() as? com.intellij.psi.PsiVariable
        return variable?.typeElement?.innermostComponentReferenceElement?.resolve() as? com.intellij.psi.PsiClass
            ?: (handler as? PsiNewExpression)?.classReference?.resolve() as? com.intellij.psi.PsiClass
    }

    private companion object {
        const val REGISTRATION = "io.mateu.workflow.worker.api.TaskRegistration"
        const val HANDLER = "io.mateu.workflow.worker.api.TaskHandler"
    }
}
