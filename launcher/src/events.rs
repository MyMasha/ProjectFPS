//! Événements applicatifs (`AppEvent`) et protocole IPC typé & validé (`IpcCommand`)
//! partagés entre la bibliothèque `MashClient` et l'exécutable desktop (`main.rs`).

use crate::auth::DeviceCodeChallenge;
use crate::config::{CustomProfile, InstanceFlavor, LaunchMode, MicrosoftAccount, QuickServerEntry};
use crate::diagnostics::{CrashReportInfo, LaunchProgressInfo};
use crate::updater::{InstallOutcome, UpdateCheckOutcome};
use serde::Deserialize;
use std::collections::BTreeMap;

/// Taille maximale autorisée pour une charge utile JSON envoyée via IPC depuis WebView2 (2 Mio).
pub const MAX_IPC_PAYLOAD_BYTES: usize = 2 * 1024 * 1024;

/// Nombre maximal d'entrées HUD dans une commande `save_hud_layout` / `reset_hud_layout`.
pub const MAX_HUD_LAYOUT_ENTRIES: usize = 128;

/// Taille maximale des identifiants courts (id profil, mod_id, setting_key, uuid, langue, repo).
pub const MAX_IPC_ID_LEN: usize = 128;

/// Taille maximale des chemins et champs texte généraux transmis par IPC.
pub const MAX_IPC_PATH_LEN: usize = 4096;

/// Taille maximale d'un texte copié dans le presse-papiers via `copy_code` (ex: rapport de crash).
pub const MAX_IPC_CLIPBOARD_LEN: usize = 256 * 1024;

/// Événements internes échangés sur la boucle d'événements `tao` entre les workers et l'UI.
#[derive(Debug)]
pub enum AppEvent {
    IpcRaw(String),
    DeviceCodeStarted {
        flow_id: u64,
        result: Result<DeviceCodeChallenge, String>,
    },
    AuthCompleted {
        flow_id: Option<u64>,
        result: Result<MicrosoftAccount, String>,
    },
    UpdateChecked {
        manual: bool,
        result: Result<UpdateCheckOutcome, String>,
    },
    UpdateProgress {
        percent: u8,
        message: String,
    },
    UpdateInstalled(Result<InstallOutcome, String>),
    TemurinInstalled(Result<(String, String), String>),
    ModsImported(Result<usize, String>),
    ProfileImported(Result<CustomProfile, String>),
    PreLaunchModSynced,
    LaunchProgress(LaunchProgressInfo),
    GameRunning(bool),
    GameCrashed(CrashReportInfo),
    GameHangDetected(CrashReportInfo),
    LauncherHangRecovered(CrashReportInfo),
    MinecraftMenuReady,
    RevealMinecraftNow(u64),
    CurtainSafetyTimeout(u64),
    LaunchAborted(String),
    UiTick,
    TrayRestore,
    TrayQuit,
    LogLine(String),
    Toast {
        message: String,
        is_error: bool,
    },
    MusicStateChanged(crate::music::MusicStateSnapshot),
}

/// Catégorie fonctionnelle d'une commande IPC (utile pour le routage, l'audit et la télémétrie).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum IpcCategory {
    Window,
    Profile,
    ModuleHud,
    Mods,
    Diagnostics,
    RuntimeSettings,
    Servers,
    Auth,
    Updater,
    Launch,
    Music,
}

/// Protocole IPC typé WebView2 -> Rust (`{ "cmd": "...", ... }`).
#[derive(Debug, Deserialize)]
#[serde(tag = "cmd", rename_all = "snake_case")]
pub enum IpcCommand {
    UiReady,
    DragWindow,
    Minimize,
    MinimizeToTray,
    ToggleMaximize,
    Close,
    SetInstanceFlavor {
        flavor: InstanceFlavor,
    },
    SetProfile {
        profile: String,
    },
    SaveCustomProfile {
        name: String,
    },
    ApplyCustomProfile {
        id: String,
    },
    DeleteCustomProfile {
        id: String,
    },
    ExportProfileJson {
        #[serde(default)]
        id: Option<String>,
    },
    ImportProfileJson,
    SetSetting {
        key: String,
        value: serde_json::Value,
    },
    SaveModuleEntry {
        mod_id: String,
        entry: serde_json::Value,
        #[serde(default)]
        setting_key: Option<String>,
    },
    ResetModuleEntry {
        mod_id: String,
        default_entry: serde_json::Value,
        #[serde(default)]
        setting_key: Option<String>,
    },
    SaveHudLayout {
        positions: BTreeMap<String, [f32; 2]>,
    },
    ResetHudLayout {
        defaults: BTreeMap<String, [f32; 2]>,
    },
    RefreshModsList,
    ImportModsDialog,
    ToggleThirdPartyMod {
        file_name: String,
    },
    DeleteThirdPartyMod {
        file_name: String,
    },
    OpenCrashReport {
        path: String,
    },
    ForceKillGame,
    RequestHangDiagnostic,
    SetRam {
        ram_mb: u32,
    },
    SetOfflineName {
        name: String,
    },
    SetJavaPath {
        path: String,
    },
    InstallTemurinJava8,
    SetGameDir {
        path: String,
    },
    SetLaunchMode {
        mode: LaunchMode,
    },
    ToggleQuickHypixel,
    SelectQuickServer {
        #[serde(default)]
        server: Option<QuickServerEntry>,
    },
    QuickConnectServer {
        id: String,
        name: String,
        address: String,
    },
    AddCustomServer {
        name: String,
        address: String,
    },
    RemoveCustomServer {
        id: String,
    },
    StartMsLogin,
    CancelMsLogin,
    OpenMsLink,
    CopyCode {
        code: String,
    },
    RefreshMs,
    SwitchMsAccount {
        uuid: String,
    },
    RemoveMsAccount {
        uuid: String,
    },
    LogoutMs,
    OpenModsFolder,
    CheckUpdates {
        #[serde(default)]
        manual: bool,
    },
    InstallUpdate,
    RestartLauncher,
    SetAutoUpdate {
        enabled: bool,
    },
    SetGithubRepo {
        repo: String,
    },
    SetLanguage {
        language: String,
    },
    SetTheme {
        theme: String,
    },
    SetDisplayMode {
        mode: String,
    },
    SetBorderlessDwmSafe {
        enabled: bool,
    },
    LaunchGame,
    PlungeDarknessReached,
    AbortLaunchCurtain,
    MusicToggle {
        enabled: bool,
    },
    MusicControl {
        action: String,
    },
    MusicRefresh,
}

fn validate_no_nul_bounded(s: &str, max_len: usize, field: &str) -> Result<(), String> {
    if s.len() > max_len {
        return Err(format!("Champ IPC '{field}' trop long (max {max_len} octets)."));
    }
    if s.contains('\0') {
        return Err(format!("Champ IPC '{field}' contient un octet NUL interdit."));
    }
    Ok(())
}

fn validate_identifier(s: &str, field: &str, allow_empty: bool) -> Result<(), String> {
    validate_no_nul_bounded(s, MAX_IPC_ID_LEN, field)?;
    let trimmed = s.trim();
    if !allow_empty && trimmed.is_empty() {
        return Err(format!("Champ IPC '{field}' requis."));
    }
    if trimmed.chars().any(char::is_control) {
        return Err(format!(
            "Champ IPC '{field}' contient des caractères de contrôle interdits."
        ));
    }
    Ok(())
}

fn validate_mod_filename(file_name: &str) -> Result<(), String> {
    validate_no_nul_bounded(file_name, 255, "file_name")?;
    let trimmed = file_name.trim();
    if trimmed.is_empty()
        || trimmed == "."
        || trimmed == ".."
        || trimmed.contains('/')
        || trimmed.contains('\\')
        || trimmed.contains("..")
        || trimmed.chars().any(char::is_control)
    {
        return Err("Nom de fichier mod invalide ou traversée de chemin refusée.".to_owned());
    }
    Ok(())
}

fn validate_hud_positions(map: &BTreeMap<String, [f32; 2]>, field: &str) -> Result<(), String> {
    if map.len() > MAX_HUD_LAYOUT_ENTRIES {
        return Err(format!(
            "Champ IPC '{field}' dépasse la limite de {MAX_HUD_LAYOUT_ENTRIES} modules HUD."
        ));
    }
    for key in map.keys() {
        validate_identifier(key, field, false)?;
    }
    Ok(())
}

impl IpcCommand {
    /// Nom canonique `snake_case` de la commande (pour le watchdog et les journaux).
    pub fn name(&self) -> &'static str {
        match self {
            Self::UiReady => "ui_ready",
            Self::DragWindow => "drag_window",
            Self::Minimize => "minimize",
            Self::MinimizeToTray => "minimize_to_tray",
            Self::ToggleMaximize => "toggle_maximize",
            Self::Close => "close",
            Self::SetInstanceFlavor { .. } => "set_instance_flavor",
            Self::SetProfile { .. } => "set_profile",
            Self::SaveCustomProfile { .. } => "save_custom_profile",
            Self::ApplyCustomProfile { .. } => "apply_custom_profile",
            Self::DeleteCustomProfile { .. } => "delete_custom_profile",
            Self::ExportProfileJson { .. } => "export_profile_json",
            Self::ImportProfileJson => "import_profile_json",
            Self::SetSetting { .. } => "set_setting",
            Self::SaveModuleEntry { .. } => "save_module_entry",
            Self::ResetModuleEntry { .. } => "reset_module_entry",
            Self::SaveHudLayout { .. } => "save_hud_layout",
            Self::ResetHudLayout { .. } => "reset_hud_layout",
            Self::RefreshModsList => "refresh_mods_list",
            Self::ImportModsDialog => "import_mods_dialog",
            Self::ToggleThirdPartyMod { .. } => "toggle_third_party_mod",
            Self::DeleteThirdPartyMod { .. } => "delete_third_party_mod",
            Self::OpenCrashReport { .. } => "open_crash_report",
            Self::ForceKillGame => "force_kill_game",
            Self::RequestHangDiagnostic => "request_hang_diagnostic",
            Self::SetRam { .. } => "set_ram",
            Self::SetOfflineName { .. } => "set_offline_name",
            Self::SetJavaPath { .. } => "set_java_path",
            Self::InstallTemurinJava8 => "install_temurin_java8",
            Self::SetGameDir { .. } => "set_game_dir",
            Self::SetLaunchMode { .. } => "set_launch_mode",
            Self::ToggleQuickHypixel => "toggle_quick_hypixel",
            Self::SelectQuickServer { .. } => "select_quick_server",
            Self::QuickConnectServer { .. } => "quick_connect_server",
            Self::AddCustomServer { .. } => "add_custom_server",
            Self::RemoveCustomServer { .. } => "remove_custom_server",
            Self::StartMsLogin => "start_ms_login",
            Self::CancelMsLogin => "cancel_ms_login",
            Self::OpenMsLink => "open_ms_link",
            Self::CopyCode { .. } => "copy_code",
            Self::RefreshMs => "refresh_ms",
            Self::SwitchMsAccount { .. } => "switch_ms_account",
            Self::RemoveMsAccount { .. } => "remove_ms_account",
            Self::LogoutMs => "logout_ms",
            Self::OpenModsFolder => "open_mods_folder",
            Self::CheckUpdates { .. } => "check_updates",
            Self::InstallUpdate => "install_update",
            Self::RestartLauncher => "restart_launcher",
            Self::SetAutoUpdate { .. } => "set_auto_update",
            Self::SetGithubRepo { .. } => "set_github_repo",
            Self::SetLanguage { .. } => "set_language",
            Self::SetTheme { .. } => "set_theme",
            Self::SetDisplayMode { .. } => "set_display_mode",
            Self::SetBorderlessDwmSafe { .. } => "set_borderless_dwm_safe",
            Self::LaunchGame => "launch_game",
            Self::PlungeDarknessReached => "plunge_darkness_reached",
            Self::AbortLaunchCurtain => "abort_launch_curtain",
            Self::MusicToggle { .. } => "music_toggle",
            Self::MusicControl { .. } => "music_control",
            Self::MusicRefresh => "music_refresh",
        }
    }

    /// Catégorie fonctionnelle de la commande IPC.
    pub fn category(&self) -> IpcCategory {
        match self {
            Self::UiReady
            | Self::DragWindow
            | Self::Minimize
            | Self::MinimizeToTray
            | Self::ToggleMaximize
            | Self::Close => IpcCategory::Window,

            Self::SetProfile { .. }
            | Self::SaveCustomProfile { .. }
            | Self::ApplyCustomProfile { .. }
            | Self::DeleteCustomProfile { .. }
            | Self::ExportProfileJson { .. }
            | Self::ImportProfileJson => IpcCategory::Profile,

            Self::SetSetting { .. }
            | Self::SaveModuleEntry { .. }
            | Self::ResetModuleEntry { .. }
            | Self::SaveHudLayout { .. }
            | Self::ResetHudLayout { .. } => IpcCategory::ModuleHud,

            Self::RefreshModsList
            | Self::ImportModsDialog
            | Self::ToggleThirdPartyMod { .. }
            | Self::DeleteThirdPartyMod { .. }
            | Self::OpenModsFolder => IpcCategory::Mods,

            Self::OpenCrashReport { .. }
            | Self::ForceKillGame
            | Self::RequestHangDiagnostic => IpcCategory::Diagnostics,

            Self::SetInstanceFlavor { .. }
            | Self::SetRam { .. }
            | Self::SetOfflineName { .. }
            | Self::SetJavaPath { .. }
            | Self::InstallTemurinJava8
            | Self::SetGameDir { .. }
            | Self::SetLaunchMode { .. }
            | Self::SetLanguage { .. }
            | Self::SetTheme { .. }
            | Self::SetDisplayMode { .. }
            | Self::SetBorderlessDwmSafe { .. } => IpcCategory::RuntimeSettings,

            Self::ToggleQuickHypixel
            | Self::SelectQuickServer { .. }
            | Self::QuickConnectServer { .. }
            | Self::AddCustomServer { .. }
            | Self::RemoveCustomServer { .. } => IpcCategory::Servers,

            Self::StartMsLogin
            | Self::CancelMsLogin
            | Self::OpenMsLink
            | Self::CopyCode { .. }
            | Self::RefreshMs
            | Self::SwitchMsAccount { .. }
            | Self::RemoveMsAccount { .. }
            | Self::LogoutMs => IpcCategory::Auth,

            Self::CheckUpdates { .. }
            | Self::InstallUpdate
            | Self::RestartLauncher
            | Self::SetAutoUpdate { .. }
            | Self::SetGithubRepo { .. } => IpcCategory::Updater,

            Self::LaunchGame | Self::PlungeDarknessReached | Self::AbortLaunchCurtain => {
                IpcCategory::Launch
            }

            Self::MusicToggle { .. } | Self::MusicControl { .. } | Self::MusicRefresh => {
                IpcCategory::Music
            }
        }
    }

    /// Valide structurellement les charges utiles avant tout dispatch métier.
    pub fn validate(&self) -> Result<(), String> {
        match self {
            Self::SetProfile { profile } => validate_identifier(profile, "profile", false),
            Self::SaveCustomProfile { name } => validate_no_nul_bounded(name, 256, "name"),
            Self::ApplyCustomProfile { id } | Self::DeleteCustomProfile { id } => {
                validate_identifier(id, "id", false)
            }
            Self::ExportProfileJson { id } => {
                if let Some(id_val) = id {
                    validate_identifier(id_val, "id", false)?;
                }
                Ok(())
            }
            Self::SetSetting { key, .. } => validate_identifier(key, "key", false),
            Self::SaveModuleEntry {
                mod_id,
                entry,
                setting_key,
            } => {
                validate_identifier(mod_id, "mod_id", false)?;
                if !entry.is_object() {
                    return Err("Le champ IPC 'entry' doit être un objet JSON.".to_owned());
                }
                if let Some(sk) = setting_key {
                    validate_identifier(sk, "setting_key", false)?;
                }
                Ok(())
            }
            Self::ResetModuleEntry {
                mod_id,
                default_entry,
                setting_key,
            } => {
                validate_identifier(mod_id, "mod_id", false)?;
                if !default_entry.is_object() {
                    return Err(
                        "Le champ IPC 'default_entry' doit être un objet JSON.".to_owned()
                    );
                }
                if let Some(sk) = setting_key {
                    validate_identifier(sk, "setting_key", false)?;
                }
                Ok(())
            }
            Self::SaveHudLayout { positions } => validate_hud_positions(positions, "positions"),
            Self::ResetHudLayout { defaults } => validate_hud_positions(defaults, "defaults"),
            Self::ToggleThirdPartyMod { file_name } | Self::DeleteThirdPartyMod { file_name } => {
                validate_mod_filename(file_name)
            }
            Self::OpenCrashReport { path }
            | Self::SetJavaPath { path }
            | Self::SetGameDir { path } => validate_no_nul_bounded(path, MAX_IPC_PATH_LEN, "path"),
            Self::SetOfflineName { name } => validate_no_nul_bounded(name, 128, "name"),
            Self::SelectQuickServer { server } => {
                if let Some(s) = server {
                    validate_identifier(&s.id, "server.id", false)?;
                    validate_no_nul_bounded(&s.name, 256, "server.name")?;
                    validate_no_nul_bounded(&s.address, 512, "server.address")?;
                }
                Ok(())
            }
            Self::QuickConnectServer { id, name, address } => {
                validate_identifier(id, "id", false)?;
                validate_no_nul_bounded(name, 256, "name")?;
                validate_no_nul_bounded(address, 512, "address")
            }
            Self::AddCustomServer { name, address } => {
                validate_no_nul_bounded(name, 256, "name")?;
                validate_no_nul_bounded(address, 512, "address")
            }
            Self::RemoveCustomServer { id } => validate_identifier(id, "id", false),
            Self::CopyCode { code } => {
                validate_no_nul_bounded(code, MAX_IPC_CLIPBOARD_LEN, "code")
            }
            Self::SwitchMsAccount { uuid } | Self::RemoveMsAccount { uuid } => {
                validate_identifier(uuid, "uuid", false)
            }
            Self::SetGithubRepo { repo } => validate_no_nul_bounded(repo, 256, "repo"),
            Self::SetLanguage { language } => validate_identifier(language, "language", true),
            Self::SetTheme { theme } => {
                validate_identifier(theme, "theme", false)?;
                if crate::config::parse_ui_theme(theme).is_none() {
                    return Err(format!(
                        "Invalid UI theme '{theme}' (allowed: {}).",
                        crate::config::VALID_UI_THEMES.join(", ")
                    ));
                }
                Ok(())
            }
            Self::SetDisplayMode { mode } => validate_identifier(mode, "mode", false),
            Self::MusicControl { action } => {
                validate_identifier(action, "action", false)?;
                if crate::music::MusicControlAction::parse(action).is_none() {
                    return Err(format!(
                        "Action musique invalide '{action}' (attendu: play_pause, next, previous, refresh_lyrics)."
                    ));
                }
                Ok(())
            }
            Self::UiReady
            | Self::DragWindow
            | Self::Minimize
            | Self::MinimizeToTray
            | Self::ToggleMaximize
            | Self::Close
            | Self::SetInstanceFlavor { .. }
            | Self::ImportProfileJson
            | Self::RefreshModsList
            | Self::ImportModsDialog
            | Self::ForceKillGame
            | Self::RequestHangDiagnostic
            | Self::SetRam { .. }
            | Self::InstallTemurinJava8
            | Self::SetLaunchMode { .. }
            | Self::ToggleQuickHypixel
            | Self::StartMsLogin
            | Self::CancelMsLogin
            | Self::OpenMsLink
            | Self::RefreshMs
            | Self::LogoutMs
            | Self::OpenModsFolder
            | Self::CheckUpdates { .. }
            | Self::InstallUpdate
            | Self::RestartLauncher
            | Self::SetAutoUpdate { .. }
            | Self::SetBorderlessDwmSafe { .. }
            | Self::LaunchGame
            | Self::PlungeDarknessReached
            | Self::AbortLaunchCurtain
            | Self::MusicToggle { .. }
            | Self::MusicRefresh => Ok(()),
        }
    }

    /// Désérialise et valide strictement une charge utile JSON brute issue de la WebView.
    pub fn parse_and_validate(raw: &str) -> Result<Self, String> {
        if raw.len() > MAX_IPC_PAYLOAD_BYTES {
            return Err(format!(
                "Charge utile IPC trop volumineuse ({} octets > {MAX_IPC_PAYLOAD_BYTES}).",
                raw.len()
            ));
        }
        let cmd: Self = serde_json::from_str(raw)
            .map_err(|e| format!("Commande IPC JSON invalide : {e}"))?;
        cmd.validate()?;
        Ok(cmd)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_ipc_parse_and_validate_accepts_valid_commands() {
        let cmd = IpcCommand::parse_and_validate(r#"{"cmd":"set_ram","ram_mb":4096}"#).unwrap();
        assert_eq!(cmd.name(), "set_ram");
        assert_eq!(cmd.category(), IpcCategory::RuntimeSettings);

        let mod_cmd = IpcCommand::parse_and_validate(
            r#"{"cmd":"save_module_entry","mod_id":"hud_fps","entry":{"enabled":true}}"#,
        )
        .unwrap();
        assert_eq!(mod_cmd.name(), "save_module_entry");
        assert_eq!(mod_cmd.category(), IpcCategory::ModuleHud);

        let copy_cmd = IpcCommand::parse_and_validate(
            r#"{"cmd":"copy_code","code":"line1\nline2\nABCD-1234"}"#,
        )
        .unwrap();
        assert_eq!(copy_cmd.category(), IpcCategory::Auth);

        let dm_cmd = IpcCommand::parse_and_validate(
            r#"{"cmd":"set_display_mode","mode":"windowed"}"#,
        )
        .unwrap();
        assert_eq!(dm_cmd.name(), "set_display_mode");
        assert_eq!(dm_cmd.category(), IpcCategory::RuntimeSettings);

        let dwm_cmd = IpcCommand::parse_and_validate(
            r#"{"cmd":"set_borderless_dwm_safe","enabled":false}"#,
        )
        .unwrap();
        assert_eq!(dwm_cmd.name(), "set_borderless_dwm_safe");
        assert_eq!(dwm_cmd.category(), IpcCategory::RuntimeSettings);

        for theme in crate::config::VALID_UI_THEMES {
            let raw = format!(r#"{{"cmd":"set_theme","theme":"{theme}"}}"#);
            let theme_cmd = IpcCommand::parse_and_validate(&raw).unwrap();
            assert_eq!(theme_cmd.name(), "set_theme");
            assert_eq!(theme_cmd.category(), IpcCategory::RuntimeSettings);
        }
        let upper_theme =
            IpcCommand::parse_and_validate(r#"{"cmd":"set_theme","theme":"OBSIDIAN_GOLD"}"#)
                .unwrap();
        assert_eq!(upper_theme.name(), "set_theme");

        let mt = IpcCommand::parse_and_validate(r#"{"cmd":"music_toggle","enabled":false}"#)
            .unwrap();
        assert_eq!(mt.name(), "music_toggle");
        assert_eq!(mt.category(), IpcCategory::Music);

        for action in ["play_pause", "next", "previous", "refresh_lyrics"] {
            let raw = format!(r#"{{"cmd":"music_control","action":"{action}"}}"#);
            let mc = IpcCommand::parse_and_validate(&raw).unwrap();
            assert_eq!(mc.name(), "music_control");
            assert_eq!(mc.category(), IpcCategory::Music);
        }

        let mr = IpcCommand::parse_and_validate(r#"{"cmd":"music_refresh"}"#).unwrap();
        assert_eq!(mr.name(), "music_refresh");
        assert_eq!(mr.category(), IpcCategory::Music);
    }

    #[test]
    fn test_ipc_parse_and_validate_rejects_malformed_and_abusive_payloads() {
        // Unknown command
        assert!(IpcCommand::parse_and_validate(r#"{"cmd":"exec_shell"}"#).is_err());

        // Invalid / empty / NUL theme
        assert!(IpcCommand::parse_and_validate(r#"{"cmd":"set_theme","theme":"rainbow"}"#).is_err());
        assert!(IpcCommand::parse_and_validate(r#"{"cmd":"set_theme","theme":""}"#).is_err());
        assert!(
            IpcCommand::parse_and_validate(r#"{"cmd":"set_theme","theme":"carbon\u0000"}"#)
                .is_err()
        );

        // Path traversal in third-party mod filename
        assert!(IpcCommand::parse_and_validate(
            r#"{"cmd":"delete_third_party_mod","file_name":"../evil.jar"}"#
        )
        .is_err());
        assert!(IpcCommand::parse_and_validate(
            r#"{"cmd":"toggle_third_party_mod","file_name":"sub/mod.jar"}"#
        )
        .is_err());

        // Non-object module entry
        assert!(IpcCommand::parse_and_validate(
            r#"{"cmd":"save_module_entry","mod_id":"hud_fps","entry":"not-an-object"}"#
        )
        .is_err());

        // Empty mod_id
        assert!(IpcCommand::parse_and_validate(
            r#"{"cmd":"save_module_entry","mod_id":"   ","entry":{}}"#
        )
        .is_err());

        // Embedded NUL byte
        assert!(IpcCommand::parse_and_validate(
            r#"{"cmd":"open_crash_report","path":"C:\\logs\\a\u0000.log"}"#
        )
        .is_err());

        // Oversized HUD layout map (> MAX_HUD_LAYOUT_ENTRIES)
        let mut entries = String::from(r#"{"cmd":"save_hud_layout","positions":{"#);
        for i in 0..=MAX_HUD_LAYOUT_ENTRIES {
            if i > 0 {
                entries.push(',');
            }
            entries.push_str(&format!(r#""m{i}":[1.0,2.0]"#));
        }
        entries.push_str("}}");
        assert!(IpcCommand::parse_and_validate(&entries).is_err());

        // Invalid / empty / NUL music_control actions
        assert!(
            IpcCommand::parse_and_validate(r#"{"cmd":"music_control","action":"stop_all"}"#)
                .is_err()
        );
        assert!(
            IpcCommand::parse_and_validate(r#"{"cmd":"music_control","action":""}"#).is_err()
        );
        assert!(IpcCommand::parse_and_validate(
            r#"{"cmd":"music_control","action":"next\u0000"}"#
        )
        .is_err());
    }
}
