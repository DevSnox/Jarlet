use zed_extension_api::{self as zed, Command, Extension, LanguageServerId, Worktree};

struct JarletExtension;

impl Extension for JarletExtension {
    fn new() -> Self {
        Self
    }

    fn language_server_command(
        &mut self,
        _language_server_id: &LanguageServerId,
        worktree: &Worktree,
    ) -> Result<Command, String> {
        let command = worktree
            .which("jarlet")
            .ok_or_else(|| "Jarlet was not found on PATH".to_string())?;

        Ok(Command {
            command,
            args: vec!["lsp".to_string()],
            env: Vec::new(),
        })
    }
}

zed::register_extension!(JarletExtension);
