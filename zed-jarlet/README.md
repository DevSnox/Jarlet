# Jarlet Zed extension

This local development extension registers Jarlet's LSP for TOML files and
starts `jarlet lsp` from the user's `PATH`.

## Install locally

1. Build or install Jarlet so this works:

   ```bash
   which jarlet
   ```

2. In Zed, open the Command Palette.
3. Run `zed: install dev extension`.
4. Select this `zed-jarlet` directory.
5. Open a Jarlet `jarlet.toml`.

If Zed cannot find Jarlet, start Zed from a shell where `jarlet` is on
`PATH`, or install the binary into a standard executable directory.
