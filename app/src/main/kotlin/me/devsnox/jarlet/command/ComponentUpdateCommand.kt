package me.devsnox.jarlet.command

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.flag
import me.devsnox.jarlet.command.lib.JarletCommand
import me.devsnox.jarlet.command.lib.serverCommandBody
import me.devsnox.jarlet.service.ComponentService
import me.devsnox.jarlet.service.JarletServiceException

class ComponentUpdateCommand : JarletCommand(name = "update") {
    override fun help(context: Context) = "Reconcile one component's packages, configuration, files, and reloads."
    private val targetAndComponent by argument("name-or-component").multiple()
    private val dryRun by option("--dry-run", help = "Validate and show changes without modifying the instance.").flag()
    private val diagnose by option("--diagnose", help = "Show detailed selector and type diagnostics; requires --dry-run.").flag()

    override fun run() = serverCommandBody {
        val (name, component) = when (targetAndComponent.size) {
            1 -> null to targetAndComponent.single()
            2 -> targetAndComponent[0] to targetAndComponent[1]
            else -> throw JarletServiceException.InvalidInput("Use: jarlet component update [<name>] <component>")
        }
        if (diagnose && !dryRun) {
            throw JarletServiceException.InvalidInput("--diagnose requires --dry-run")
        }
        ComponentService.update(name, component, dryRun, diagnose)
    }
}
