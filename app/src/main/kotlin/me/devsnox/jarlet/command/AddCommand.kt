package me.devsnox.jarlet.command

import me.devsnox.jarlet.command.lib.JarletCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.multiple
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.option
import me.devsnox.jarlet.Log
import me.devsnox.jarlet.command.lib.serverCommandBody
import me.devsnox.jarlet.service.PluginService

/**
 * `jarlet plugin add <name> <identifier> [--pin <version> | --channel <name>] [--source <hangar|spiget|github>] [--trust]`
 *
 * `source` is inferred from `identifier` by
 * [me.devsnox.jarlet.plugin.SourceResolver.resolveAddIdentifier] (`owner/repo` -> github,
 * numeric -> probe hangar/spiget, name -> hangar exact slug then spiget
 * exact-name search), unless `--source` is given as an explicit escape
 * hatch that skips inference entirely (still validated via
 * [me.devsnox.jarlet.plugin.SourceResolver.validateSourceIdShape]).
 *
 * All validation, declaring, and fetching is [PluginService.add]'s job;
 * this command is just a Clikt-to-service translation plus rendering the
 * returned [PluginService.PluginAddResult].
 */
class AddCommand : JarletCommand(name = "add") {

    override fun help(context: Context) = "Declare and fetch a new plugin for a server."

    private val targetAndIdentifier by argument(
        name = "name-or-identifier",
        help = "<name> <identifier>, or just <identifier> from the current directory.",
    ).multiple()

    private val pin by option("--pin", help = "Pin to an exact version, instead of tracking a channel.")
    private val channel by option("--channel", help = "Track this release channel (default: Release).")
    private val sourceOverride by option(
        "--source",
        help = "Skip source inference; must be one of hangar, spiget, github, modrinth.",
    )
    private val trust by option("--trust", help = "Proceed past an external-hosting gate this adapter can't otherwise resolve.")
        .flag(default = false)
    private val resolveDependencies by option(
        "--resolve-dependencies",
        help = "Automatically resolve and add this plugin's plugin.yml \"depend\" entries that aren't already declared.",
    ).flag(default = false)

    override fun run() = serverCommandBody {
        val (name, identifier) = when (targetAndIdentifier.size) {
            1 -> null to targetAndIdentifier.single()
            2 -> targetAndIdentifier[0] to targetAndIdentifier[1]
            else -> throw me.devsnox.jarlet.service.JarletServiceException.InvalidInput(
                "Use: jarlet plugin add [<name>] <identifier>",
            )
        }
        val result = PluginService.add(name, identifier, pin, channel, sourceOverride, trust, resolveDependencies)
        Log.info("""Declared "${result.id}" (${result.source}) in ${result.tomlFile}""")
    }
}
