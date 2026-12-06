> [!WARNING]
> Jarlet is an early alpha. Commands and configuration may change. Back up important servers before testing.
[![Build native release](https://github.com/DevSnox/Jarlet/actions/workflows/build-native.yml/badge.svg)](https://github.com/DevSnox/Jarlet/actions/workflows/build-native.yml)

# Jarlet

Jarlet is a lightweight package manager for Minecraft servers. Describe a server once in a `jarlet.toml` template — software, version, plugins, update policy — and Jarlet builds it, keeps it in sync, and runs it.

## Agent/template quick guide

When working in a template directory, inspect `jarlet.toml` and its declared
components first. Use components for reusable packages, configuration
overrides, authored files/datapacks, and optional reload commands:

- `jarlet component list` — show components and status.
- `jarlet component update <name>` — reconcile one enabled component.
- `jarlet component update <name> --dry-run` — validate and preview changes.
- `jarlet component update <name> --dry-run --diagnose` — show detailed diagnostics.
- `[config."..."]` — manage selected values while preserving unrelated settings.
- `[[files]]` — copy a complete file or directory tree.
- `${credential:name.field}` — reference instance-local secrets.
- `[[reload]]` — run a declared plugin command through configured local RCON.

Prefer overrides for small changes and authored files for complete files or
directory trees. Never place passwords directly in templates or components.

No more manually re-downloading jars after every plugin update, or hunting down the right build for a Minecraft server version.

## Quick start

Install Jarlet (Linux, MacOS):

No stable release exists yet, so the alpha channel is set explicitly:

```bash
curl -fsSL https://raw.githubusercontent.com/DevSnox/Jarlet/main/install.sh | JARLET_CHANNEL=alpha bash
```

This downloads a verified release binary, sets it up under an isolated `jarlet` service user, and installs a `jarlet` launcher on your `PATH`. It's a one-time setup; the script asks for `sudo` itself where needed, so don't prefix it with `sudo`.

Create and start a server:

```bash
jarlet setup myserver
jarlet start myserver --accept-eula
```

`setup` materializes a complete server directory from the bundled default template (see below), including declared plugins and configuration; `start` launches it, auto-running `setup` first if the server doesn't exist yet.

Startup layout is controlled by the bundled `jarlet-sys.conf` setting `USE_VANILLA_LAYOUT=false` by default. Jarlet mode keeps downloaded binaries and Jarlet metadata under `.jarlet/`, runs Minecraft from `.jarlet/runtime/`, and exposes `config/`, `plugins/`, `worlds/`, `data/`, and `logs/` at the instance root. Set `USE_VANILLA_LAYOUT=yes` to use the conventional flat Minecraft layout instead.

In Jarlet mode, `~/.jarlet/cache/plugins/<source>/<id>/` stores shared downloaded plugin packages and each instance's `.jarlet/packages/plugins/` stores only its active Jarlet-managed plugin JARs. The instance `plugins/` directory is reserved for plugin configuration and data; plugin JARs there are rejected.

If a provider redirects to a Cloudflare browser challenge, Jarlet reports that automated download is blocked and requires an alternative source or manual installation.

## Sources

| Kind | Supported                                    |
| --- |----------------------------------------------|
| Server software | Paper                                        |
| Plugins | Hangar, Spiget (SpigotMC), GitHub (Releases) |

Want another source? Open an issue.

## Commands

```
jarlet setup <name|environment/name> [template-file]
                                            Create a new server instance from a template
jarlet start [name] [--accept-eula] [--foreground]
                                            Start a server; omitted name uses the current directory
jarlet stop [name]                          Stop a running server; omitted name uses the current directory
jarlet install <package-version> [target] [package]
                                            Download and verify a server-software package directly

jarlet plugin add [name] <identifier> [--pin <version> | --channel <name>] [--source <hangar|spiget|github|modrinth>]
                                            Declare and fetch a new plugin
jarlet plugin remove [name] <identifier>  Undeclare a plugin and delete its installed jar
jarlet plugin update [name] <identifier|*> Update by readable plugin name, or all with *
                                            Explicitly retries previously suppressed downloads
jarlet plugin list [name]                 List declared plugins; omitted name uses the current directory
jarlet plugin status                      Check plugin source configuration and connectivity
jarlet plugin track [name] <identifier> [--pin <version> | --channel <name> | --track minor|patch]
                                            Change a declared plugin's update policy
jarlet component list [name]                List declared components
jarlet component update [name] <component>  Reconcile one component and its reloads
                                            Add --dry-run to preview; --diagnose for details

jarlet track [name] [--pin <version> | --channel <name> | --track minor|patch]
                                            Change a server's update policy
jarlet lsp                                  Run the lightweight stdio language server
jarlet copy <source> <target> <selector>...  Copy selected packages or worlds
jarlet copy-environment <source> <target> <selector>...
                                            Copy matching instances between environments
jarlet env create <name>                    Create an environment namespace
jarlet env remove <name>                    Remove an empty environment namespace
jarlet env use <name>                       Select the active environment
jarlet env list                             List environment namespaces
jarlet env current                          Show the active environment
```

Run any command with `--help` for its full option list.

Plugin commands resolve component declarations too. Removing a component-owned plugin edits its component manifest and removes the installed JAR only when no other active declaration still uses it.

## Configuration

Each server instance has its own `jarlet.toml`, generated from a template on `setup`. Names may be plain (`survival`) or namespaced (`prod/survival`); namespaced instances are stored under `JARLET_SERVERS_DIR/<environment>/<name>`. An optional `environments.toml` at the root can describe environment names without owning instance configuration. The bundled default template looks like this:

```toml
[template]
name = "my-server"
description = "My Paper server"

[server.package]
name = "paper"
version = "26.2"

[server.policy]
channel = "Release"
track = "channel"

[server.runtime]
memory = "2G"
port = 25565
online_mode = true

[[plugins]]
id = "WorldEdit"
source = "hangar"

[plugins.policy]
channel = "Release"
track = "channel"
```

`policy` controls how updates are picked: `track = "channel"` follows a named release channel (`channel = "..."`), `track = "minor"`/`"patch"` stays within a semver bound, and `pin = "<exact version>"` locks to one version. `[server.policy]` and each plugin's `[plugins.policy]` work the same way.

Configuration overrides can declare only the values Jarlet should manage:

```toml
[config."config/server.properties"]
motd = "Lemon SkyBlock"
max-players = 50

[config."plugins/Essentials/config.yml"]
starting-balance = 100
```

Jarlet uses an existing instance file first, then an explicit template file, then a conventional configuration bundled in the plugin JAR. If no source exists, it skips the override with a warning. It preserves unrelated values, records hashes and original managed values under `.jarlet/state/`, and avoids rewriting unchanged files.

Local components are declared by folder in the template. Components are enabled by default, can depend on other components, and are resolved on every start:

```toml
[components]
economy = "./components/economy"
christmas = { path = "./components/christmas", enabled = false }
```

Each component folder contains a `component.toml`; `config` declarations and plugin declarations are resolved relative to the component folder. Component `priority` defaults to `0`; higher-priority configuration values win, while equal-priority conflicts fail.

Templates and components may also provide complete authored files:

```toml
[[files]]
source = "config/server.properties"
target = "config/server.properties"
```

The source is relative to the declaring manifest; the target is relative to
the instance. Authored files replace their targets during setup/start
reconciliation. Conflicting declarations for one target are rejected. Use a
`config` override when only selected values should be managed.

Directory sources are supported, which makes datapacks convenient:

```toml
[[files]]
source = "datapacks/christmas/"
target = "world/datapacks/christmas/"
```

The complete directory tree is expanded into owned files, so it can be
restored when the declaration is removed.

Configuration values may reference a per-instance credential without storing
the secret in the template:

```toml
[config."config/server.properties"]
enable-rcon = true
rcon.password = "${credential:rcon.local.password}"
```

Create `.jarlet/state/credentials.toml` inside the instance:

```toml
[rcon.local]
password = "replace-me"

[sql.economy]
username = "jarlet"
password = "replace-me"
```

Credential selectors resolve when configuration is applied. The credential
file is instance-local Jarlet state, is not copied with templates/components,
and must be readable only by the server administrator (`chmod 600
.jarlet/state/credentials.toml`).

Components may request a plugin-specific reload command after the server has
started. The command runs on every real `jarlet component update`, even when
the component content is already unchanged; dry runs never execute it:

```toml
[[reload]]
plugin = "LuckPerms"
command = "lp reload"
```

Jarlet executes these commands through RCON using the managed
`server.properties` (`enable-rcon`, `rcon.port`, and `rcon.password`). RCON
must be enabled explicitly; if it is unavailable, Jarlet warns and continues
startup. Commands are never inferred or executed from downloaded plugins.

Paper and Velocity packages are downloaded through the shared PaperMC
repository adapter. Paper versions refer to Minecraft versions, while
Velocity versions refer to the Velocity release itself:

```toml
[server.package]
name = "velocity"
version = "4.1.0-SNAPSHOT"
```

Manage environment namespaces with `jarlet env`. The active environment is
stored in the root-level `environments.toml`; removing an environment never
deletes instance files and is refused while configured instances remain:

```bash
jarlet env create prod
jarlet env use prod
jarlet env current
jarlet env list
jarlet env remove prod
```

Pass your own template file to start from something other than the default:

```bash
jarlet setup my-server ./jarlet.toml
jarlet start my-server --accept-eula --foreground
```

Change a policy after the fact with `jarlet track`/`jarlet plugin track` instead of hand-editing `jarlet.toml`, e.g. `jarlet plugin track myserver WorldEdit --track minor`.

The service layer also supports selective local state transfers between
instances using selectors such as `data.world.*`, `package.plugin.*`, and
`package.server`. Plugin transfers reconcile through Jarlet's package resolver
rather than copying JARs or state files directly. Optional root-level `environments.toml` and `topology.toml` files
describe environment metadata and desired proxy backends; runtime proxy
registration is reconciled through the configured proxy provider.

A topology definition can use global namespaced backend names or
environment-local names:

```toml
[topology]
proxy = "prod/proxy"
scope = "environment"

[[topology.backends]]
instance = "prod/survival"
address = "127.0.0.1:25566"
```

Resource selectors map to package declarations or existing Minecraft world
directories. `data.world.<name>` replaces a positively validated world
directory. No Jarlet-specific data or package directories are created.

For example:

```bash
jarlet copy prod/survival test/survival package.plugin.LuckPerms data.world.world
jarlet copy prod/survival test/survival package.server --resolved-pin
jarlet copy-environment prod test package.plugin.* data.world.*
```

## Current capabilities

- Declarative Paper and Velocity server templates
- Server package installation and version policies
- Plugin installation, updates, pins, and removals
- Suppression of repeated failed package downloads during startup
- Hangar, Spiget, GitHub, and Modrinth plugin sources
- Local components with dependencies, priorities, and enable/disable state
- Selective configuration overrides with managed-value tracking
- Complete authored files and directories, including datapacks
- Initialize-once authored content with safe ownership restoration
- Instance-local credential references for secrets
- Declared plugin reload commands through local RCON
- Compact normal output; use `--debug` for cache hits and optional dependency notes
- Startup uses cached verified packages and downloads only missing artifacts
- Manual Spiget JAR intake: drop matching JARs in `~/jarlet/import/plugins/`; normal startup/component updates accept them, while `jarlet plugin update` retries remotely
- Component dry runs, diagnostics, and template-aware errors
- Foreground and background server lifecycle management
- Standard or Jarlet-managed instance filesystem layouts
- LSP diagnostics and completion for templates and components
- Selective package and world transfers with world replacement safeguards
- Optional environment namespaces and topology metadata
- Checksum, size, truncation, and archive validation where supported

Explore every command:

```bash
jarlet --help
jarlet plugin --help
```

For editor integration, configure the language server command as `jarlet lsp`.
Tombi remains responsible for standard TOML syntax and formatting; Jarlet adds
component-aware template diagnostics, complete component-declaration completion inside
`[components]`, and configuration-file completion in both templates and
components. Inside a `[config."..."]` table it also suggests the existing
configuration keys and their current values; config-file suggestions appear
only while entering a `[config."..."]` header. Nested tables such as
`[config."plugins/Essentials/config.yml".sethome-multiple]` are supported too.
Manifest sections and fields, including `[[plugins]]`, are completed in both
templates and components. Inline package policies also complete `pin`,
`track`, and common `track`/`channel` values.
For YAML configuration keys, preserved comments are shown as completion
documentation when available.

---

## Optional environment variables

Jarlet installs and starts a server with no configuration required. Set these (in `/etc/jarlet/jarlet.env`, pre-populated with commented examples after install, or exported in your shell) to unlock extra behavior — note the default template declares Hangar plugins, so `JARLET_HANGAR_API_KEY` is needed the first time you actually fetch one:

- `JARLET_GITHUB_TOKEN` — raises GitHub's API rate limit for GitHub-sourced plugins.
- `JARLET_HANGAR_API_KEY` — required to fetch Hangar-sourced plugins (Hangar requires auth even for reads).
- `JARLET_HOME` — overrides where Jarlet keeps its own state (default: `~/.jarlet`).
- `JARLET_SERVERS_DIR` — overrides where server instances are created (must be an absolute path).
- `JARLET_CHANNEL` (installer only) — pick a release channel: `alpha`, `beta`, `rc`, or `release` (default).
- `JARLET_TAG` (installer only) — pin installation to an exact release tag instead of a channel.

## Versioning

Jarlet follows semantic versioning through `alpha`, `beta`, `rc`, and `stable`. See the [versioning guide](versioning-guide.md).
