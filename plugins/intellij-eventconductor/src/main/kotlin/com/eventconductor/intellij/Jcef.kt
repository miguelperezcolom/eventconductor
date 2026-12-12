package com.eventconductor.intellij

import com.intellij.ui.jcef.JBCefApp

/**
 * Whether the graph and form editors can embed a browser here. Their providers step aside when
 * it cannot, so the file opens in the plain YAML editor instead of a tab that closes at once.
 *
 * The [LinkageError] is the IDE (2026.2 on) without the JCEF plugin, or with it disabled: then
 * `JBCefApp` is not on this plugin's class path at all (see the optional dependency in plugin.xml).
 * `isSupported()` is false where JCEF exists but cannot run (some remote / headless setups).
 */
object Jcef {
    val isAvailable: Boolean by lazy {
        try {
            JBCefApp.isSupported()
        } catch (e: LinkageError) {
            false
        }
    }
}
