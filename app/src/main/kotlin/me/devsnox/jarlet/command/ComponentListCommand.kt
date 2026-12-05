package me.devsnox.jarlet.command

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import me.devsnox.jarlet.Log
import me.devsnox.jarlet.command.lib.JarletCommand
import me.devsnox.jarlet.command.lib.serverCommandBody
import me.devsnox.jarlet.service.ComponentService

class ComponentListCommand : JarletCommand(name = "list") {
    override fun help(context: Context) = "List components declared by a server template."
    private val name: String? by argument("name").optional()

    override fun run() = serverCommandBody {
        val components = ComponentService.list(name)
        if (components.isEmpty()) {
            Log.info("No components declared")
            return@serverCommandBody
        }
        val active = components.filter { it.enabled }.map { it.name }.sorted()
        val inactive = components.filterNot { it.enabled }.map { it.name }.sorted()
        Log.info("Active (${active.size}): ${active.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "-"}")
        Log.info("Inactive (${inactive.size}): ${inactive.takeIf { it.isNotEmpty() }?.joinToString(", ") ?: "-"}")
    }
}
