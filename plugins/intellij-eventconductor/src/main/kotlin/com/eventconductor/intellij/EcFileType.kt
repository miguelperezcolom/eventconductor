package com.eventconductor.intellij

import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.search.FilenameIndex
import com.intellij.psi.search.GlobalSearchScope
import org.jetbrains.yaml.YAMLFileType
import org.jetbrains.yaml.YAMLLanguage
import javax.swing.Icon

/**
 * The file type of `.ec`, `.ecform`, `.ecrule` and `.ectask`: YAML (a JSON superset), under a name
 * of its own.
 *
 * These extensions used to be added to the YAML plugin's own file type
 * (`<fileType name="YAML" extensions="ec;..."/>`). That works until the IDE records a
 * `<removed_mapping ext="ec" type="YAML" approved="true"/>` in its `filetypes.xml`. The platform
 * writes one for every mapping that is missing when the File Types settings page is applied (so a
 * page whose snapshot predates the plugin's mapping drops it), and when a conflict between two file
 * types claiming the extension is resolved against YAML. From then on the IDE removes `*.ec` from YAML on every
 * start, whatever the plugin declares and whatever version is installed: the file is plain text,
 * so it has no YAML PSI, the YAML JSON-schema enabler (which wants a [LanguageFileType] whose
 * language is YAML) rejects it, and there is neither highlighting nor validation.
 *
 * A file type of our own is keyed by its own name, so that stale YAML entry no longer touches it,
 * and a user who really wants `.ec` elsewhere removes it from this type — which the IDE then
 * respects. Its language is YAML, so highlighting, formatting, the YAML inspections and the
 * JSON-schema providers all apply exactly as before. It is a *secondary* file type of the language,
 * so YAML's own file type stays the one the language is associated with.
 *
 * The compound workflow suffixes (`*.workflow.yaml`, `*.ec.yaml`, ...) are not claimed here: they
 * end in `.yaml`, so they already are YAML files, and the schema and editor providers recognise them
 * by name ([EcFiles]).
 */
object EcFileType : LanguageFileType(YAMLLanguage.INSTANCE, true) {
    override fun getName(): String = "EventConductor"

    override fun getDescription(): String = "EventConductor definition (YAML or JSON)"

    override fun getDefaultExtension(): String = "ec"

    override fun getIcon(): Icon? = YAMLFileType.YML.icon
}

/** Which files hold which kind of EventConductor definition, by name. */
object EcFiles {

    /**
     * The workflow-definition file names: the `.ec` extension and the compound suffixes that say
     * "workflow" while staying `.yaml` files. Must match the engine's `DefinitionFileFormat` and the
     * VS Code extension's `customEditors` / `yamlValidation` entries.
     */
    val WORKFLOW_SUFFIXES = listOf(".ec", ".workflow.yaml", ".workflow.yml", ".ec.yaml", ".ec.yml")

    fun isWorkflow(file: VirtualFile): Boolean = isWorkflowName(file.name)

    fun isWorkflowName(fileName: String): Boolean {
        val name = fileName.lowercase()
        return WORKFLOW_SUFFIXES.any { name.endsWith(it) && name.length > it.length }
    }

    /** `charge.task.yaml` / `.yml`, or the older `charge.ectask` (the engine's `EcFileKinds`). */
    fun isTask(file: VirtualFile): Boolean = isKind(file.name, "task")

    /** `pricing.rule.yaml` / `.yml`, or the older `pricing.ecrule`. */
    fun isRule(file: VirtualFile): Boolean = isKind(file.name, "rule")

    /** `slack.connector.yaml` / `.yml`, or the older `slack.ecconnector`. */
    fun isConnectorName(fileName: String): Boolean = isKind(fileName, "connector")

    /** `<base>.<kind>.yaml` / `.yml`, or the older `<base>.ec<kind>`. */
    fun isKind(fileName: String, kind: String): Boolean {
        val name = fileName.lowercase()
        return listOf(".$kind.yaml", ".$kind.yml", ".ec$kind").any { name.endsWith(it) && name.length > it.length }
    }

    /** The project's files of a kind, under any of its names. */
    fun ofKind(project: Project, kind: String): List<VirtualFile> {
        val scope = GlobalSearchScope.projectScope(project)
        return listOf("yaml", "yml", "ec$kind").flatMap { FilenameIndex.getAllFilesByExt(project, it, scope) }
            .filter { isKind(it.name, kind) }
    }

    /** The name new files of a kind get: `<base>.task.yaml`. */
    fun preferredName(base: String, kind: String): String = "$base.$kind.yaml"

    /** A form's file names; `.ecform` is what it was called before. The engine's `FormDrawing` has the same. */
    val FORM_SUFFIXES = listOf(".form.yaml", ".form.yml", ".ecform")

    fun isForm(file: VirtualFile): Boolean = formBase(file.name) != null

    /** `approval.form.yaml` → `approval`, or null when it is no form. */
    fun formBase(name: String): String? =
        FORM_SUFFIXES.firstOrNull { name.lowercase().endsWith(it) }?.let { name.dropLast(it.length) }
}
