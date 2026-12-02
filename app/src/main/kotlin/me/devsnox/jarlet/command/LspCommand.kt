package me.devsnox.jarlet.command

import com.github.ajalt.clikt.core.Context
import me.devsnox.jarlet.command.lib.JarletCommand
import me.devsnox.jarlet.lsp.JarletLanguageServer

/** `jarlet lsp`: runs the lightweight stdio language server. */
class LspCommand : JarletCommand(name = "lsp") {
    override fun help(context: Context) = "Run the Jarlet language server over stdio."

    override fun run() {
        JarletLanguageServer().run()
    }
}
