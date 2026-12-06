package me.devsnox.jarlet

import java.io.PrintStream

/**
 * Hand-rolled process-global logger: no SLF4J/Logback/kotlin-logging,
 * since a CLI that needs a handful of print functions and a debug flag
 * doesn't warrant the GraalVM native-image reflection friction those
 * bring.
 *
 * Plain top-level `object`, no `CliktCommand` dependency -- reachable from
 * anywhere, including non-command singletons like `SharedHttp` and the
 * adapters, which have no `Context` to pull an option from.
 *
 * [debugEnabled] is process-global mutable state, harmless for a
 * single-invocation CLI (never runs two "sessions" in one JVM) but worth
 * flagging so a future contributor doesn't reach for it inside, say, a
 * long-lived daemon mode without reconsidering.
 *
 * [out]/[err] are swappable sinks, defaulting to the real
 * `System.out`/`System.err`. They exist purely so tests can redirect this
 * object's output: Clikt's own `CliktCommand.test()` extension captures
 * output *only* when it is written through the Mordant `Terminal`/
 * `TerminalRecorder` it installs into the command's `Context` for the
 * duration of the call (verified against clikt-jvm 5.1.0's and
 * mordant-jvm 3.0.2's sources) -- plain `println`/`System.err.println`
 * calls are invisible to it. Since `Log` intentionally has no `Context` to
 * pull a `Terminal` from, it cannot route through that mechanism, so
 * `CommandTestSupport` instead points [out]/[err] at buffers it can read
 * back out and merge into the test result. Production behavior is
 * unchanged: nobody reassigns these outside tests, so real runs keep
 * writing to the real streams.
 */
object Log {
    private const val RESET = "\u001B[0m"
    private const val YELLOW = "\u001B[33m"
    private const val RED = "\u001B[31m"

    private val colorsEnabled: Boolean
        get() = System.console() != null && System.getenv("NO_COLOR") == null

    var debugEnabled: Boolean = false
        private set

    var out: PrintStream = System.out
    var err: PrintStream = System.err

    private var startupSummary: StartupSummary? = null

    fun enableDebug() {
        debugEnabled = true
    }

    /** Gated by `--debug` (see [Jarlet]); off by default. Written to stderr, same stream [warn]/[error] use for diagnostic-shaped output. */
    fun debug(message: String) {
        if (debugEnabled) err.println("[debug] $message")
    }

    /** Always-shown, normal successful-path output (declaration confirmations, install summaries, etc). Written to stdout. */
    fun info(message: String) {
        val summary = startupSummary
        if (summary != null) {
            when {
                message.startsWith("Downloading ") -> {
                    summary.downloads++
                    return
                }
                message.startsWith("Installed ") -> {
                    summary.installed++
                    return
                }
                message.contains(" is already up to date") -> {
                    summary.current++
                    return
                }
                message.startsWith("Failed to update ") -> {
                    summary.failures += message
                    summary.packageIssues += quotedName(message)
                    return
                }
            }
        }
        out.println(message)
    }

    fun beginStartupSummary() {
        startupSummary = StartupSummary()
    }

    fun endStartupSummary() {
        val summary = startupSummary ?: return
        startupSummary = null
        val unavailable = summary.packageIssues.distinct()
        val total = summary.installed + summary.current + unavailable.size
        if (total > 0) {
            info("Packages: $total checked, ${summary.installed} installed, ${summary.current} current" +
                if (unavailable.isEmpty()) "" else ", ${unavailable.size} unavailable")
        }
        if (unavailable.isNotEmpty()) {
            warn("Unavailable: ${unavailable.joinToString(", ")}. Run `jarlet plugin update <name>` to retry")
            summary.failures.forEach { failure -> debug("startup package failure: $failure") }
            summary.skippedFailures.forEach { failure -> debug("startup suppressed package failure: $failure") }
        }
        if (summary.configPreserved > 0) {
            info("Configuration: ${summary.configPreserved} administrator change(s) preserved")
        }
    }

    fun warn(message: String) {
        val summary = startupSummary
        if (summary != null) {
            when {
                message.startsWith("Skipping \"") && message.contains("previous ") -> {
                    summary.packageIssues += quotedName(message)
                    summary.skippedFailures += message
                    return
                }
                message.startsWith("Package \"") && message.contains("not available in local cache") -> {
                    summary.packageIssues += quotedName(message)
                    return
                }
                message.startsWith("Managed values ") -> {
                    summary.configPreserved++
                    return
                }
            }
        }
        err.println(style("Warning: $message", YELLOW))
    }
    fun error(message: String) = err.println(style("Error: $message", RED))

    private fun style(message: String, color: String): String =
        if (colorsEnabled) "$color$message$RESET" else message

    private fun quotedName(message: String): String =
        Regex("\\\"([^\\\"]+)\\\"").find(message)?.groupValues?.get(1) ?: "unknown"

    private class StartupSummary {
        var downloads: Int = 0
        var installed: Int = 0
        var current: Int = 0
        val failures: MutableList<String> = mutableListOf()
        val skippedFailures: MutableList<String> = mutableListOf()
        val packageIssues: MutableList<String> = mutableListOf()
        var configPreserved: Int = 0
    }
}
