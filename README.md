> Jarlet is early alpha software. Back up important servers before testing.

# Jarlet

Jarlet builds and runs Minecraft servers from a `jarlet.toml` template. It manages server software, plugins, configuration, authored files, components, and worlds.

## Install

```bash
curl -fsSL https://raw.githubusercontent.com/DevSnox/Jarlet/main/install.sh \
  | JARLET_CHANNEL=alpha bash
```

## Quick start

```bash
jarlet setup myserver
jarlet start myserver --accept-eula
```

With a custom template:

```bash
jarlet setup myserver ./jarlet.toml
jarlet start myserver
```

Inside an instance directory, omit the name:

```bash
jarlet start
jarlet plugin list
```

## Supported sources

- Server software: Paper and Velocity through PaperMC.
- Plugins: Hangar, Spiget/SpigotMC, GitHub Releases, and Modrinth.

Cloudflare challenges, premium downloads, and HTML pages cannot be downloaded automatically. Use another source or manual intake.

## Main commands

```text
jarlet setup <name> [template]              Create an instance
jarlet start [name] [--accept-eula]        Start an instance
jarlet stop [name]                         Stop an instance

jarlet plugin add [name] <id> [options]     Add a plugin
jarlet plugin list [name]                  List plugins and state
jarlet plugin update [name] <id|*>          Retry or update plugins
jarlet plugin remove [name] <id>            Remove a plugin
jarlet plugin status                       Check source connectivity
jarlet plugin track [name] <id> [options]  Change a plugin policy

jarlet component list [name]               List components
jarlet component update [name] <component> Apply a component
  --dry-run --diagnose                     Preview and explain changes

jarlet track [name] [options]              Change server policy
jarlet lsp                                 Start the editor language server
```

Run `jarlet <command> --help` for details. Optional environment and transfer commands are available through `jarlet env` and `jarlet copy`.

## Basic template

```toml
[template]
name = "my-server"

[server.package]
name = "paper"
version = "26.3"

[server.policy]
track = "channel"
channel = "Release"

[server.runtime]
memory = "2G"
port = 25565
online_mode = true

[[plugins]]
id = "WorldEdit"
source = "hangar"
policy = { track = "channel", channel = "Release" }
```

Policies can follow a release channel, track `minor` or `patch` updates, or pin an exact version:

```toml
policy = { pin = "5.4.0" }
```

## Components

Components are reusable local folders. They may contain plugins, configuration, complete files, datapacks, dependencies, priorities, and reload commands.

```toml
[components]
economy = "./components/economy"
christmas = { path = "./components/christmas", enabled = false }
```

Each folder contains `component.toml`. Component paths are relative to the template; files declared by a component are relative to that component. Components are resolved in dependency order. Equal-priority conflicts fail.

```bash
jarlet component list
jarlet component update christmas
jarlet component update christmas --dry-run --diagnose
```

## Configuration

Manage only the values you declare:

```toml
[config."config/server.properties"]
motd = "Lemon SkyBlock"
max-players = 50

[config."plugins/Essentials/config.yml"]
starting-balance = 100
```

Source order is: existing instance file, explicit template file, plugin-bundled configuration, then a new file containing declared values. Jarlet preserves unrelated values and tracks hashes and original values under `.jarlet/state/`. Missing sources produce a warning. Serializing a file may change comments or formatting.

## Complete files and datapacks

Use `[[files]]` when the component owns the complete file or directory:

```toml
[[files]]
source = "datapacks/christmas/"
target = "world/datapacks/christmas/"
```

Sources are relative to the declaring manifest; targets are relative to the instance. Jarlet tracks ownership, restores original content when safe, and preserves administrator changes.

## Credentials and reloads

Keep secrets outside templates:

```toml
[config."config/server.properties"]
enable-rcon = true
rcon.password = "${credential:rcon.local.password}"
```

Store the value in `.jarlet/state/credentials.toml` and protect it with `chmod 600`.

Components can declare plugin reload commands:

```toml
[[reload]]
plugin = "LuckPerms"
command = "lp reload"
```

Jarlet sends these commands through local RCON during a real component update. It never guesses reload commands. Dry runs do not execute them.

## Layout and package cache

Jarlet-managed instances keep internal files under `.jarlet/` and expose `config/`, `plugins/`, `worlds/`, `data/`, and `logs/` at the instance root.

Downloaded plugins are shared in:

```text
~/.jarlet/cache/plugins/<source>/<id>/
```

Each instance receives only its active plugin packages. Plugin JARs placed directly in the instance `plugins/` directory are rejected.

Startup uses verified cached packages and downloads only missing packages. Use `--debug` for adapter and failure details. For a blocked Spiget download, place a matching JAR in:

```text
~/.jarlet/import/plugins/
```

Jarlet reads the JAR’s `plugin.yml` name and matches it to the declared Spiget resource. Normal startup and component updates accept the imported JAR; `jarlet plugin update` explicitly retries the remote source.

## Optional settings

Set these in `/etc/jarlet/jarlet.env` or export them in your shell:

- `JARLET_HANGAR_API_KEY` — required for Hangar downloads.
- `JARLET_GITHUB_TOKEN` — raises the GitHub API rate limit.
- `JARLET_HOME` — changes the global Jarlet directory; default `~/.jarlet`.
- `JARLET_SERVERS_DIR` — changes the instance directory.

The default Jarlet layout is enabled by `USE_VANILLA_LAYOUT=false` in `jarlet-sys.conf`. Set it to `yes` only when a conventional flat Minecraft layout is required.

## Transfers

Transfers are semantic, not whole-directory copies:

```bash
jarlet copy prod/survival test/survival package.plugin.* data.world.*
jarlet copy prod/survival test/survival package.server --resolved-pin
```

Packages are reconciled through Jarlet. Worlds use stopped snapshot/replace behavior. JARs, state files, and unknown instance data are not copied blindly.

For the complete command list:

```bash
jarlet --help
jarlet plugin --help
```
