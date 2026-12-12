use crate::config::SavedCommand;
use std::process::Command;

pub fn execute_command(cmd: &SavedCommand) -> Result<String, String> {
    #[cfg(target_os = "windows")]
    let mut process = {
        let mut c = Command::new("cmd");
        c.args(["/C", &cmd.command]);
        c
    };

    #[cfg(not(target_os = "windows"))]
    let mut process = {
        let mut c = Command::new("sh");
        c.args(["-c", &cmd.command]);
        c
    };

    process
        .spawn()
        .map(|_| format!("Executed '{}'", cmd.name))
        .map_err(|e| format!("Failed to run '{}': {}", cmd.name, e))
}

pub fn open_folder_in_explorer(path: &std::path::Path) -> Result<(), String> {
    let _ = std::fs::create_dir_all(path);
    #[cfg(target_os = "windows")]
    {
        Command::new("explorer")
            .arg(path)
            .spawn()
            .map_err(|e| e.to_string())?;
    }
    #[cfg(not(target_os = "windows"))]
    {
        Command::new("xdg-open")
            .arg(path)
            .spawn()
            .map_err(|e| e.to_string())?;
    }
    Ok(())
}
