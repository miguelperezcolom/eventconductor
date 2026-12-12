package com.eventconductor.intellij

import com.fasterxml.jackson.databind.JsonNode
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProvider
import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.icons.AllIcons
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Font
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * "Try a step" in IntelliJ: a ▶ in the gutter of every tryable step of a workflow definition. It picks a
 * sample from the sidecar `<name>.ec.samples.yaml` (or chains the last try's output into its variables),
 * renders or executes the step on the configured test engine, and shows what was sent beside what came back.
 * A trigger with `poll:` gets the same ▶: a sample's `cursor` (or none, a first poll, or the cursor the last
 * executed poll left) instead of variables, through `POST /workflow/api/try/poll`.
 */
class TryStepLineMarkerProvider : LineMarkerProvider {

    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
        if (element.firstChild != null) return null
        val file = element.containingFile ?: return null
        val virtualFile = file.virtualFile ?: return null
        if (!EcFiles.isWorkflow(virtualFile) || TrySteps.isSamplesFile(virtualFile.name)) return null
        val document = PsiDocumentManager.getInstance(file.project).getDocument(file) ?: return null
        val steps = CachedValuesManager.getCachedValue(file) {
            CachedValueProvider.Result.create(TrySteps.tryableSteps(file.text), file)
        }
        val offset = element.textRange.startOffset
        val line = document.getLineNumber(offset)
        val step = steps.firstOrNull { it.line == line && document.getLineStartOffset(line) + it.column == offset } ?: return null
        val tooltip = if (step.poll) "Try poll trigger '${step.id}' with a sample cursor"
            else (if (step.executable) "Try" else "Render") + " step '${step.id}' against a sample"
        return LineMarkerInfo(element, element.textRange, AllIcons.Actions.Execute, { tooltip },
            { _, _ -> TryStepFlow.start(file.project, virtualFile, step) }, GutterIconRenderer.Alignment.LEFT, { tooltip })
    }
}

/** Where the test engine is and how to authenticate to it (URL in the IDE's properties, secrets in the password safe). */
internal object TestEngineSettings {
    private const val URL_KEY = "eventconductor.testEngineUrl"
    private const val AUTH_KEY = "eventconductor.testEngineAuth"
    private const val OAUTH_KEY = "eventconductor.testEngineOAuth"
    private const val TITLE = "EventConductor Test Engine"
    private val JSON = com.fasterxml.jackson.databind.ObjectMapper()

    private fun attributes(url: String) = CredentialAttributes(generateServiceName("EventConductor test engine", url))
    private fun refreshAttributes(url: String) = CredentialAttributes(generateServiceName("EventConductor test engine refresh token", url))

    /** The configured remote test engine's URL, or null. */
    fun url(): String? = PropertiesComponent.getInstance().getValue(URL_KEY)?.takeIf { it.isNotBlank() }

    /** How the IDE authenticates: key, bearer, basic, oauth2-client, oauth2-login or none. */
    fun auth(): String = PropertiesComponent.getInstance().getValue(AUTH_KEY, "none")

    private fun oauthConfig(): OAuth2.Config {
        val stored = PropertiesComponent.getInstance().getValue(OAUTH_KEY)
            ?: throw IllegalStateException("OAuth2 is not configured: run EventConductor: Configure Test Engine.")
        val node = JSON.readTree(stored)
        return OAuth2.Config(node.path("tokenUri").asText(), node.path("clientId").asText(),
            node.path("scope").asText(null), node.path("authorizeUri").asText(null))
    }

    fun client(): TryStepClient {
        val url = PropertiesComponent.getInstance().getValue(URL_KEY)
            ?: throw IllegalStateException("Run EventConductor: Configure Test Engine first.")
        val secret = PasswordSafe.instance.getPassword(attributes(url))
        return when (auth()) {
            "key" -> TryStepClient(url, null, secret)
            "bearer" -> TryStepClient(url, secret?.let { "Bearer $it" }, null)
            "basic" -> TryStepClient(url, secret, null)
            "oauth2-client" -> {
                val config = oauthConfig()
                val clientSecret = secret ?: throw IllegalStateException("The OAuth2 client secret is missing: run EventConductor: Configure Test Engine.")
                TryStepClient(url, null, null, authorizationSupplier = {
                    try { "Bearer " + OAuth2.clientCredentials(config, clientSecret) }
                    catch (e: OAuth2.OAuth2Exception) { throw TryStepClient.EngineException(e.message ?: "OAuth2 failed.") }
                })
            }
            "oauth2-login" -> {
                val config = oauthConfig()
                TryStepClient(url, null, null, authorizationSupplier = {
                    try {
                        "Bearer " + OAuth2.authorizationCode(config, secret,
                            PasswordSafe.instance.getPassword(refreshAttributes(url)),
                            { token -> PasswordSafe.instance.set(refreshAttributes(url), token?.let { Credentials("", it) }) },
                            { uri -> com.intellij.ide.BrowserUtil.browse(uri) })
                    } catch (e: OAuth2.OAuth2Exception) { throw TryStepClient.EngineException(e.message ?: "OAuth2 login failed.") }
                })
            }
            else -> TryStepClient(url, null, null)
        }
    }

    fun configure(project: Project?) {
        val properties = PropertiesComponent.getInstance()
        val url = Messages.showInputDialog(project, "Engine base URL, including its context path if any:",
            TITLE, null, properties.getValue(URL_KEY, "http://127.0.0.1:8080"), null) ?: return
        val endpoint = try { TryStepClient.endpoint(url) } catch (e: IllegalArgumentException) {
            Messages.showErrorDialog(project, e.message, TITLE); return
        }
        val methods = arrayOf("API key", "HTTP Basic", "OAuth2 login (browser)", "OAuth2 client credentials", "Bearer token", "No authentication")
        val choice = Messages.showChooseDialog(project, "How does the IDE authenticate to $endpoint?\n\n" +
            "Use what the engine is configured for: a deployment or engine API key, a user (HTTP Basic), your own login" +
            " with the identity provider (OAuth2 login), a service account (OAuth2 client credentials) or a token you paste.",
            TITLE, null, methods, methods[0])
        if (choice < 0) return
        val auth = listOf("key", "basic", "oauth2-login", "oauth2-client", "bearer", "none")[choice]
        var oauth: OAuth2.Config? = null
        val secret = when (auth) {
            "key" -> Messages.showPasswordDialog(project, "X-Api-Key:", TITLE, null) ?: return
            "bearer" -> Messages.showPasswordDialog(project, "Access token:", TITLE, null) ?: return
            "basic" -> {
                val user = Messages.showInputDialog(project, "Username:", TITLE, null) ?: return
                val password = Messages.showPasswordDialog(project, "Password:", TITLE, null) ?: return
                "Basic " + java.util.Base64.getEncoder().encodeToString("$user:$password".toByteArray())
            }
            "oauth2-client", "oauth2-login" -> {
                val previous = runCatching { oauthConfig() }.getOrNull()
                val tokenUri = Messages.showInputDialog(project, "Token endpoint (e.g. https://idp.example.com/realms/acme/protocol/openid-connect/token):",
                    TITLE, null, previous?.tokenUri ?: "", null) ?: return
                val authorizeUri = if (auth == "oauth2-login") Messages.showInputDialog(project,
                    "Authorization endpoint (e.g. …/protocol/openid-connect/auth). Register http://127.0.0.1/* as a redirect URI of the client:",
                    TITLE, null, previous?.authorizeUri ?: tokenUri.replace(Regex("/token$"), "/auth"), null) ?: return else null
                val clientId = Messages.showInputDialog(project, "Client id:", TITLE, null, previous?.clientId ?: "", null) ?: return
                val scope = Messages.showInputDialog(project, "Scopes, separated by spaces (e.g. eventconductor.deploy; empty for none):",
                    TITLE, null, previous?.scope ?: "", null) ?: return
                oauth = try { OAuth2.Config(tokenUri.trim(), clientId.trim(), scope.trim().ifEmpty { null }, authorizeUri?.trim()) }
                    catch (e: IllegalArgumentException) { Messages.showErrorDialog(project, e.message, TITLE); return }
                if (auth == "oauth2-client") Messages.showPasswordDialog(project, "Client secret:", TITLE, null) ?: return
                else Messages.showPasswordDialog(project, "Client secret (empty for a public client):", TITLE, null)?.ifEmpty { null }
            }
            else -> null
        }
        try {
            // Refuse an unsafe transport before storing anything.
            when (auth) {
                "key" -> TryStepClient(endpoint.toString(), null, secret)
                "none" -> TryStepClient(endpoint.toString(), null, null)
                "oauth2-client", "oauth2-login" -> TryStepClient(endpoint.toString(), null, null, authorizationSupplier = { null })
                else -> TryStepClient(endpoint.toString(), if (auth == "bearer") "Bearer $secret" else secret, null)
            }
        } catch (e: IllegalArgumentException) {
            Messages.showErrorDialog(project, e.message, TITLE); return
        }
        properties.setValue(URL_KEY, endpoint.toString())
        properties.setValue(AUTH_KEY, auth)
        oauth?.let { config ->
            properties.setValue(OAUTH_KEY, JSON.writeValueAsString(mapOf("tokenUri" to config.tokenUri, "clientId" to config.clientId,
                "scope" to config.scope, "authorizeUri" to config.authorizeUri)))
        }
        OAuth2.forget()
        PasswordSafe.instance.set(attributes(endpoint.toString()), secret?.let { Credentials("", it) })
        PasswordSafe.instance.set(refreshAttributes(endpoint.toString()), null)
    }
}

class ConfigureTestEngineAction : AnAction() {
    override fun actionPerformed(e: AnActionEvent) = TestEngineSettings.configure(e.project)
}

/** The steps of a try: pick variables, pick a mode, call the engine in the background, show the result. */
internal object TryStepFlow {

    private data class LastTry(val stepId: String, val sample: String, val variables: Map<String, Any?>, val result: JsonNode)

    private val LAST = Key.create<MutableMap<String, LastTry>>("eventconductor.lastTries")

    private data class Choice(val label: String, val sample: String, val variables: Map<String, Any?>?, val edit: Boolean = false,
                              val cursor: String? = null) {
        override fun toString() = label
    }

    fun start(project: Project, file: VirtualFile, step: TrySteps.TryableStep) {
        val document = FileDocumentManager.getInstance().getDocument(file) ?: return
        val text = document.text
        val sidecarName = TrySteps.samplesName(file.name)
        val sidecar = file.parent?.findChild(sidecarName)
        val samples = try {
            sidecar?.let { TrySteps.parseSamples(VfsUtil.loadText(it)) } ?: emptyList()
        } catch (e: IllegalArgumentException) {
            Messages.showErrorDialog(project, e.message, "Try Step"); return
        }
        val tries = project.getUserData(LAST) ?: mutableMapOf<String, LastTry>().also { project.putUserData(LAST, it) }
        val previous = tries[file.url]
        val choices = buildList {
            if (step.poll) {
                val carried = previous?.takeIf { it.stepId == step.id }?.let { TrySteps.nextCursor(it.result) }
                if (carried != null) {
                    add(Choice("Continue from cursor '$carried' (where the last executed poll left it)",
                        "cursor '$carried' (after the last poll)", emptyMap(), cursor = carried))
                }
                samples.filter { it.cursor != null }.forEach {
                    add(Choice(it.name + " — " + (it.description ?: "cursor '${it.cursor}'"),
                        "cursor '${it.cursor}' (sample '${it.name}')", emptyMap(), cursor = it.cursor))
                }
                add(Choice("No cursor (a first poll)", "no cursor (a first poll)", emptyMap()))
            } else if (previous != null && previous.result.path("outcome").asText() != "FAILED" &&
                previous.result.path("stepType").asText() != TrySteps.POLL_TYPE) {
                add(Choice("Chain after '${previous.stepId}' ('${previous.sample}' + what it wrote)",
                    "${previous.sample} → ${previous.stepId}", TrySteps.chainVariables(previous.variables, previous.result)))
            }
            if (!step.poll) {
                samples.forEach { add(Choice(it.name + (it.description?.let { d -> " — $d" } ?: ""), it.name, it.variables)) }
                add(Choice("No variables", "(none)", emptyMap()))
            }
            add(Choice((if (sidecar == null) "Create " else "Edit ") + "$sidecarName…", "", null, edit = true))
        }
        JBPopupFactory.getInstance().createPopupChooserBuilder(choices)
            .setTitle(if (step.poll) "Cursor for '${step.id}'" else "Variables for '${step.id}'")
            .setItemChosenCallback { choice ->
                if (choice.edit) editSamples(project, file, sidecarName, text, step.id)
                else chooseMode(project, file, text, step, choice, tries)
            }
            .createPopup().showCenteredInCurrentWindow(project)
    }

    private fun chooseMode(project: Project, file: VirtualFile, text: String, step: TrySteps.TryableStep, choice: Choice,
                           tries: MutableMap<String, LastTry>) {
        if (!step.executable) {
            run(project, file, text, step, choice, "render", tries); return
        }
        JBPopupFactory.getInstance().createPopupChooserBuilder(listOf("Render — what it would send, no side effects",
            if (step.poll) "Execute — really call it; nothing marked seen, no process started"
            else "Execute — really call it, outside any process"))
            .setTitle("Try '${step.id}'")
            .setItemChosenCallback { picked -> run(project, file, text, step, choice, if (picked.startsWith("Execute")) "execute" else "render", tries) }
            .createPopup().showCenteredInCurrentWindow(project)
    }

    private fun run(project: Project, file: VirtualFile, text: String, step: TrySteps.TryableStep, choice: Choice,
                    mode: String, tries: MutableMap<String, LastTry>) {
        val variables = choice.variables ?: emptyMap()
        val engine = RunTargets.choose(project, "Try '${step.id}'") ?: return
        object : Task.Backgroundable(project, "${if (mode == "execute") "Executing" else "Rendering"} '${step.id}'", true) {
            override fun run(indicator: ProgressIndicator) {
                val result = try {
                    val (target, body) = TrySteps.request(text, step, variables, choice.cursor, mode)
                    RunTargets.client(project, engine).tryStep(body, target)
                } catch (e: Exception) {
                    ApplicationManager.getApplication().invokeLater {
                        Messages.showErrorDialog(project, e.message ?: "Trying the step failed.", "Try Step")
                    }
                    return
                }
                tries[file.url] = LastTry(step.id, choice.sample, variables, result)
                ApplicationManager.getApplication().invokeLater { TryStepResultDialog(project, result, choice.sample).show() }
            }
        }.queue()
    }

    private fun editSamples(project: Project, file: VirtualFile, sidecarName: String, text: String, stepId: String) {
        val parent = file.parent ?: return
        ApplicationManager.getApplication().runWriteAction {
            val sidecar = parent.findChild(sidecarName) ?: parent.createChildData(this, sidecarName).also {
                VfsUtil.saveText(it, TrySteps.newSamplesFile(text, stepId))
            }
            FileEditorManager.getInstance(project).openFile(sidecar, true)
        }
    }
}

/** What was sent beside what came back. */
private class TryStepResultDialog(project: Project, private val result: JsonNode, private val sample: String) : DialogWrapper(project) {
    init {
        title = (if (result.path("stepType").asText() == TrySteps.POLL_TYPE) "Try Poll — " else "Try Step — ") +
            result.path("stepId").asText()
        isModal = false
        init()
    }

    override fun createCenterPanel(): JComponent {
        val panel = JPanel(BorderLayout(0, JBUI.scale(8)))
        panel.add(JBLabel(TrySteps.summary(result, sample)), BorderLayout.NORTH)
        val splitter = JBSplitter(false, 0.5f)
        splitter.firstComponent = pane("Sent", TrySteps.sent(result))
        splitter.secondComponent = pane("Received", TrySteps.received(result))
        panel.add(splitter, BorderLayout.CENTER)
        panel.preferredSize = Dimension(JBUI.scale(1000), JBUI.scale(560))
        return panel
    }

    private fun pane(title: String, text: String): JComponent {
        val area = JBTextArea(text).apply { isEditable = false; font = Font(Font.MONOSPACED, Font.PLAIN, font.size) }
        return JPanel(BorderLayout()).apply {
            add(JBLabel(title), BorderLayout.NORTH)
            add(JBScrollPane(area), BorderLayout.CENTER)
        }
    }
}
