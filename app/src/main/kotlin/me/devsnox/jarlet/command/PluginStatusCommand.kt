package me.devsnox.jarlet.command

import com.github.ajalt.clikt.core.Context
import me.devsnox.jarlet.Log
import me.devsnox.jarlet.command.lib.JarletCommand
import me.devsnox.jarlet.plugin.AdapterRegistry

/** `jarlet plugin status`: checks every registered plugin source. */
class PluginStatusCommand : JarletCommand(name = "status") {
    override fun help(context: Context) = "Check plugin source configuration and connectivity."

    override fun run() {
        AdapterRegistry.all().sortedBy { it.sourceName }.forEach { adapter ->
            val status = adapter.status()
            val credentials = when {
                status.credentialSource != null -> "configured (${status.credentialSource})"
                status.configured && status.source == "spiget" -> "not required"
                status.configured -> "configured"
                else -> "not configured"
            }
            val message = "${adapter.displayName}: credentials $credentials; ${status.detail}"
            if (status.connected) Log.info(message) else Log.warn(message)
        }
    }
}
