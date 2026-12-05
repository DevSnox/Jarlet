package me.devsnox.jarlet.command

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.subcommands
import me.devsnox.jarlet.command.lib.JarletCommand

class ComponentCommand : JarletCommand(name = "component") {
    init {
        subcommands(ComponentListCommand(), ComponentUpdateCommand())
    }

    override fun help(context: Context) = "Inspect and reconcile template components."
    override fun run() = Unit
}
