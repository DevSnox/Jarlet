<!-- jarlet-template-guide-version: 1 -->
# Jarlet template guide

This directory is a Jarlet server template or instance.

## Feature list

- Declare server software and version in `jarlet.toml`.
- Declare plugins with source and version policy.
- Compose reusable local components from `component.toml`.
- Apply selected configuration values with `[config."..."]`.
- Copy complete files or directories, including datapacks, with `[[files]]`.
- Use `${credential:name.field}` selectors for per-instance secrets.
- Update a component with `jarlet component update <name>`.
- Inspect components with `jarlet component list`.
- Preview changes with `jarlet component update <name> --dry-run`.
- Add `--diagnose` to a dry run for detailed selector/type diagnostics.
- Declare optional plugin reload commands with `[[reload]]` and local RCON.

Prefer configuration overrides for small changes and authored files for complete
files or directory trees. Do not put passwords directly in templates or
components.
