package me.devsnox.jarlet.config

import java.nio.file.Path
import java.nio.file.Paths

/** Resolves Jarlet's home directory: `$JARLET_HOME` if set, else `~/jarlet`. Shared by every store that persists global (non-per-server) state. */
object JarletHome {
    internal const val HOME_PROPERTY = "jarlet.home"

    fun resolve(): Path {
        val home = System.getProperty(HOME_PROPERTY)?.takeIf { it.isNotEmpty() }
            ?: System.getenv("JARLET_HOME")?.takeIf { it.isNotEmpty() }
            ?: Paths.get(System.getProperty("user.home"), "jarlet").toString()
        return Paths.get(home)
    }
}
