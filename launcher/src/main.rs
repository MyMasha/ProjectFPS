#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

//! MashClient 4.5 — Native Desktop Launcher (`MashClient.exe`, WebView2 `tao` + `wry`)
//! - Rendu temps-réel WebGL2 3D Trou Noir de Schwarzschild (texture FBM pré-calculée + RK2 adaptatif 120+ FPS)
//! - Transition cinématique sans changement de fenêtre visible et sans jamais rétrécir la fenêtre :
//!   aspiration dans l'Horizon des Événements -> écran noir #000000 maintenu jusqu'à l'ouverture OpenGL/Vulkan de Minecraft ->
//!   fermeture complète de la fenêtre Launcher vers la zone de notification en bas à droite (System Tray Windows, 0% GPU) ->
//!   remplacement de l'écran "Mojang" par la caméra du joueur qui sort du Trou Noir à 100+ FPS constants.

use MashClient::{
    auth, config, diagnostics, events, fs_utils, mods_manager, music, platform, runner, runtimes,
    updater, AppEvent,
};

use auth::{
    copy_to_windows_clipboard, open_verification_browser, poll_device_code_until_complete,
    refresh_microsoft_session, start_device_code_flow, DeviceCodeChallenge,
};
use config::{
    apply_global_hud_style_to_all_modules, apply_module_entry_to_pure_settings, app_storage_dir,
    builtin_quick_servers, clamp_ram_mb,
    clear_microsoft_account, delete_custom_profile_entry, empty_modules_json,
    export_profile_bundle_to_path, has_verified_minecraft_account,
    import_profile_bundle_from_path, load_account_store, load_custom_profiles, load_launcher_prefs,
    load_microsoft_account, load_modules_json, public_account_views, remove_microsoft_account,
    sanitize_offline_username, sanitize_quick_server_entry, sanitize_resolution,
    sanitize_server_address, sanitize_server_name, save_all_client_configs,
    save_custom_profile_entry, save_launcher_prefs, save_microsoft_account, update_existing_microsoft_account,
    switch_microsoft_account, sync_pure_settings_to_modules_json, CustomProfile,
    CustomProfileSummary, InstanceFlavor, LaunchMode, LauncherPrefs, MicrosoftAccount,
    PublicAccountView, PureClientSettings, PureProfile, QuickServerEntry, MAX_CUSTOM_SERVERS,
};
use diagnostics::{LaunchProgressInfo, UiHangWatchdog};
use events::{IpcCommand, MAX_IPC_PAYLOAD_BYTES};
use fs_utils::{ends_with_ci, is_regular_file, starts_with_ci};
use mods_manager::InstalledModEntry;
use platform::{is_unc_or_control_path, SingleInstanceGuard, SystemTray};
use MashClient::i18n;
use runner::{
    auto_fetch_mod_jar_if_needed, offline_uuid_hex, run_direct_jvm_blocking, CrashReportInfo,
};
use serde::Serialize;
use serde_json::json;
use std::collections::{HashMap, HashSet, VecDeque};
use std::path::{Component, Path, PathBuf};
use std::process::Command;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{mpsc, Arc};
use std::time::{Duration, Instant};
use tao::dpi::{LogicalSize, Size};
use tao::event::{Event, WindowEvent};
use tao::event_loop::{ControlFlow, EventLoopBuilder, EventLoopProxy};
use tao::window::{Fullscreen, Icon, Window, WindowBuilder};
use updater::{
    check_for_updates, cleanup_old_launcher_binary, download_and_install_update, format_semver,
    installed_mod_version, parse_semver, restart_launcher_process, sanitize_repo, PendingUpdate,
    UiUpdateView, UpdateCheckOutcome, LAUNCHER_VERSION,
};
use wry::WebViewBuilder;
#[cfg(windows)]
use wry::WebViewBuilderExtWindows;

const UI_HTML: &str = include_str!("ui.html");
const WINDOW_ICON_64_RGBA: &[u8] = include_bytes!("../assets/icon_64.rgba");

/// Vérifie qu'un rapport de crash ouvert par IPC appartient strictement au dossier Minecraft actif
/// ou au dossier de diagnostics MashClient (`crash-reports/*.txt`, `logs/*.log`, ou `hs_err_pid*.log`).
fn is_safe_crash_report_path(raw_path: &str, game_dir: &str) -> Option<PathBuf> {
    let clean = raw_path.trim();
    if clean.is_empty() || is_unc_or_control_path(clean) {
        return None;
    }
    let p = Path::new(clean);
    if !is_regular_file(p) {
        return None;
    }
    let canon_file = std::fs::canonicalize(p).ok()?;
    let ext = canon_file.extension()?.to_str()?;
    if !ext.eq_ignore_ascii_case("txt") && !ext.eq_ignore_ascii_case("log") {
        return None;
    }

    for root in [Path::new(game_dir), &app_storage_dir()] {
        let Ok(canon_root) = std::fs::canonicalize(root) else {
            continue;
        };
        let Ok(rel) = canon_file.strip_prefix(&canon_root) else {
            continue;
        };
        let mut normals = rel.components().filter_map(|c| match c {
            Component::Normal(s) => Some(s),
            _ => None,
        });
        let allowed = match (normals.next(), normals.next(), normals.next()) {
            (Some(dir), Some(_file), None) => {
                let d = dir.to_string_lossy();
                d.eq_ignore_ascii_case("crash-reports") || d.eq_ignore_ascii_case("logs")
            }
            (Some(file), None, None) => {
                let f = file.to_string_lossy();
                f.len() >= 14 && starts_with_ci(&f, "hs_err_pid") && ends_with_ci(&f, ".log")
            }
            _ => false,
        };
        if allowed {
            return Some(canon_file);
        }
    }
    None
}

fn validate_java_executable_path(raw: &str, is_fr: bool) -> Result<String, String> {
    let clean = raw.trim();
    if clean.is_empty() || is_unc_or_control_path(clean) {
        return Err(if is_fr {
            "Chemin Java invalide (les chemins réseau UNC sont refusés)."
        } else {
            "Invalid Java path (UNC network paths are not allowed)."
        }
        .to_owned());
    }
    let p = Path::new(clean);
    if !p.is_absolute() || !p.is_file() {
        return Err(if is_fr {
            "Le chemin Java doit pointer vers un exécutable local existant."
        } else {
            "Java path must point to an existing local executable."
        }
        .to_owned());
    }
    let fname = p
        .file_name()
        .map(|n| n.to_string_lossy().to_ascii_lowercase())
        .unwrap_or_default();
    if !matches!(fname.as_str(), "javaw.exe" | "java.exe" | "javaw" | "java") {
        return Err(if is_fr {
            "Seuls les exécutables Java (javaw.exe / java.exe) sont autorisés."
        } else {
            "Only Java executables (javaw.exe / java.exe) are allowed."
        }
        .to_owned());
    }
    let probe = runtimes::probe_java8_executable(p);
    let has_rt_jar = p.parent().and_then(|b| b.parent()).is_some_and(|root| {
        root.join("lib").join("rt.jar").is_file()
            || root.join("jre").join("lib").join("rt.jar").is_file()
    });
    if !probe.is_java8 && !has_rt_jar {
        return Err(if is_fr {
            "L'exécutable sélectionné n'est pas un runtime Java 8 valide."
        } else {
            "The selected executable is not a valid Java 8 runtime."
        }
        .to_owned());
    }
    Ok(clean.to_owned())
}

fn path_matches_prefix(path: &str, prefix: &str, sep: u8) -> bool {
    path == prefix
        || path
            .strip_prefix(prefix)
            .is_some_and(|rest| rest.as_bytes().first() == Some(&sep))
}

#[cfg_attr(not(test), allow(dead_code))]
fn validate_game_dir_path(raw: &str) -> Result<String, String> {
    validate_game_dir_path_localized(raw, false)
}

fn validate_game_dir_path_localized(raw: &str, is_fr: bool) -> Result<String, String> {
    const FORBIDDEN_WIN_PREFIXES: &[&str] = &[
        r"c:\windows",
        r"c:\program files",
        r"c:\program files (x86)",
        r"c:\programdata",
        r"c:\users\public",
    ];
    const FORBIDDEN_UNIX_PREFIXES: &[&str] = &[
        "/etc", "/usr", "/bin", "/sbin", "/system", "/proc", "/sys", "/dev",
    ];

    let clean = raw.trim();
    if clean.is_empty() || is_unc_or_control_path(clean) {
        return Err(if is_fr {
            "Chemin du dossier de jeu invalide."
        } else {
            "Invalid game directory path."
        }
        .to_owned());
    }
    let p = Path::new(clean);
    if !p.is_absolute() || p.components().any(|c| matches!(c, Component::ParentDir)) {
        return Err(if is_fr {
            "Le dossier de jeu doit être un chemin absolu sans '..'."
        } else {
            "Game directory must be an absolute path without '..'."
        }
        .to_owned());
    }
    let norm = clean.replace('/', "\\").trim_end_matches('\\').to_ascii_lowercase();
    let is_drive_root = norm.len() == 2 && norm.ends_with(':');
    let sys_norm = std::env::var("SystemRoot")
        .or_else(|_| std::env::var("WINDIR"))
        .ok()
        .map(|s| s.trim().replace('/', "\\").trim_end_matches('\\').to_ascii_lowercase())
        .filter(|s| !s.is_empty());

    let unix_norm = clean.trim_end_matches('/');
    let unix_lower = unix_norm.to_ascii_lowercase();
    let is_forbidden_unix = unix_norm.is_empty()
        || FORBIDDEN_UNIX_PREFIXES
            .iter()
            .any(|pre| path_matches_prefix(&unix_lower, pre, b'/'));
    let is_forbidden_win = FORBIDDEN_WIN_PREFIXES
        .iter()
        .any(|pre| path_matches_prefix(&norm, pre, b'\\'))
        || sys_norm
            .as_deref()
            .is_some_and(|pre| path_matches_prefix(&norm, pre, b'\\'));

    if is_drive_root || norm.is_empty() || norm == "\\" || is_forbidden_win || is_forbidden_unix {
        return Err(if is_fr {
            "Dossier système refusé comme répertoire de jeu Minecraft."
        } else {
            "System directory cannot be used as the Minecraft game directory."
        }
        .to_owned());
    }
    Ok(clean.to_owned())
}


#[derive(Serialize)]
struct UiDeviceCodeView<'a> {
    user_code: &'a str,
    verification_uri: &'a str,
}

#[derive(Serialize)]
struct UiStateSnapshot<'a> {
    settings: &'a PureClientSettings,
    modules: &'a serde_json::Value,
    prefs: &'a LauncherPrefs,
    active_game_dir: &'a str,
    account: Option<PublicAccountView>,
    accounts: &'a [PublicAccountView],
    offline_unlocked: bool,
    active_custom_profile_id: Option<&'a str>,
    custom_profiles: &'a [CustomProfileSummary],
    installed_mods: &'a [InstalledModEntry],
    builtin_servers: &'a [QuickServerEntry],
    java_status_label: &'a str,
    java_needs_upgrade: bool,
    java_installing: bool,
    os_compat_label: &'a str,
    game_running: bool,
    launch_progress: &'a LaunchProgressInfo,
    device_code: Option<UiDeviceCodeView<'a>>,
    update: &'a UiUpdateView,
}

#[derive(Serialize)]
#[serde(tag = "kind", rename_all = "snake_case")]
enum WebviewPushPayload<'a> {
    State { data: &'a UiStateSnapshot<'a> },
    MusicState { data: &'a music::MusicStateSnapshot },
    LaunchProgress { progress: &'a LaunchProgressInfo },
    Crash { report: &'a CrashReportInfo },
    Toast { message: &'a str, is_error: bool },
    Log { line: &'a str },
    Plunge { action: &'a str },
}

fn load_synced_configs(game_dir: &str) -> (PureClientSettings, serde_json::Value) {
    let mut settings = PureClientSettings::load_from_game_dir(game_dir);
    let cfg_dir = Path::new(game_dir).join("config");
    let mods_path = cfg_dir.join("mashclient_modules.json");
    let props_path = cfg_dir.join("purefps.properties");
    let had_mods = mods_path.is_file();
    let mut modules_json = load_modules_json(game_dir);

    if !had_mods {
        sync_pure_settings_to_modules_json(&settings, &mut modules_json);
    } else {
        let mods_mtime = std::fs::metadata(&mods_path).and_then(|m| m.modified()).ok();
        let props_mtime = std::fs::metadata(&props_path).and_then(|m| m.modified()).ok();
        let props_strictly_newer = matches!((props_mtime, mods_mtime), (Some(pt), Some(mt)) if pt > mt);
        if props_strictly_newer {
            sync_pure_settings_to_modules_json(&settings, &mut modules_json);
        } else if let Some(mods_map) = modules_json.get("modules").and_then(serde_json::Value::as_object) {
            for (mod_id, entry) in mods_map {
                apply_module_entry_to_pure_settings(mod_id, entry, &mut settings);
            }
        }
    }
    (settings, modules_json)
}

struct AtomicFlagGuard(Arc<AtomicBool>);

impl AtomicFlagGuard {
    fn try_acquire(flag: &Arc<AtomicBool>) -> Option<Self> {
        flag.compare_exchange(false, true, Ordering::AcqRel, Ordering::Acquire)
            .ok()
            .map(|_| Self(Arc::clone(flag)))
    }
}

impl Drop for AtomicFlagGuard {
    fn drop(&mut self) {
        self.0.store(false, Ordering::Release);
    }
}

fn ensure_child_object<'a>(
    map: &'a mut serde_json::Map<String, serde_json::Value>,
    key: &str,
) -> Option<&'a mut serde_json::Map<String, serde_json::Value>> {
    if !map.get(key).is_some_and(serde_json::Value::is_object) {
        map.insert(key.to_owned(), json!({}));
    }
    map.get_mut(key).and_then(serde_json::Value::as_object_mut)
}

fn ensure_modules_map(
    modules_json: &mut serde_json::Value,
) -> Option<&mut serde_json::Map<String, serde_json::Value>> {
    if !modules_json.is_object() {
        *modules_json = empty_modules_json();
    }
    ensure_child_object(modules_json.as_object_mut()?, "modules")
}

fn merge_module_entry(
    modules_json: &mut serde_json::Value,
    mod_id: &str,
    incoming: &serde_json::Value,
    replace_settings: bool,
) -> serde_json::Value {
    let Some(mods_map) = ensure_modules_map(modules_json) else {
        return json!({});
    };
    let Some(target) = ensure_child_object(mods_map, mod_id) else {
        return json!({});
    };

    if let Some(inc_obj) = incoming.as_object() {
        for (k, v) in inc_obj {
            if k == "settings" && v.is_object() {
                if replace_settings || !target.get("settings").is_some_and(serde_json::Value::is_object) {
                    target.insert("settings".to_owned(), v.clone());
                } else if let (Some(t_set), Some(v_set)) = (
                    target.get_mut("settings").and_then(serde_json::Value::as_object_mut),
                    v.as_object(),
                ) {
                    for (sk, sv) in v_set {
                        t_set.insert(sk.clone(), sv.clone());
                    }
                }
            } else {
                target.insert(k.clone(), v.clone());
            }
        }
    }
    serde_json::Value::Object(target.clone())
}

fn load_custom_profile_summaries() -> Vec<CustomProfileSummary> {
    load_custom_profiles()
        .into_iter()
        .map(|p| CustomProfileSummary {
            id: p.id,
            name: p.name,
        })
        .collect()
}

fn probe_java_status(java_path: &str) -> (String, bool) {
    let java_file = Path::new(java_path);
    let probe = runtimes::probe_java8_executable(java_file);
    let needs_upgrade =
        !java_file.is_file() || !probe.is_64bit || !probe.is_java8 || probe.update_version < 250;
    (probe.label, needs_upgrade)
}

fn build_webview_push_script(serialized: &str) -> String {
    const PREFIX: &str = "if(window.__purePush)window.__purePush(";
    const SUFFIX: &str = ");";
    let mut script = String::with_capacity(PREFIX.len() + serialized.len() + SUFFIX.len() + 16);
    script.push_str(PREFIX);
    let bytes = serialized.as_bytes();
    let mut start = 0usize;
    let mut i = 0usize;
    while i < bytes.len() {
        if bytes[i] == b'<' && bytes.get(i + 1) == Some(&b'/') {
            script.push_str(&serialized[start..i]);
            script.push_str(r"<\/");
            i += 2;
            start = i;
        } else if bytes[i] == 0xE2
            && bytes.get(i + 1) == Some(&0x80)
            && matches!(bytes.get(i + 2), Some(0xA8 | 0xA9))
        {
            script.push_str(&serialized[start..i]);
            script.push_str(if bytes[i + 2] == 0xA8 {
                r"\u2028"
            } else {
                r"\u2029"
            });
            i += 3;
            start = i;
        } else {
            i += 1;
        }
    }
    script.push_str(&serialized[start..]);
    script.push_str(SUFFIX);
    script
}

/// Construit un appel JS sûr `window.onSkinHeadReady(uuid, dataUrl)` protégé contre toute injection
/// (validation stricte UUID hexadécimal + Data URL PNG base64 pur + sérialisation JSON).
fn build_skin_head_ready_script(uuid: &str, data_url: &str) -> Option<String> {
    let clean_uuid = uuid.trim();
    if clean_uuid.is_empty()
        || clean_uuid.len() > 64
        || !clean_uuid.bytes().all(|b| b.is_ascii_hexdigit() || b == b'-')
    {
        return None;
    }
    if !auth::is_valid_png_data_url(data_url) {
        return None;
    }
    let uuid_json = serde_json::to_string(clean_uuid).ok()?;
    let url_json = serde_json::to_string(data_url).ok()?;
    Some(format!(
        "if(window.onSkinHeadReady)window.onSkinHeadReady({uuid_json},{url_json});"
    ))
}

/// Langue de l'interface, tenue à jour par `Controller::push_full_state`.
static UI_IN_ENGLISH: AtomicBool = AtomicBool::new(false);

/// Traduit les messages du launcher ; dans un état complet, les données du joueur ne sont pas touchées.
fn translate_payload(payload: &mut serde_json::Value) {
    match payload.get_mut("data") {
        Some(data) => {
            for key in ["update", "launch_progress", "java_status_label"] {
                if let Some(v) = data.get_mut(key) {
                    i18n::translate_json(v);
                }
            }
        }
        None => i18n::translate_json(payload),
    }
}

/// Dates de modification de `purefps.properties` et `mashclient_modules.json`.
type ConfigStamp = [Option<std::time::SystemTime>; 2];

fn config_stamp(game_dir: &str) -> ConfigStamp {
    let cfg = Path::new(game_dir).join("config");
    ["purefps.properties", "mashclient_modules.json"]
        .map(|f| std::fs::metadata(cfg.join(f)).and_then(|m| m.modified()).ok())
}

struct Controller {
    prefs: LauncherPrefs,
    settings: PureClientSettings,
    modules_json: serde_json::Value,
    account: Option<MicrosoftAccount>,
    accounts: Vec<PublicAccountView>,
    offline_unlocked: bool,
    active_custom_profile_id: Option<String>,
    custom_profiles: Vec<CustomProfileSummary>,
    installed_mods: Vec<InstalledModEntry>,
    builtin_servers: Vec<QuickServerEntry>,
    java_status_label: String,
    java_needs_upgrade: bool,
    java_installing: bool,
    os_compat_label: String,
    game_running: bool,
    launch_in_flight: Arc<AtomicBool>,
    dialog_open: Arc<AtomicBool>,
    prelaunch_syncing: bool,
    launch_progress: LaunchProgressInfo,
    active_game_pid: Arc<AtomicU32>,
    manual_diag_flag: Arc<AtomicBool>,
    /// Renouvelé à chaque lancement : annuler l'ancien ne peut jamais toucher le suivant.
    launch_cancel: Arc<AtomicBool>,
    config_stamp: ConfigStamp,
    hidden_in_tray: bool,
    curtain_id: u64,
    curtain_active: bool,
    plunge_darkness_reached: bool,
    mc_menu_ready: bool,
    handoff_dispatched: bool,
    active_challenge: Option<DeviceCodeChallenge>,
    auth_flow_id: u64,
    auth_cancel: Arc<AtomicBool>,
    update_view: UiUpdateView,
    pending_update: Option<PendingUpdate>,
    startup_update_checked: bool,
    deferred_logs: VecDeque<String>,
    last_log_flush: Instant,
    pending_prev_hang: Option<CrashReportInfo>,
    skin_head_cache: HashMap<String, String>,
    skin_head_requested: HashSet<String>,
    skin_head_tx: mpsc::Sender<(String, String)>,
    skin_head_rx: mpsc::Receiver<(String, String)>,
    music_bridge: music::MusicBridge,
    music_state: music::MusicStateSnapshot,
}

impl Controller {
    fn new(proxy: EventLoopProxy<AppEvent>) -> Self {
        let mut prefs = load_launcher_prefs();
        if prefs.instance_flavor == InstanceFlavor::VulkanBeta {
            let _ = runtimes::ensure_vulkan_instance_initialized(&prefs);
        }
        let active_dir = runtimes::resolve_active_game_dir(&prefs);
        let (mut settings, modules_json) = load_synced_configs(&active_dir);
        if settings.language != prefs.language {
            settings.language = prefs.language.clone();
            let _ = save_all_client_configs(&active_dir, &settings, &modules_json);
        }
        let cfg_dir = Path::new(&active_dir).join("config");
        if cfg_dir.join("purefps.properties").is_file()
            || cfg_dir.join("mashclient_modules.json").is_file()
        {
            if prefs.display_mode != settings.display_mode
                || prefs.borderless_dwm_safe != settings.borderless_dwm_safe
            {
                prefs.display_mode = settings.display_mode.clone();
                prefs.borderless_dwm_safe = settings.borderless_dwm_safe;
                let _ = save_launcher_prefs(&prefs);
            }
        } else {
            settings.display_mode = prefs.display_mode.clone();
            settings.borderless_fullscreen = prefs.display_mode == "borderless";
            settings.borderless_dwm_safe = prefs.borderless_dwm_safe;
        }
        let store = load_account_store();
        let offline_unlocked = has_verified_minecraft_account(&store);
        let accounts = public_account_views(&store);
        let account = load_microsoft_account();
        if !offline_unlocked && prefs.launch_mode == LaunchMode::DirectOffline {
            prefs.launch_mode = LaunchMode::DirectMicrosoft;
            let _ = save_launcher_prefs(&prefs);
        }
        let (java_status_label, java_needs_upgrade) = probe_java_status(&prefs.java_path);
        let (skin_head_tx, skin_head_rx) = mpsc::channel();
        let music_bridge = music::MusicBridge::new(
            proxy,
            PathBuf::from(&active_dir),
            prefs.music_module_enabled,
        );
        let music_state = music_bridge.current_snapshot();

        let mut ctrl = Self {
            update_view: UiUpdateView::initial(&active_dir),
            installed_mods: mods_manager::list_installed_mods(&active_dir),
            prefs,
            settings,
            modules_json,
            account,
            accounts,
            offline_unlocked,
            active_custom_profile_id: None,
            custom_profiles: load_custom_profile_summaries(),
            builtin_servers: builtin_quick_servers(),
            java_status_label,
            java_needs_upgrade,
            java_installing: false,
            os_compat_label: platform::detect_windows_version().display_name,
            game_running: false,
            launch_in_flight: Arc::new(AtomicBool::new(false)),
            dialog_open: Arc::new(AtomicBool::new(false)),
            prelaunch_syncing: false,
            launch_progress: LaunchProgressInfo::inactive(),
            active_game_pid: Arc::new(AtomicU32::new(0)),
            manual_diag_flag: Arc::new(AtomicBool::new(false)),
            launch_cancel: Arc::new(AtomicBool::new(false)),
            config_stamp: config_stamp(&active_dir),
            hidden_in_tray: false,
            curtain_id: 0,
            curtain_active: false,
            plunge_darkness_reached: false,
            mc_menu_ready: false,
            handoff_dispatched: false,
            active_challenge: None,
            auth_flow_id: 0,
            auth_cancel: Arc::new(AtomicBool::new(false)),
            pending_update: None,
            startup_update_checked: false,
            deferred_logs: VecDeque::with_capacity(240),
            last_log_flush: Instant::now(),
            pending_prev_hang: diagnostics::take_previous_session_ui_hang(),
            skin_head_cache: HashMap::new(),
            skin_head_requested: HashSet::new(),
            skin_head_tx,
            skin_head_rx,
            music_bridge,
            music_state,
        };
        ctrl.hydrate_skin_heads_from_disk();
        ctrl
    }

    fn is_fr(&self) -> bool {
        self.prefs.language == "fr"
    }

    fn tr<'a>(&self, fr: &'a str, en: &'a str) -> &'a str {
        if self.is_fr() { fr } else { en }
    }

    fn is_session_busy(&self) -> bool {
        self.game_running
            || self.prelaunch_syncing
            || self.launch_in_flight.load(Ordering::Acquire)
    }

    fn active_game_dir(&self) -> String {
        runtimes::resolve_active_game_dir(&self.prefs)
    }

    fn save_active_configs(&mut self) -> Result<(), String> {
        let active_dir = self.active_game_dir();
        let res = save_all_client_configs(&active_dir, &self.settings, &self.modules_json);
        if let Err(ref e) = res {
            eprintln!("[MashClient] Réglages non enregistrés : {e}");
        }
        self.config_stamp = config_stamp(&active_dir);
        res
    }

    /// Reprend les réglages modifiés depuis le jeu avant d'y appliquer un changement fait dans le launcher.
    fn absorb_game_side_config_changes(&mut self) {
        if self.game_running && config_stamp(&self.active_game_dir()) != self.config_stamp {
            self.pull_newer_watched_configs_and_reload();
        }
    }

    fn cancel_pending_launch(&mut self) {
        if self.active_game_pid.load(Ordering::Acquire) == 0 {
            self.launch_cancel.store(true, Ordering::Release);
        }
    }

    /// Refuse une action qui remplacerait des fichiers utilisés par le jeu en cours.
    fn reject_while_session_busy(&self, webview: &wry::WebView) -> bool {
        if !self.is_session_busy() {
            return false;
        }
        Self::push_toast(
            webview,
            self.tr(
                "Fermez d'abord Minecraft : cette action est impossible pendant une partie ou un lancement.",
                "Close Minecraft first: this cannot be done while the game is running or launching.",
            ),
            true,
        );
        true
    }

    fn require_offline_unlocked(&self, webview: &wry::WebView) -> bool {
        if self.offline_unlocked {
            return true;
        }
        Self::push_toast(
            webview,
            self.tr(
                "Connectez d'abord un compte Microsoft Minecraft valide pour débloquer le mode hors-ligne.",
                "Sign in with a valid Minecraft Microsoft account first to unlock Offline mode.",
            ),
            true,
        );
        false
    }

    fn collect_env_diagnostic_lines(&self) -> Vec<String> {
        let hw = platform::collect_system_hardware_info();
        vec![
            format!("{}: {}", self.tr("Système ", "System"), hw.os_label),
            format!("{}: {}", self.tr("Carte graphique ", "Graphics card"), hw.gpu_name),
            if self.is_fr() {
                format!(
                    "Mémoire RAM : {} Mo libres / {} Mo total",
                    hw.avail_ram_mb, hw.total_ram_mb
                )
            } else {
                format!(
                    "RAM: {} MB free / {} MB total",
                    hw.avail_ram_mb, hw.total_ram_mb
                )
            },
            format!("{}: {}", self.tr("Runtime Java ", "Java Runtime"), self.java_status_label),
        ]
    }

    fn activate_custom_profile(
        &mut self,
        profile: CustomProfile,
        refresh_list: bool,
        toast_suffix_fr: &str,
        toast_suffix_en: &str,
        webview: &wry::WebView,
    ) {
        self.settings = profile.settings;
        self.settings.active_profile = PureProfile::Custom;
        self.settings.language = self.prefs.language.clone();
        self.prefs.display_mode = self.settings.display_mode.clone();
        self.prefs.borderless_dwm_safe = self.settings.borderless_dwm_safe;
        let _ = save_launcher_prefs(&self.prefs);
        self.modules_json = profile.modules;
        self.active_custom_profile_id = Some(profile.id);
        if refresh_list {
            self.refresh_custom_profiles_cache();
        }
        let _ = self.save_active_configs();
        let toast_msg = if self.is_fr() {
            format!("Profil '{}' {toast_suffix_fr}.", profile.name)
        } else {
            format!("Profile '{}' {toast_suffix_en}.", profile.name)
        };
        Self::push_toast(webview, &toast_msg, false);
        self.push_full_state(webview);
    }

    fn apply_module_update(
        &mut self,
        webview: &wry::WebView,
        mod_id: &str,
        entry: &serde_json::Value,
        setting_key: Option<&str>,
        replace_settings: bool,
        toast: Option<&str>,
    ) {
        if mod_id.trim().is_empty() || mod_id.len() > 128 {
            return;
        }
        let merged = merge_module_entry(&mut self.modules_json, mod_id, entry, replace_settings);
        apply_module_entry_to_pure_settings(mod_id, &merged, &mut self.settings);
        if let (Some(sk), Some(en)) = (setting_key, merged.get("enabled")) {
            let _ = self.settings.set_field(sk, en);
        }
        if mod_id == "wld_borderless" {
            self.prefs.display_mode = self.settings.display_mode.clone();
            self.prefs.borderless_dwm_safe = self.settings.borderless_dwm_safe;
            let _ = save_launcher_prefs(&self.prefs);
            self.settings.sync_options_txt_fullscreen(&self.active_game_dir());
        }
        let _ = self.save_active_configs();
        if let Some(msg) = toast {
            Self::push_toast(webview, msg, false);
        }
        self.push_full_state(webview);
    }

    fn apply_hud_layout(
        &mut self,
        webview: &wry::WebView,
        positions: &std::collections::BTreeMap<String, [f32; 2]>,
        toast: Option<&str>,
    ) {
        apply_hud_positions_map(&mut self.modules_json, positions);
        let _ = self.save_active_configs();
        if let Some(msg) = toast {
            Self::push_toast(webview, msg, false);
        }
        self.push_full_state(webview);
    }

    fn reload_active_instance_state(&mut self) {
        if self.prefs.instance_flavor == InstanceFlavor::VulkanBeta {
            let _ = runtimes::ensure_vulkan_instance_initialized(&self.prefs);
            let vk_dir = self.active_game_dir();
            if installed_mod_version(&vk_dir).is_none() {
                let _ = runner::sync_pureclient_jar(&vk_dir);
            }
        }
        let active_dir = self.active_game_dir();
        let (mut settings, modules_json) = load_synced_configs(&active_dir);
        if settings.language != self.prefs.language {
            settings.language = self.prefs.language.clone();
            let _ = save_all_client_configs(&active_dir, &settings, &modules_json);
        }
        self.settings = settings;
        self.modules_json = modules_json;
        self.installed_mods = mods_manager::list_installed_mods(&active_dir);
        self.update_view.installed_jar_version =
            installed_mod_version(&active_dir).map(format_semver);
    }

    fn refresh_accounts_cache(&mut self) {
        let store = load_account_store();
        self.offline_unlocked = has_verified_minecraft_account(&store);
        self.accounts = public_account_views(&store);
        self.account = load_microsoft_account();
        if !self.offline_unlocked && self.prefs.launch_mode == LaunchMode::DirectOffline {
            self.prefs.launch_mode = LaunchMode::DirectMicrosoft;
            let _ = save_launcher_prefs(&self.prefs);
        }
        self.hydrate_skin_heads_from_disk();
    }

    fn hydrate_skin_heads_from_disk(&mut self) {
        let game_dir = PathBuf::from(self.active_game_dir());
        let mut uuids: Vec<String> = self.accounts.iter().map(|a| a.uuid.clone()).collect();
        if let Some(ref active) = self.account {
            uuids.push(active.uuid.clone());
        }
        for raw_uuid in uuids {
            let clean = auth::normalize_mc_uuid(&raw_uuid);
            if !fs_utils::is_hex_of_len(&clean, 32) {
                continue;
            }
            if !self.skin_head_cache.contains_key(&clean) {
                if let Some(cached) = auth::load_cached_skin_head(&game_dir, &clean) {
                    if auth::is_valid_png_data_url(&cached.data_url) {
                        self.skin_head_cache.insert(clean.clone(), cached.data_url);
                    }
                }
            }
        }
        for acc in &mut self.accounts {
            let clean = auth::normalize_mc_uuid(&acc.uuid);
            acc.skin_head_data_url = self.skin_head_cache.get(&clean).cloned();
        }
    }

    fn public_active_account(&self) -> Option<PublicAccountView> {
        self.account.as_ref().map(|acc| {
            let clean = auth::normalize_mc_uuid(&acc.uuid);
            let mut view = PublicAccountView::from(acc);
            view.skin_head_data_url = self.skin_head_cache.get(&clean).cloned();
            view
        })
    }

    /// Lance en arrière-plan (thread dédié, sans jamais bloquer le démarrage ni WebView2)
    /// le téléchargement et la composition des têtes de skin manquantes ou expirées (> 24h).
    fn schedule_skin_head_fetches(
        &mut self,
        proxy: &EventLoopProxy<AppEvent>,
        force_uuid: Option<&str>,
    ) {
        let game_dir = PathBuf::from(self.active_game_dir());
        let force_norm = force_uuid.map(auth::normalize_mc_uuid);
        let mut ordered_uuids: Vec<String> = Vec::with_capacity(self.accounts.len() + 1);
        if let Some(ref active) = self.account {
            ordered_uuids.push(active.uuid.clone());
        }
        for acc in &self.accounts {
            ordered_uuids.push(acc.uuid.clone());
        }

        let mut seen = HashSet::new();
        let mut to_fetch = Vec::new();
        for raw in ordered_uuids {
            let clean = auth::normalize_mc_uuid(&raw);
            if !fs_utils::is_hex_of_len(&clean, 32) || !seen.insert(clean.clone()) {
                continue;
            }
            let forced = force_norm.as_deref() == Some(clean.as_str());
            if let Some(cached) = auth::load_cached_skin_head(&game_dir, &clean) {
                if auth::is_valid_png_data_url(&cached.data_url) {
                    self.skin_head_cache
                        .insert(clean.clone(), cached.data_url.clone());
                    for acc in &mut self.accounts {
                        if auth::normalize_mc_uuid(&acc.uuid) == clean {
                            acc.skin_head_data_url = Some(cached.data_url.clone());
                        }
                    }
                    if cached.is_fresh && !forced {
                        self.skin_head_requested.insert(clean);
                        continue;
                    }
                }
            }
            if forced || self.skin_head_requested.insert(clean.clone()) {
                self.skin_head_requested.insert(clean.clone());
                to_fetch.push(clean);
            }
        }

        if to_fetch.is_empty() {
            return;
        }

        let tx = self.skin_head_tx.clone();
        let p = proxy.clone();
        std::thread::spawn(move || {
            for uuid in to_fetch {
                if let Ok(data_url) = auth::fetch_and_cache_skin_head(&game_dir, &uuid) {
                    if auth::is_valid_png_data_url(&data_url) {
                        if tx.send((uuid, data_url)).is_err() {
                            break;
                        }
                        let _ = p.send_event(AppEvent::UiTick);
                    }
                }
            }
        });
    }

    fn drain_ready_skin_heads(&mut self, webview: &wry::WebView) {
        let mut ready_updates: Vec<(String, String)> = Vec::new();
        while let Ok((clean_uuid, data_url)) = self.skin_head_rx.try_recv() {
            if !fs_utils::is_hex_of_len(&clean_uuid, 32) || !auth::is_valid_png_data_url(&data_url)
            {
                continue;
            }
            self.skin_head_cache
                .insert(clean_uuid.clone(), data_url.clone());
            let mut display_uuid: Option<String> = None;
            for acc in &mut self.accounts {
                if auth::normalize_mc_uuid(&acc.uuid) == clean_uuid {
                    acc.skin_head_data_url = Some(data_url.clone());
                    if display_uuid.is_none() {
                        display_uuid = Some(acc.uuid.clone());
                    }
                }
            }
            if display_uuid.is_none() {
                if let Some(ref active) = self.account {
                    if auth::normalize_mc_uuid(&active.uuid) == clean_uuid {
                        display_uuid = Some(active.uuid.clone());
                    }
                }
            }
            ready_updates.push((display_uuid.unwrap_or(clean_uuid), data_url));
        }

        if !ready_updates.is_empty() && !self.hidden_in_tray {
            for (uuid, data_url) in &ready_updates {
                if let Some(script) = build_skin_head_ready_script(uuid, data_url) {
                    let _ = webview.evaluate_script(&script);
                }
            }
            self.push_full_state(webview);
        }
    }

    fn refresh_custom_profiles_cache(&mut self) {
        self.custom_profiles = load_custom_profile_summaries();
    }

    fn refresh_java_probe(&mut self) {
        let (label, needs_upgrade) = probe_java_status(&self.prefs.java_path);
        self.java_status_label = label;
        self.java_needs_upgrade = needs_upgrade;
    }

    fn pull_newer_watched_configs_and_reload(&mut self) {
        let active_dir_str = self.active_game_dir();
        let (settings, modules_json) = load_synced_configs(&active_dir_str);
        if self.prefs.language != settings.language
            || self.prefs.display_mode != settings.display_mode
            || self.prefs.borderless_dwm_safe != settings.borderless_dwm_safe
        {
            self.prefs.language = settings.language.clone();
            self.prefs.display_mode = settings.display_mode.clone();
            self.prefs.borderless_dwm_safe = settings.borderless_dwm_safe;
            let _ = save_launcher_prefs(&self.prefs);
        }
        self.settings = settings;
        self.modules_json = modules_json;
        self.config_stamp = config_stamp(&active_dir_str);
        self.installed_mods = mods_manager::list_installed_mods(&active_dir_str);
    }

    fn spawn_update_check(
        &mut self,
        manual: bool,
        webview: &wry::WebView,
        proxy: &EventLoopProxy<AppEvent>,
    ) {
        if self.update_view.status == "checking" || self.update_view.status == "downloading" {
            return;
        }
        self.update_view.status = "checking".to_owned();
        self.update_view.message = if self.is_fr() {
            format!(
                "Vérification des GitHub Releases sur {}...",
                self.prefs.github_repo
            )
        } else {
            format!(
                "Checking GitHub Releases on {}...",
                self.prefs.github_repo
            )
        };
        self.push_full_state(webview);

        let repo = self.prefs.github_repo.clone();
        let game_dir = self.active_game_dir();
        let p = proxy.clone();
        std::thread::spawn(move || {
            let result = check_for_updates(&repo, &game_dir);
            let _ = p.send_event(AppEvent::UpdateChecked { manual, result });
        });
    }

    fn push_webview_event(webview: &wry::WebView, payload: &WebviewPushPayload<'_>) {
        let serialized = if UI_IN_ENGLISH.load(Ordering::Relaxed)
            && !matches!(payload, WebviewPushPayload::MusicState { .. })
        {
            serde_json::to_value(payload).and_then(|mut v| {
                translate_payload(&mut v);
                serde_json::to_string(&v)
            })
        } else {
            serde_json::to_string(payload)
        };
        if let Ok(serialized) = serialized {
            let _ = webview.evaluate_script(&build_webview_push_script(&serialized));
        }
    }

    fn push_music_state(&self, webview: &wry::WebView) {
        if self.hidden_in_tray {
            return;
        }
        Self::push_webview_event(
            webview,
            &WebviewPushPayload::MusicState {
                data: &self.music_state,
            },
        );
    }

    fn push_full_state(&self, webview: &wry::WebView) {
        UI_IN_ENGLISH.store(self.prefs.language != "fr", Ordering::Relaxed);
        if self.hidden_in_tray {
            return;
        }
        static EMPTY_OBJ: std::sync::OnceLock<serde_json::Value> = std::sync::OnceLock::new();
        let fallback = EMPTY_OBJ.get_or_init(|| json!({}));
        let mods_ref = self.modules_json.get("modules").unwrap_or(fallback);
        let active_dir = self.active_game_dir();
        let snap = UiStateSnapshot {
            settings: &self.settings,
            modules: mods_ref,
            prefs: &self.prefs,
            active_game_dir: &active_dir,
            account: self.public_active_account(),
            accounts: &self.accounts,
            offline_unlocked: self.offline_unlocked,
            active_custom_profile_id: self.active_custom_profile_id.as_deref(),
            custom_profiles: &self.custom_profiles,
            installed_mods: &self.installed_mods,
            builtin_servers: &self.builtin_servers,
            java_status_label: &self.java_status_label,
            java_needs_upgrade: self.java_needs_upgrade,
            java_installing: self.java_installing,
            os_compat_label: &self.os_compat_label,
            game_running: self.game_running,
            launch_progress: &self.launch_progress,
            device_code: self.active_challenge.as_ref().map(|c| UiDeviceCodeView {
                user_code: &c.user_code,
                verification_uri: &c.verification_uri,
            }),
            update: &self.update_view,
        };
        Self::push_webview_event(webview, &WebviewPushPayload::State { data: &snap });
    }

    fn push_launch_progress(&self, webview: &wry::WebView) {
        if self.hidden_in_tray {
            return;
        }
        Self::push_webview_event(
            webview,
            &WebviewPushPayload::LaunchProgress {
                progress: &self.launch_progress,
            },
        );
    }

    fn push_crash(webview: &wry::WebView, report: &CrashReportInfo) {
        Self::push_webview_event(webview, &WebviewPushPayload::Crash { report });
    }

    fn push_toast(webview: &wry::WebView, message: &str, is_error: bool) {
        Self::push_webview_event(webview, &WebviewPushPayload::Toast { message, is_error });
    }

    /// Regroupe les lignes de log avant l'envoi vers WebView2 (max 1 appel JS / 90 ms)
    /// afin d'éviter toute saturation du thread UI pendant le démarrage verbeux de Forge 1.8.9.
    fn append_or_buffer_log(&mut self, webview: &wry::WebView, line: String) {
        if self.deferred_logs.len() >= 240 {
            self.deferred_logs.pop_front();
        }
        self.deferred_logs.push_back(line);
        if !self.hidden_in_tray
            && (self.deferred_logs.len() >= 40
                || self.last_log_flush.elapsed() >= Duration::from_millis(90))
        {
            self.flush_deferred_logs(webview);
        }
    }

    fn flush_deferred_logs(&mut self, webview: &wry::WebView) {
        if self.hidden_in_tray || self.deferred_logs.is_empty() {
            return;
        }
        let batch = self.deferred_logs.len().min(60);
        let cap: usize = self
            .deferred_logs
            .iter()
            .take(batch)
            .map(|l| l.len() + 1)
            .sum();
        let mut combined = String::with_capacity(cap);
        for _ in 0..batch {
            let Some(line) = self.deferred_logs.pop_front() else {
                break;
            };
            if !combined.is_empty() {
                combined.push('\n');
            }
            combined.push_str(&line);
        }
        self.last_log_flush = Instant::now();
        if !combined.is_empty() {
            Self::push_log(webview, &combined);
        }
    }

    fn push_log(webview: &wry::WebView, line: &str) {
        Self::push_webview_event(webview, &WebviewPushPayload::Log { line });
    }

    fn push_plunge_command(webview: &wry::WebView, action: &str) {
        Self::push_webview_event(webview, &WebviewPushPayload::Plunge { action });
    }

    fn set_webview_suspended(webview: &wry::WebView, suspended: bool) {
        let script = if suspended {
            "if(window.__mashSetSuspended)window.__mashSetSuspended(true);"
        } else {
            "if(window.__mashSetSuspended)window.__mashSetSuspended(false);"
        };
        let _ = webview.evaluate_script(script);
    }

    fn reset_curtain_state(&mut self, curtain_active: bool, hidden_in_tray: bool) {
        self.curtain_id = self.curtain_id.wrapping_add(1);
        self.curtain_active = curtain_active;
        self.hidden_in_tray = hidden_in_tray;
        self.plunge_darkness_reached = false;
        self.mc_menu_ready = false;
        self.handoff_dispatched = false;
    }

    fn enter_singularity_curtain(&mut self, window: &Window, webview: &wry::WebView) {
        self.reset_curtain_state(true, false);
        self.manual_diag_flag.store(false, Ordering::Relaxed);
        self.launch_progress = LaunchProgressInfo {
            active: true,
            percent: 2,
            stage_index: 1,
            total_steps: 7,
            stage_title: self
                .tr("Préparation du lancement", "Preparing launch")
                .to_owned(),
            detail: self
                .tr(
                    "Initialisation de MashClient 1.8.9...",
                    "Initializing MashClient 1.8.9...",
                )
                .to_owned(),
            elapsed_secs: 0,
            is_stalled: false,
            stall_reason: None,
            recent_steps: Vec::new(),
        };

        Self::set_webview_suspended(webview, false);

        // Maintient l'écran noir #000000 + barre de chargement au premier plan pendant l'initialisation Forge 1.8.9
        let is_borderless = self.prefs.display_mode == "borderless";
        window.set_minimized(false);
        window.set_visible(true);
        if is_borderless {
            window.set_fullscreen(Some(Fullscreen::Borderless(None)));
        }
        platform::apply_window_win10_11_styling(platform::window_hwnd_bits(window), is_borderless);
        if is_borderless {
            window.set_always_on_top(true);
        }
        window.set_focus();
        self.push_launch_progress(webview);
        Self::push_plunge_command(webview, "start");
    }

    /// Ferme complètement la fenêtre du Launcher du bureau et de la barre des tâches SANS appeler
    /// `window.set_fullscreen(None)` (qui déclenche un `SetWindowPlacement(SW_SHOWNORMAL)` asynchrone
    /// dans `tao` et faisait flasher la fenêtre 1240×780 par-dessus l'écran noir !).
    fn suspend_to_system_tray(
        &mut self,
        window: &Window,
        webview: &wry::WebView,
        tray: &SystemTray,
        in_game: bool,
    ) {
        self.reset_curtain_state(false, true);
        self.launch_progress = LaunchProgressInfo::inactive();
        self.music_bridge.set_background_mode(true);

        Self::set_webview_suspended(webview, true);
        window.set_always_on_top(false);
        platform::hide_window_to_tray(window);
        tray.set_game_running_mode(in_game);
    }

    /// Masque MashClient directement dans la zone de notification en bas à droite (System Tray)
    /// dès que la fenêtre Borderless OpenGL #000000 de Minecraft a pris sa place à (0, 0).
    fn dismiss_curtain_for_game(
        &mut self,
        window: &Window,
        webview: &wry::WebView,
        tray: &SystemTray,
    ) {
        if self.curtain_active {
            self.suspend_to_system_tray(window, webview, tray, true);
        }
    }

    fn restore_normal_window(
        &mut self,
        window: &Window,
        webview: &wry::WebView,
        tray: &SystemTray,
    ) {
        self.reset_curtain_state(false, false);
        self.launch_progress = LaunchProgressInfo::inactive();

        // Pendant une partie, l'animation WebGL reste coupée : elle prendrait la carte graphique au jeu.
        Self::set_webview_suspended(webview, self.game_running);
        Self::push_plunge_command(webview, "reset");
        self.push_launch_progress(webview);
        self.push_full_state(webview);
        self.music_bridge.set_background_mode(false);
        self.push_music_state(webview);
        self.music_bridge.request_poll();
        self.flush_deferred_logs(webview);
        tray.set_game_running_mode(self.game_running);

        window.set_always_on_top(false);
        window.set_cursor_visible(true);
        platform::restore_window_from_tray(window);
        platform::apply_window_win10_11_styling(platform::window_hwnd_bits(window), false);
    }

    fn try_schedule_seamless_handoff(
        &mut self,
        window: &Window,
        proxy: &EventLoopProxy<AppEvent>,
    ) {
        if self.curtain_active
            && self.plunge_darkness_reached
            && self.mc_menu_ready
            && !self.handoff_dispatched
        {
            self.handoff_dispatched = true;
            // Relâche `always_on_top` et place de façon non-bloquante la fenêtre OpenGL LWJGL au premier plan
            window.set_always_on_top(false);
            platform::allow_any_foreground_window();
            platform::focus_visible_lwjgl_window();

            let expected_id = self.curtain_id;
            let p = proxy.clone();
            std::thread::spawn(move || {
                std::thread::sleep(Duration::from_millis(60));
                let _ = p.send_event(AppEvent::RevealMinecraftNow(expected_id));
            });
        }
    }
}

fn current_monitor_resolution(window: &Window) -> (u32, u32) {
    if let Some(mon) = window.current_monitor().or_else(|| window.primary_monitor()) {
        let sz = mon.size();
        return sanitize_resolution(sz.width, sz.height);
    }
    sanitize_resolution(0, 0)
}

fn begin_singularity_launch_now(
    ctrl: &mut Controller,
    window: &Window,
    webview: &wry::WebView,
    proxy: &EventLoopProxy<AppEvent>,
) {
    let _ = ctrl.save_active_configs();
    let _ = save_launcher_prefs(&ctrl.prefs);

    let (screen_w, screen_h) = current_monitor_resolution(window);

    // Recharge toujours `accounts.json` depuis le disque afin de récupérer tout `refresh_token`
    // tourné lors d'un lancement précédent.
    ctrl.refresh_accounts_cache();

    let game_pid_arc = Arc::clone(&ctrl.active_game_pid);
    let manual_diag_arc = Arc::clone(&ctrl.manual_diag_flag);
    ctrl.launch_cancel = Arc::new(AtomicBool::new(false));
    let cancel_arc = Arc::clone(&ctrl.launch_cancel);
    let is_fr = ctrl.prefs.language == "fr";

    match ctrl.prefs.launch_mode {
        LaunchMode::DirectMicrosoft => {
            let Some(acc) = ctrl.account.clone() else {
                ctrl.launch_progress = LaunchProgressInfo::inactive();
                ctrl.push_launch_progress(webview);
                Controller::push_toast(
                    webview,
                    ctrl.tr(
                        "Connectez d'abord votre compte Microsoft en haut à droite.",
                        "Sign in to your Microsoft account in the top-right corner first.",
                    ),
                    true,
                );
                return;
            };
            let Some(in_flight_guard) = AtomicFlagGuard::try_acquire(&ctrl.launch_in_flight) else {
                return;
            };
            ctrl.enter_singularity_curtain(window, webview);
            let prefs_clone = ctrl.prefs.clone();
            let p = proxy.clone();
            std::thread::spawn(move || {
                let _guard = in_flight_guard;
                let _ = p.send_event(AppEvent::LaunchProgress(LaunchProgressInfo {
                    active: true,
                    percent: 3,
                    stage_index: 1,
                    total_steps: 7,
                    stage_title: if is_fr {
                        "Validation de la session Microsoft"
                    } else {
                        "Validating Microsoft session"
                    }
                    .to_owned(),
                    detail: if is_fr {
                        format!("Vérification du jeton Xbox Live pour {}...", acc.username)
                    } else {
                        format!("Verifying Xbox Live token for {}...", acc.username)
                    },
                    elapsed_secs: 0,
                    is_stalled: false,
                    stall_reason: None,
                    recent_steps: vec![if is_fr {
                        "[AUTH] Rafraîchissement session Microsoft..."
                    } else {
                        "[AUTH] Refreshing Microsoft session..."
                    }
                    .to_owned()],
                }));
                // Double tentative de rafraîchissement OAuth2 Xbox/Minecraft pour éviter toute session expirée sur Hypixel
                let refreshed = refresh_microsoft_session(&acc).or_else(|_| {
                    std::thread::sleep(Duration::from_millis(400));
                    refresh_microsoft_session(&acc)
                });
                let active_acc = match refreshed {
                    Ok(fresh) => {
                        if let Err(e) = update_existing_microsoft_account(&fresh) {
                            let _ = p.send_event(AppEvent::LogLine(format!(
                                "[MashClient] Session Microsoft renouvelée mais non enregistrée : {e}"
                            )));
                        }
                        fresh
                    }
                    Err(err_msg) => {
                        if auth::is_cached_mc_token_usable(&acc) {
                            let _ = p.send_event(AppEvent::LogLine(if is_fr {
                                format!(
                                    "[MashClient] Avertissement session Microsoft (jeton en cache encore valide) : {err_msg}"
                                )
                            } else {
                                format!(
                                    "[MashClient] Microsoft session warning (cached token still valid): {err_msg}"
                                )
                            }));
                            acc
                        } else {
                            let abort_msg = if is_fr {
                                format!(
                                    "La session Microsoft de '{}' a expiré et n'a pas pu être renouvelée ({err_msg}). Cliquez sur votre compte en haut à droite du Launcher MashClient puis sur « Reconnecter » avant de rejoindre un serveur premium.",
                                    acc.username
                                )
                            } else {
                                format!(
                                    "Microsoft session for '{}' has expired and could not be refreshed ({err_msg}). Click your account in the top-right corner of MashClient Launcher to sign in again before joining premium servers.",
                                    acc.username
                                )
                            };
                            let _ = p.send_event(AppEvent::LaunchAborted(abort_msg));
                            return;
                        }
                    }
                };
                if let Err(e) = run_direct_jvm_blocking(
                    prefs_clone,
                    active_acc.username,
                    active_acc.uuid,
                    active_acc.access_token,
                    "msa".to_owned(),
                    screen_w,
                    screen_h,
                    p.clone(),
                    game_pid_arc,
                    manual_diag_arc,
                    cancel_arc,
                ) {
                    let _ = p.send_event(AppEvent::LaunchAborted(e));
                }
            });
        }
        LaunchMode::DirectOffline => {
            if !ctrl.require_offline_unlocked(webview) {
                ctrl.launch_progress = LaunchProgressInfo::inactive();
                ctrl.push_launch_progress(webview);
                return;
            }
            let Some(in_flight_guard) = AtomicFlagGuard::try_acquire(&ctrl.launch_in_flight) else {
                return;
            };
            ctrl.enter_singularity_curtain(window, webview);
            let prefs_clone = ctrl.prefs.clone();
            let uname = prefs_clone.offline_username.clone();
            let uuid = offline_uuid_hex(&uname);
            let p = proxy.clone();
            std::thread::spawn(move || {
                let _guard = in_flight_guard;
                if let Err(e) = run_direct_jvm_blocking(
                    prefs_clone,
                    uname,
                    uuid,
                    "0".to_owned(),
                    "legacy".to_owned(),
                    screen_w,
                    screen_h,
                    p.clone(),
                    game_pid_arc,
                    manual_diag_arc,
                    cancel_arc,
                ) {
                    let _ = p.send_event(AppEvent::LaunchAborted(e));
                }
            });
        }
    }
}

fn try_trigger_game_launch(
    ctrl: &mut Controller,
    window: &Window,
    webview: &wry::WebView,
    proxy: &EventLoopProxy<AppEvent>,
) {
    if ctrl.is_session_busy() || ctrl.curtain_active {
        Controller::push_toast(
            webview,
            ctrl.tr("Lancement déjà en cours.", "Launch already in progress."),
            false,
        );
        return;
    }

    if ctrl.prefs.launch_mode == LaunchMode::DirectMicrosoft && ctrl.account.is_none() {
        Controller::push_toast(
            webview,
            ctrl.tr(
                "Connectez d'abord votre compte Microsoft en haut à droite.",
                "Please sign in with your Microsoft account at the top right first.",
            ),
            true,
        );
        return;
    }

    if ctrl.prefs.launch_mode == LaunchMode::DirectOffline && !ctrl.require_offline_unlocked(webview)
    {
        return;
    }

    let active_dir = if ctrl.prefs.instance_flavor == InstanceFlavor::VulkanBeta {
        match runtimes::ensure_vulkan_instance_initialized(&ctrl.prefs) {
            Ok(d) => d,
            Err(e) => {
                Controller::push_toast(webview, &e, true);
                return;
            }
        }
    } else {
        ctrl.prefs.game_dir.clone()
    };

    let launcher_ver = parse_semver(LAUNCHER_VERSION).unwrap_or((1, 0, 4));
    let mod_up_to_date = installed_mod_version(&active_dir).is_some_and(|cur| cur >= launcher_ver);

    if !mod_up_to_date {
        ctrl.prelaunch_syncing = true;
        ctrl.launch_progress = LaunchProgressInfo {
            active: true,
            percent: 5,
            stage_index: 1,
            total_steps: 7,
            stage_title: ctrl
                .tr(
                    "Préparation du moteur MashClient",
                    "Preparing MashClient engine",
                )
                .to_owned(),
            detail: ctrl
                .tr(
                    "Synchronisation de purefps-*.jar...",
                    "Syncing purefps-*.jar...",
                )
                .to_owned(),
            elapsed_secs: 0,
            is_stalled: false,
            stall_reason: None,
            recent_steps: vec![ctrl
                .tr(
                    "[MOD] Vérification du mod MashClient...",
                    "[MOD] Checking MashClient mod...",
                )
                .to_owned()],
        };
        ctrl.push_launch_progress(webview);
        Controller::push_toast(
            webview,
            ctrl.tr(
                "Préparation du moteur MashClient...",
                "Preparing MashClient engine...",
            ),
            false,
        );
        let prefs_clone = ctrl.prefs.clone();
        let p = proxy.clone();
        std::thread::spawn(move || {
            let _ = runner::sync_pureclient_jar(&active_dir);
            auto_fetch_mod_jar_if_needed(&prefs_clone, &active_dir, &p);
            let _ = p.send_event(AppEvent::PreLaunchModSynced);
        });
    } else {
        begin_singularity_launch_now(ctrl, window, webview, proxy);
    }
}

fn apply_hud_positions_map(
    modules_json: &mut serde_json::Value,
    positions: &std::collections::BTreeMap<String, [f32; 2]>,
) {
    let Some(mods_map) = ensure_modules_map(modules_json) else {
        return;
    };

    for (mod_id, [x, y]) in positions {
        if !x.is_finite() || !y.is_finite() {
            continue;
        }
        if let Some(m) = ensure_child_object(mods_map, mod_id) {
            let rx = (x.clamp(-10_000.0, 10_000.0) * 10.0).round() / 10.0;
            let ry = (y.clamp(-10_000.0, 10_000.0) * 10.0).round() / 10.0;
            m.insert("x".to_owned(), json!(rx));
            m.insert("y".to_owned(), json!(ry));
        }
    }
}

/// Résultat d'exécution d'une commande IPC.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum IpcOutcome {
    Continue,
    ExitApp,
}

/// Contexte mutable partagé par tous les handlers IPC spécialisés.
struct IpcContext<'a> {
    ctrl: &'a mut Controller,
    window: &'a Window,
    webview: &'a wry::WebView,
    tray: &'a SystemTray,
    single_instance: &'a mut SingleInstanceGuard,
    proxy: &'a EventLoopProxy<AppEvent>,
}

impl IpcContext<'_> {
    // -- Window & Lifecycle ---------------------------------------------------

    fn on_ui_ready(&mut self) -> IpcOutcome {
        self.ctrl.hydrate_skin_heads_from_disk();
        self.ctrl.push_full_state(self.webview);
        self.ctrl.push_launch_progress(self.webview);
        self.ctrl.music_bridge.start_if_enabled();
        self.ctrl.music_state = self.ctrl.music_bridge.current_snapshot();
        self.ctrl.push_music_state(self.webview);
        self.ctrl.schedule_skin_head_fetches(self.proxy, None);
        if let Some(prev_hang) = self.ctrl.pending_prev_hang.take() {
            Controller::push_crash(self.webview, &prev_hang);
        }
        if !self.ctrl.startup_update_checked {
            self.ctrl.startup_update_checked = true;
            if self.ctrl.prefs.auto_update_check {
                self.ctrl.spawn_update_check(false, self.webview, self.proxy);
            }
        }
        IpcOutcome::Continue
    }

    fn on_drag_window(&mut self) -> IpcOutcome {
        if !self.ctrl.curtain_active {
            let _ = self.window.drag_window();
        }
        IpcOutcome::Continue
    }

    fn on_minimize(&mut self) -> IpcOutcome {
        if self.ctrl.game_running {
            self.ctrl
                .suspend_to_system_tray(self.window, self.webview, self.tray, true);
        } else if !self.ctrl.curtain_active {
            self.window.set_minimized(true);
        }
        IpcOutcome::Continue
    }

    fn on_minimize_to_tray(&mut self) -> IpcOutcome {
        let in_game = self.ctrl.game_running;
        self.ctrl
            .suspend_to_system_tray(self.window, self.webview, self.tray, in_game);
        IpcOutcome::Continue
    }

    fn on_toggle_maximize(&mut self) -> IpcOutcome {
        if !self.ctrl.curtain_active {
            self.window.set_maximized(!self.window.is_maximized());
        }
        IpcOutcome::Continue
    }

    fn on_close(&mut self) -> IpcOutcome {
        if self.ctrl.game_running {
            // Le launcher surveille la partie (plantages, réglages) : il reste disponible près de l'horloge.
            return self.on_minimize_to_tray();
        }
        self.ctrl.cancel_pending_launch();
        self.ctrl.auth_cancel.store(true, Ordering::Release);
        IpcOutcome::ExitApp
    }

    // -- Profiles -------------------------------------------------------------

    fn on_set_profile(&mut self, profile: String) -> IpcOutcome {
        let target = PureProfile::from_id(&profile);
        self.ctrl.settings.apply_profile(target);
        self.ctrl.active_custom_profile_id = None;
        sync_pure_settings_to_modules_json(&self.ctrl.settings, &mut self.ctrl.modules_json);
        if !self.ctrl.game_running {
            let dir = self.ctrl.active_game_dir();
            self.ctrl.settings.apply_profile_to_options_txt(&dir);
        }
        if let Err(e) = self.ctrl.save_active_configs() {
            Controller::push_toast(self.webview, &e, true);
        } else {
            let prof_label = target.id().to_uppercase();
            let msg = if self.ctrl.is_fr() {
                format!(
                    "Profil '{prof_label}' appliqué{}.",
                    match (self.ctrl.game_running, target) {
                        (true, _) => " (réglages graphiques : à changer aussi dans le jeu)",
                        (_, PureProfile::Fps) => {
                            " : distance de rendu 8 max, graphismes rapides, FPS illimités"
                        }
                        _ => "",
                    }
                )
            } else {
                format!(
                    "Profile '{prof_label}' applied{}.",
                    match (self.ctrl.game_running, target) {
                        (true, _) => " (change the graphics settings in game too)",
                        (_, PureProfile::Fps) => {
                            ": render distance 8 max, fast graphics, unlimited FPS"
                        }
                        _ => "",
                    }
                )
            };
            Controller::push_toast(self.webview, &msg, false);
        }
        self.ctrl.push_full_state(self.webview);
        IpcOutcome::Continue
    }

    fn on_save_custom_profile(&mut self, name: String) -> IpcOutcome {
        match save_custom_profile_entry(&name, &self.ctrl.settings, &self.ctrl.modules_json) {
            Ok(saved) => {
                self.ctrl.settings.active_profile = PureProfile::Custom;
                self.ctrl.active_custom_profile_id = Some(saved.id);
                self.ctrl.refresh_custom_profiles_cache();
                let _ = self.ctrl.save_active_configs();
                let msg = if self.ctrl.is_fr() {
                    format!("Profil '{}' enregistré.", saved.name)
                } else {
                    format!("Profile '{}' saved.", saved.name)
                };
                Controller::push_toast(self.webview, &msg, false);
                self.ctrl.push_full_state(self.webview);
            }
            Err(e) => Controller::push_toast(self.webview, &e, true),
        }
        IpcOutcome::Continue
    }

    fn on_apply_custom_profile(&mut self, id: String) -> IpcOutcome {
        if let Some(found) = load_custom_profiles().into_iter().find(|p| p.id == id) {
            self.ctrl
                .activate_custom_profile(found, false, "appliqué", "applied", self.webview);
        }
        IpcOutcome::Continue
    }

    fn on_delete_custom_profile(&mut self, id: String) -> IpcOutcome {
        if let Err(e) = delete_custom_profile_entry(&id) {
            Controller::push_toast(self.webview, &e, true);
        } else {
            if self.ctrl.active_custom_profile_id.as_deref() == Some(id.as_str()) {
                self.ctrl.active_custom_profile_id = None;
            }
            self.ctrl.refresh_custom_profiles_cache();
            Controller::push_toast(
                self.webview,
                self.ctrl
                    .tr("Profil personnalisé supprimé.", "Custom profile deleted."),
                false,
            );
            self.ctrl.push_full_state(self.webview);
        }
        IpcOutcome::Continue
    }

    fn on_export_profile_json(&mut self, id: Option<String>) -> IpcOutcome {
        let Some(dlg_guard) = AtomicFlagGuard::try_acquire(&self.ctrl.dialog_open) else {
            return IpcOutcome::Continue;
        };
        let is_fr = self.ctrl.is_fr();
        let default_profile_stem = if is_fr {
            "MashClient_Profil"
        } else {
            "MashClient_Profile"
        };
        let (prof_name, prof_settings, prof_modules) = if let Some(target_id) = id {
            if let Some(p) = load_custom_profiles().into_iter().find(|x| x.id == target_id) {
                (p.name, p.settings, p.modules)
            } else {
                (
                    default_profile_stem.to_owned(),
                    self.ctrl.settings.clone(),
                    self.ctrl.modules_json.clone(),
                )
            }
        } else {
            let current_name = self
                .ctrl
                .active_custom_profile_id
                .as_ref()
                .and_then(|cid| {
                    self.ctrl
                        .custom_profiles
                        .iter()
                        .find(|p| &p.id == cid)
                        .map(|p| p.name.clone())
                })
                .unwrap_or_else(|| format!("MashClient_{}", self.ctrl.settings.active_profile.id()));
            (
                current_name,
                self.ctrl.settings.clone(),
                self.ctrl.modules_json.clone(),
            )
        };
        let clean_stem: String = prof_name
            .chars()
            .map(|c| {
                if c.is_ascii_alphanumeric() || c == '-' || c == '_' {
                    c
                } else {
                    '_'
                }
            })
            .take(80)
            .collect();
        let clean_stem = clean_stem.trim_matches('_');
        let suggested_file = format!(
            "{}.json",
            if clean_stem.is_empty() {
                default_profile_stem
            } else {
                clean_stem
            }
        );
        let p = self.proxy.clone();
        std::thread::spawn(move || {
            let _guard = dlg_guard;
            if let Some(dest) = platform::pick_save_json_dialog(&suggested_file) {
                let (message, is_error) = match export_profile_bundle_to_path(
                    &dest,
                    &prof_name,
                    &prof_settings,
                    &prof_modules,
                ) {
                    Ok(()) => (
                        if is_fr {
                            format!("Profil exporté : {}", dest.display())
                        } else {
                            format!("Profile exported: {}", dest.display())
                        },
                        false,
                    ),
                    Err(e) => (e, true),
                };
                let _ = p.send_event(AppEvent::Toast { message, is_error });
            }
        });
        IpcOutcome::Continue
    }

    fn on_import_profile_json(&mut self) -> IpcOutcome {
        let Some(dlg_guard) = AtomicFlagGuard::try_acquire(&self.ctrl.dialog_open) else {
            return IpcOutcome::Continue;
        };
        let p = self.proxy.clone();
        std::thread::spawn(move || {
            let _guard = dlg_guard;
            if let Some(src) = platform::pick_open_json_dialog() {
                let _ = p.send_event(AppEvent::ProfileImported(
                    import_profile_bundle_from_path(&src),
                ));
            }
        });
        IpcOutcome::Continue
    }

    // -- Settings, Modules & HUD ----------------------------------------------

    fn on_set_setting(&mut self, key: String, value: serde_json::Value) -> IpcOutcome {
        if key == "apply_global_hud_style_all" {
            let mut hud_ids: Vec<&str> = Vec::new();
            if let Some(arr) = value.as_array() {
                for item in arr.iter().take(events::MAX_HUD_LAYOUT_ENTRIES) {
                    if let Some(s) = item.as_str() {
                        let trimmed = s.trim();
                        if trimmed.starts_with("hud_")
                            && trimmed.len() <= events::MAX_IPC_ID_LEN
                            && !trimmed.chars().any(char::is_control)
                        {
                            hud_ids.push(trimmed);
                        }
                    }
                }
            }
            apply_global_hud_style_to_all_modules(
                &mut self.ctrl.settings,
                &mut self.ctrl.modules_json,
                &hud_ids,
            );
            if let Err(e) = self.ctrl.save_active_configs() {
                Controller::push_toast(self.webview, &e, true);
            } else {
                Controller::push_toast(
                    self.webview,
                    self.ctrl.tr(
                        "Style visuel global appliqué à tous les modules HUD.",
                        "Global visual style applied to all HUD modules.",
                    ),
                    false,
                );
            }
            self.ctrl.push_full_state(self.webview);
            return IpcOutcome::Continue;
        }
        if self.ctrl.settings.set_field(&key, &value) {
            if key == "language" {
                self.ctrl.prefs.language = self.ctrl.settings.language.clone();
                let _ = save_launcher_prefs(&self.ctrl.prefs);
                platform::ui::set_ui_language(&self.ctrl.prefs.language);
                self.tray.set_language(&self.ctrl.prefs.language);
            }
            if matches!(
                key.as_str(),
                "display_mode" | "borderless_fullscreen" | "borderless_dwm_safe"
            ) {
                self.ctrl.prefs.display_mode = self.ctrl.settings.display_mode.clone();
                self.ctrl.prefs.borderless_dwm_safe = self.ctrl.settings.borderless_dwm_safe;
                let _ = save_launcher_prefs(&self.ctrl.prefs);
                if matches!(key.as_str(), "display_mode" | "borderless_fullscreen") {
                    self.ctrl
                        .settings
                        .sync_options_txt_fullscreen(&self.ctrl.active_game_dir());
                }
            }
            if self.ctrl.settings.active_profile == PureProfile::Custom {
                self.ctrl.active_custom_profile_id = None;
            }
            sync_pure_settings_to_modules_json(&self.ctrl.settings, &mut self.ctrl.modules_json);
            let _ = self.ctrl.save_active_configs();
            self.ctrl.push_full_state(self.webview);
        }
        IpcOutcome::Continue
    }

    fn on_save_module_entry(
        &mut self,
        mod_id: String,
        entry: serde_json::Value,
        setting_key: Option<String>,
    ) -> IpcOutcome {
        self.ctrl.apply_module_update(
            self.webview,
            &mod_id,
            &entry,
            setting_key.as_deref(),
            false,
            None,
        );
        IpcOutcome::Continue
    }

    fn on_reset_module_entry(
        &mut self,
        mod_id: String,
        default_entry: serde_json::Value,
        setting_key: Option<String>,
    ) -> IpcOutcome {
        let toast = self.ctrl.tr(
            "Réglages du module réinitialisés.",
            "Module settings reset.",
        );
        self.ctrl.apply_module_update(
            self.webview,
            &mod_id,
            &default_entry,
            setting_key.as_deref(),
            true,
            Some(toast),
        );
        IpcOutcome::Continue
    }

    fn on_save_hud_layout(
        &mut self,
        positions: std::collections::BTreeMap<String, [f32; 2]>,
    ) -> IpcOutcome {
        self.ctrl.apply_hud_layout(self.webview, &positions, None);
        IpcOutcome::Continue
    }

    fn on_reset_hud_layout(
        &mut self,
        defaults: std::collections::BTreeMap<String, [f32; 2]>,
    ) -> IpcOutcome {
        let toast = self.ctrl.tr(
            "Positions du HUD réinitialisées.",
            "HUD positions reset.",
        );
        self.ctrl
            .apply_hud_layout(self.webview, &defaults, Some(toast));
        IpcOutcome::Continue
    }

    // -- Third-Party Mods -----------------------------------------------------

    fn on_refresh_mods_list(&mut self) -> IpcOutcome {
        self.ctrl.installed_mods = mods_manager::list_installed_mods(&self.ctrl.active_game_dir());
        self.ctrl.push_full_state(self.webview);
        IpcOutcome::Continue
    }

    fn on_import_mods_dialog(&mut self) -> IpcOutcome {
        let Some(dlg_guard) = AtomicFlagGuard::try_acquire(&self.ctrl.dialog_open) else {
            return IpcOutcome::Continue;
        };
        let active_dir = self.ctrl.active_game_dir();
        let p = self.proxy.clone();
        std::thread::spawn(move || {
            let _guard = dlg_guard;
            let picked = platform::pick_jar_files_dialog();
            if !picked.is_empty() {
                let res = mods_manager::import_mod_jars(&active_dir, &picked);
                let _ = p.send_event(AppEvent::ModsImported(res));
            }
        });
        IpcOutcome::Continue
    }

    fn on_toggle_third_party_mod(&mut self, file_name: String) -> IpcOutcome {
        let active_dir = self.ctrl.active_game_dir();
        match mods_manager::toggle_mod_file(&active_dir, &file_name) {
            Ok((_, now_enabled)) => {
                self.ctrl.installed_mods = mods_manager::list_installed_mods(&active_dir);
                let msg = if now_enabled {
                    self.ctrl.tr("Mod activé.", "Mod enabled.")
                } else {
                    self.ctrl.tr("Mod désactivé.", "Mod disabled.")
                };
                Controller::push_toast(self.webview, msg, false);
                self.ctrl.push_full_state(self.webview);
            }
            Err(e) => Controller::push_toast(self.webview, &e, true),
        }
        IpcOutcome::Continue
    }

    fn on_delete_third_party_mod(&mut self, file_name: String) -> IpcOutcome {
        let active_dir = self.ctrl.active_game_dir();
        match mods_manager::delete_mod_file(&active_dir, &file_name) {
            Ok(()) => {
                self.ctrl.installed_mods = mods_manager::list_installed_mods(&active_dir);
                Controller::push_toast(
                    self.webview,
                    self.ctrl.tr(
                        "Mod supprimé du dossier mods/.",
                        "Mod removed from mods/ folder.",
                    ),
                    false,
                );
                self.ctrl.push_full_state(self.webview);
            }
            Err(e) => Controller::push_toast(self.webview, &e, true),
        }
        IpcOutcome::Continue
    }

    fn on_open_mods_folder(&mut self) -> IpcOutcome {
        let mods_dir = Path::new(&self.ctrl.active_game_dir()).join("mods");
        let _ = std::fs::create_dir_all(&mods_dir);
        let explorer = platform::windows_system_exe("explorer.exe");
        let _ = Command::new(&explorer).arg(mods_dir).spawn();
        IpcOutcome::Continue
    }

    // -- Diagnostics & Crash Recovery -----------------------------------------

    fn on_open_crash_report(&mut self, path: String) -> IpcOutcome {
        if let Some(safe_path) = is_safe_crash_report_path(&path, &self.ctrl.active_game_dir()) {
            let launch_path = platform::strip_windows_verbatim_prefix(&safe_path);
            let notepad = platform::windows_system_exe(r"System32\notepad.exe");
            if Command::new(&notepad).arg(&launch_path).spawn().is_err() {
                let explorer = platform::windows_system_exe("explorer.exe");
                let _ = Command::new(&explorer)
                    .arg(format!("/select,{}", launch_path.display()))
                    .spawn();
            }
        } else {
            Controller::push_toast(
                self.webview,
                self.ctrl.tr(
                    "Chemin de rapport de crash refusé par sécurité.",
                    "Crash report path rejected for security.",
                ),
                true,
            );
        }
        IpcOutcome::Continue
    }

    fn on_force_kill_game(&mut self) -> IpcOutcome {
        let pid = self.ctrl.active_game_pid.swap(0, Ordering::AcqRel);
        let killed = pid != 0 && platform::terminate_pid_forcefully(pid);
        self.ctrl.game_running = false;
        self.ctrl
            .restore_normal_window(self.window, self.webview, self.tray);
        if killed {
            let msg = if self.ctrl.is_fr() {
                format!("Processus Minecraft (PID {pid}) arrêté de force.")
            } else {
                format!("Minecraft process (PID {pid}) force-terminated.")
            };
            Controller::push_toast(self.webview, &msg, false);
        } else {
            Controller::push_toast(
                self.webview,
                self.ctrl.tr(
                    "Aucun processus Minecraft actif à arrêter.",
                    "No active Minecraft process to terminate.",
                ),
                false,
            );
        }
        IpcOutcome::Continue
    }

    fn on_request_hang_diagnostic(&mut self) -> IpcOutcome {
        if self.ctrl.active_game_pid.load(Ordering::Relaxed) != 0 {
            self.ctrl.manual_diag_flag.store(true, Ordering::Release);
            Controller::push_toast(
                self.webview,
                self.ctrl.tr(
                    "Collecte du diagnostic détaillé en cours...",
                    "Collecting detailed diagnostic...",
                ),
                false,
            );
            return IpcOutcome::Continue;
        }
        let stage = self.ctrl.launch_progress.stage_title.clone();
        let detail = self.ctrl.launch_progress.detail.clone();
        let env_lines = self.ctrl.collect_env_diagnostic_lines();
        let steps = self
            .ctrl
            .launch_progress
            .recent_steps
            .iter()
            .enumerate()
            .map(|(i, s)| runner::DiagnosticItem {
                time: format!("#{:02}", i + 1),
                level: "info".to_owned(),
                stage: "LAUNCH".to_owned(),
                message: s.clone(),
            })
            .collect();
        let loc = if detail.is_empty() {
            stage.clone()
        } else {
            format!("{stage} → {detail}")
        };
        let is_fr = self.ctrl.is_fr();
        self.ctrl
            .restore_normal_window(self.window, self.webview, self.tray);
        Controller::push_crash(
            self.webview,
            &CrashReportInfo {
                title: if is_fr {
                    "Diagnostic de lancement"
                } else {
                    "Launch Diagnostic"
                }
                .to_owned(),
                summary: if is_fr {
                    format!("Étape en cours au moment du diagnostic : {loc}")
                } else {
                    format!("Active step during diagnostic: {loc}")
                },
                details: if is_fr {
                    format!(
                        "Étape : {stage}\nDétail : {detail}\n\n{}",
                        env_lines.join("\n")
                    )
                } else {
                    format!(
                        "Stage: {stage}\nDetail: {detail}\n\n{}",
                        env_lines.join("\n")
                    )
                },
                exit_code: None,
                report_path: None,
                suspected_mod_file: None,
                is_not_responding: true,
                crash_location: Some(loc),
                environment_lines: env_lines,
                diagnostic_steps: steps,
                thread_stack_lines: Vec::new(),
                can_force_kill: false,
            },
        );
        IpcOutcome::Continue
    }

    // -- Runtime & Launcher Preferences ---------------------------------------

    fn on_set_instance_flavor(&mut self, flavor: InstanceFlavor) -> IpcOutcome {
        if self.ctrl.prefs.instance_flavor == flavor {
            return IpcOutcome::Continue;
        }
        if self.ctrl.is_session_busy() {
            Controller::push_toast(
                self.webview,
                self.ctrl.tr(
                    "Impossible de changer d'instance pendant un lancement ou une session active.",
                    "Cannot switch instance while a launch or game session is active.",
                ),
                true,
            );
            self.ctrl.push_full_state(self.webview);
            return IpcOutcome::Continue;
        }
        self.ctrl.prefs.instance_flavor = flavor;
        let _ = save_launcher_prefs(&self.ctrl.prefs);
        self.ctrl.reload_active_instance_state();
        self.ctrl
            .music_bridge
            .set_game_dir(PathBuf::from(self.ctrl.active_game_dir()));
        let label = match flavor {
            InstanceFlavor::Standard => self.ctrl.tr(
                "Instance 1.8.9 PureFPS active.",
                "1.8.9 PureFPS Standard instance active.",
            ),
            InstanceFlavor::VulkanBeta => self.ctrl.tr(
                "Instance 1.8.9 PureFPS Vulkan (Bêta) active.",
                "1.8.9 PureFPS Vulkan (Beta) instance active.",
            ),
        };
        Controller::push_toast(self.webview, label, false);
        self.ctrl.push_full_state(self.webview);
        IpcOutcome::Continue
    }

    fn on_set_ram(&mut self, ram_mb: u32) -> IpcOutcome {
        self.ctrl.prefs.ram_mb = clamp_ram_mb(ram_mb);
        let _ = save_launcher_prefs(&self.ctrl.prefs);
        IpcOutcome::Continue
    }

    fn on_set_offline_name(&mut self, name: String) -> IpcOutcome {
        if !self.ctrl.require_offline_unlocked(self.webview) {
            return IpcOutcome::Continue;
        }
        let Some(clean) = sanitize_offline_username(&name) else {
            Controller::push_toast(
                self.webview,
                self.ctrl.tr(
                    "Pseudo hors-ligne invalide (lettres, chiffres et '_' uniquement).",
                    "Invalid offline username (letters, digits, and '_' only).",
                ),
                true,
            );
            return IpcOutcome::Continue;
        };
        self.ctrl.prefs.offline_username = clean;
        let _ = save_launcher_prefs(&self.ctrl.prefs);
        self.ctrl.push_full_state(self.webview);
        IpcOutcome::Continue
    }

    fn on_set_java_path(&mut self, path: String) -> IpcOutcome {
        match validate_java_executable_path(&path, self.ctrl.is_fr()) {
            Ok(valid_java) => {
                self.ctrl.prefs.java_path = valid_java;
                self.ctrl.refresh_java_probe();
                let _ = save_launcher_prefs(&self.ctrl.prefs);
                self.ctrl.push_full_state(self.webview);
            }
            Err(e) => Controller::push_toast(self.webview, &e, true),
        }
        IpcOutcome::Continue
    }

    fn on_install_temurin_java8(&mut self) -> IpcOutcome {
        if self.ctrl.java_installing {
            return IpcOutcome::Continue;
        }
        self.ctrl.java_installing = true;
        self.ctrl.push_full_state(self.webview);
        Controller::push_toast(
            self.webview,
            self.ctrl.tr(
                "Téléchargement d'Eclipse Temurin Java 8 64-bit...",
                "Downloading Eclipse Temurin Java 8 64-bit...",
            ),
            false,
        );
        let p = self.proxy.clone();
        std::thread::spawn(move || {
            let res = runtimes::install_temurin_jre8(&p);
            let _ = p.send_event(AppEvent::TemurinInstalled(res));
        });
        IpcOutcome::Continue
    }

    fn on_set_game_dir(&mut self, path: String) -> IpcOutcome {
        if self.ctrl.is_session_busy() {
            Controller::push_toast(
                self.webview,
                self.ctrl.tr(
                    "Impossible de modifier le dossier de jeu pendant un lancement ou une session active.",
                    "Cannot change game directory while a launch or game session is active.",
                ),
                true,
            );
            self.ctrl.push_full_state(self.webview);
            return IpcOutcome::Continue;
        }
        match validate_game_dir_path_localized(&path, self.ctrl.is_fr()) {
            Ok(valid_dir) => {
                let p = Path::new(&valid_dir);
                self.ctrl.prefs.libraries_dir = p.join("libraries").to_string_lossy().into_owned();
                self.ctrl.prefs.assets_dir = p.join("assets").to_string_lossy().into_owned();
                self.ctrl.prefs.game_dir = valid_dir;
                self.ctrl.prefs.game_dir_user_set = true;
                self.ctrl.reload_active_instance_state();
                self.ctrl
                    .music_bridge
                    .set_game_dir(PathBuf::from(self.ctrl.active_game_dir()));
                self.ctrl.skin_head_requested.clear();
                self.ctrl.hydrate_skin_heads_from_disk();
                let _ = save_launcher_prefs(&self.ctrl.prefs);
                self.ctrl.push_full_state(self.webview);
                self.ctrl.schedule_skin_head_fetches(self.proxy, None);
            }
            Err(e) => Controller::push_toast(self.webview, &e, true),
        }
        IpcOutcome::Continue
    }

    fn on_set_launch_mode(&mut self, mode: LaunchMode) -> IpcOutcome {
        if mode == LaunchMode::DirectOffline && !self.ctrl.require_offline_unlocked(self.webview) {
            self.ctrl.push_full_state(self.webview);
            return IpcOutcome::Continue;
        }
        self.ctrl.prefs.launch_mode = mode;
        let _ = save_launcher_prefs(&self.ctrl.prefs);
        self.ctrl.push_full_state(self.webview);
        IpcOutcome::Continue
    }

    fn on_set_language(&mut self, language: String) -> IpcOutcome {
        let norm = config::normalize_language(&language);
        let is_fr = norm == "fr";
        self.ctrl.prefs.language = norm.clone();
        self.ctrl.settings.language = norm;
        UI_IN_ENGLISH.store(!is_fr, Ordering::Relaxed);
        platform::ui::set_ui_language(&self.ctrl.prefs.language);
        self.tray.set_language(&self.ctrl.prefs.language);
        let _ = save_launcher_prefs(&self.ctrl.prefs);
        let _ = self.ctrl.save_active_configs();
        let msg = if is_fr {
            "Langue changée : Français"
        } else {
            "Language switched to English"
        };
        Controller::push_toast(self.webview, msg, false);
        self.ctrl.push_full_state(self.webview);
        IpcOutcome::Continue
    }

    fn on_set_theme(&mut self, theme: String) -> IpcOutcome {
        let Some(norm) = config::parse_ui_theme(&theme) else {
            Controller::push_toast(
                self.webview,
                self.ctrl
                    .tr("Thème d'interface invalide.", "Invalid UI theme."),
                true,
            );
            return IpcOutcome::Continue;
        };
        self.ctrl.settings.ui_theme = norm.to_owned();
        if let Err(e) = self.ctrl.save_active_configs() {
            Controller::push_toast(self.webview, &e, true);
        }
        self.ctrl.push_full_state(self.webview);
        IpcOutcome::Continue
    }

    fn on_set_display_mode(&mut self, mode: String) -> IpcOutcome {
        let norm = config::normalize_display_mode(&mode);
        self.ctrl.prefs.display_mode = norm.clone();
        self.ctrl.settings.display_mode = norm.clone();
        self.ctrl.settings.borderless_fullscreen = norm == "borderless";
        sync_pure_settings_to_modules_json(&self.ctrl.settings, &mut self.ctrl.modules_json);
        let _ = save_launcher_prefs(&self.ctrl.prefs);
        let _ = self.ctrl.save_active_configs();
        self.ctrl
            .settings
            .sync_options_txt_fullscreen(&self.ctrl.active_game_dir());
        self.ctrl.push_full_state(self.webview);
        IpcOutcome::Continue
    }

    fn on_set_borderless_dwm_safe(&mut self, enabled: bool) -> IpcOutcome {
        self.ctrl.prefs.borderless_dwm_safe = enabled;
        self.ctrl.settings.borderless_dwm_safe = enabled;
        sync_pure_settings_to_modules_json(&self.ctrl.settings, &mut self.ctrl.modules_json);
        let _ = save_launcher_prefs(&self.ctrl.prefs);
        let _ = self.ctrl.save_active_configs();
        self.ctrl.push_full_state(self.webview);
        IpcOutcome::Continue
    }

    // -- Quick Servers --------------------------------------------------------

    fn on_toggle_quick_hypixel(&mut self) -> IpcOutcome {
        self.ctrl.prefs.selected_server = if self
            .ctrl
            .prefs
            .selected_server
            .as_ref()
            .is_some_and(|s| s.id == "hypixel")
        {
            None
        } else {
            builtin_quick_servers().into_iter().next()
        };
        self.ctrl.prefs.quick_join_hypixel = false;
        let _ = save_launcher_prefs(&self.ctrl.prefs);
        self.ctrl.push_full_state(self.webview);
        IpcOutcome::Continue
    }

    fn on_select_quick_server(&mut self, server: Option<QuickServerEntry>) -> IpcOutcome {
        self.ctrl.prefs.selected_server = server
            .as_ref()
            .and_then(sanitize_quick_server_entry);
        self.ctrl.prefs.quick_join_hypixel = false;
        let _ = save_launcher_prefs(&self.ctrl.prefs);
        self.ctrl.push_full_state(self.webview);
        IpcOutcome::Continue
    }

    fn on_quick_connect_server(
        &mut self,
        id: String,
        name: String,
        address: String,
    ) -> IpcOutcome {
        let Some(clean_addr) = sanitize_server_address(&address) else {
            Controller::push_toast(
                self.webview,
                self.ctrl.tr(
                    "Adresse IP du serveur invalide.",
                    "Invalid server IP address.",
                ),
                true,
            );
            return IpcOutcome::Continue;
        };
        let clean_name = sanitize_server_name(&name, &clean_addr);
        self.ctrl.prefs.selected_server = Some(QuickServerEntry {
            id,
            name: clean_name,
            address: clean_addr,
        });
        self.ctrl.prefs.quick_join_hypixel = false;
        let _ = save_launcher_prefs(&self.ctrl.prefs);
        self.ctrl.push_full_state(self.webview);
        try_trigger_game_launch(self.ctrl, self.window, self.webview, self.proxy);
        IpcOutcome::Continue
    }

    fn on_add_custom_server(&mut self, name: String, address: String) -> IpcOutcome {
        if self.ctrl.prefs.custom_servers.len() >= MAX_CUSTOM_SERVERS {
            let msg = if self.ctrl.is_fr() {
                format!("Limite maximale de {MAX_CUSTOM_SERVERS} serveurs atteinte.")
            } else {
                format!("Maximum limit of {MAX_CUSTOM_SERVERS} custom servers reached.")
            };
            Controller::push_toast(self.webview, &msg, true);
            return IpcOutcome::Continue;
        }
        let Some(clean_addr) = sanitize_server_address(&address) else {
            Controller::push_toast(
                self.webview,
                self.ctrl.tr(
                    "Adresse IP du serveur invalide.",
                    "Invalid server IP address.",
                ),
                true,
            );
            return IpcOutcome::Continue;
        };
        let clean_name = sanitize_server_name(&name, &clean_addr);
        let slug: String = clean_addr
            .chars()
            .filter(|c| c.is_ascii_alphanumeric())
            .take(12)
            .map(|c| c.to_ascii_lowercase())
            .collect();
        let slug = if slug.is_empty() {
            "custom"
        } else {
            slug.as_str()
        };
        let ts_ms = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map(|d| d.as_millis())
            .unwrap_or(0);
        let mut seq: u64 = 1;
        let id = loop {
            let candidate = format!("srv_{slug}_{ts_ms}_{seq}");
            if !self
                .ctrl
                .prefs
                .custom_servers
                .iter()
                .any(|s| s.id == candidate)
            {
                break candidate;
            }
            seq = seq.saturating_add(1);
        };
        let toast_msg = if self.ctrl.is_fr() {
            format!("Serveur '{clean_name}' ajouté.")
        } else {
            format!("Server '{clean_name}' added.")
        };
        let entry = QuickServerEntry {
            id,
            name: clean_name,
            address: clean_addr,
        };
        self.ctrl.prefs.custom_servers.push(entry.clone());
        self.ctrl.prefs.selected_server = Some(entry);
        let _ = save_launcher_prefs(&self.ctrl.prefs);
        Controller::push_toast(self.webview, &toast_msg, false);
        self.ctrl.push_full_state(self.webview);
        IpcOutcome::Continue
    }

    fn on_remove_custom_server(&mut self, id: String) -> IpcOutcome {
        self.ctrl.prefs.custom_servers.retain(|s| s.id != id);
        if self
            .ctrl
            .prefs
            .selected_server
            .as_ref()
            .is_some_and(|s| s.id == id)
        {
            self.ctrl.prefs.selected_server = None;
        }
        let _ = save_launcher_prefs(&self.ctrl.prefs);
        self.ctrl.push_full_state(self.webview);
        IpcOutcome::Continue
    }

    // -- Microsoft Auth -------------------------------------------------------

    fn on_start_ms_login(&mut self) -> IpcOutcome {
        self.ctrl.auth_cancel.store(true, Ordering::Release);
        self.ctrl.auth_flow_id = self.ctrl.auth_flow_id.wrapping_add(1);
        let flow_id = self.ctrl.auth_flow_id;
        self.ctrl.auth_cancel = Arc::new(AtomicBool::new(false));
        let p = self.proxy.clone();
        Controller::push_toast(
            self.webview,
            self.ctrl.tr(
                "Génération du code de connexion Microsoft sécurisé...",
                "Generating secure Microsoft sign-in code...",
            ),
            false,
        );
        std::thread::spawn(move || {
            let result = start_device_code_flow();
            let _ = p.send_event(AppEvent::DeviceCodeStarted { flow_id, result });
        });
        IpcOutcome::Continue
    }

    fn on_cancel_ms_login(&mut self) -> IpcOutcome {
        self.ctrl.auth_cancel.store(true, Ordering::Release);
        self.ctrl.auth_flow_id = self.ctrl.auth_flow_id.wrapping_add(1);
        self.ctrl.active_challenge = None;
        self.ctrl.push_full_state(self.webview);
        IpcOutcome::Continue
    }

    fn on_open_ms_link(&mut self) -> IpcOutcome {
        let url = self
            .ctrl
            .active_challenge
            .as_ref()
            .map(|c| c.verification_uri.as_str())
            .unwrap_or("https://www.microsoft.com/link");
        open_verification_browser(url);
        IpcOutcome::Continue
    }

    fn on_copy_code(&mut self, code: String) -> IpcOutcome {
        copy_to_windows_clipboard(&code);
        IpcOutcome::Continue
    }

    fn on_refresh_ms(&mut self) -> IpcOutcome {
        if let Some(existing) = self.ctrl.account.clone() {
            let p = self.proxy.clone();
            Controller::push_toast(
                self.webview,
                self.ctrl.tr(
                    "Rafraîchissement de la session Microsoft...",
                    "Refreshing Microsoft session...",
                ),
                false,
            );
            std::thread::spawn(move || {
                let result = refresh_microsoft_session(&existing);
                let _ = p.send_event(AppEvent::AuthCompleted {
                    flow_id: None,
                    result,
                });
            });
        }
        IpcOutcome::Continue
    }

    fn on_switch_ms_account(&mut self, uuid: String) -> IpcOutcome {
        match switch_microsoft_account(&uuid) {
            Ok(switched) => {
                self.ctrl.refresh_accounts_cache();
                if self.ctrl.prefs.launch_mode == LaunchMode::DirectOffline {
                    self.ctrl.prefs.launch_mode = LaunchMode::DirectMicrosoft;
                    let _ = save_launcher_prefs(&self.ctrl.prefs);
                }
                let msg = if self.ctrl.is_fr() {
                    format!("Compte Microsoft actif : {}", switched.username)
                } else {
                    format!("Active Microsoft account: {}", switched.username)
                };
                Controller::push_toast(self.webview, &msg, false);
                self.ctrl.push_full_state(self.webview);
                self.ctrl.schedule_skin_head_fetches(self.proxy, None);
            }
            Err(e) => Controller::push_toast(self.webview, &e, true),
        }
        IpcOutcome::Continue
    }

    fn on_remove_ms_account(&mut self, uuid: String) -> IpcOutcome {
        match remove_microsoft_account(&uuid) {
            Ok(_) => {
                self.ctrl.refresh_accounts_cache();
                Controller::push_toast(
                    self.webview,
                    self.ctrl
                        .tr("Compte Microsoft retiré.", "Microsoft account removed."),
                    false,
                );
                self.ctrl.push_full_state(self.webview);
            }
            Err(e) => Controller::push_toast(self.webview, &e, true),
        }
        IpcOutcome::Continue
    }

    fn on_logout_ms(&mut self) -> IpcOutcome {
        clear_microsoft_account();
        self.ctrl.refresh_accounts_cache();
        Controller::push_toast(
            self.webview,
            self.ctrl.tr(
                "Compte Microsoft déconnecté.",
                "Microsoft account signed out.",
            ),
            false,
        );
        self.ctrl.push_full_state(self.webview);
        IpcOutcome::Continue
    }

    // -- Auto-Updater ---------------------------------------------------------

    fn on_check_updates(&mut self, manual: bool) -> IpcOutcome {
        self.ctrl.spawn_update_check(manual, self.webview, self.proxy);
        IpcOutcome::Continue
    }

    fn on_install_update(&mut self) -> IpcOutcome {
        if self.ctrl.update_view.status == "downloading"
            || self.ctrl.reject_while_session_busy(self.webview)
        {
            return IpcOutcome::Continue;
        }
        let Some(plan) = self.ctrl.pending_update.clone() else {
            Controller::push_toast(
                self.webview,
                self.ctrl
                    .tr("Aucune mise à jour en attente.", "No pending update."),
                false,
            );
            return IpcOutcome::Continue;
        };
        self.ctrl.update_view.status = "downloading".to_owned();
        self.ctrl.update_view.download_percent = 0;
        self.ctrl.update_view.message = if self.ctrl.is_fr() {
            format!("Téléchargement de MashClient v{}...", plan.version)
        } else {
            format!("Downloading MashClient v{}...", plan.version)
        };
        self.ctrl.push_full_state(self.webview);

        let game_dir = self.ctrl.active_game_dir();
        let p = self.proxy.clone();
        std::thread::spawn(move || {
            let res = download_and_install_update(&plan, &game_dir, &p);
            let _ = p.send_event(AppEvent::UpdateInstalled(res));
        });
        IpcOutcome::Continue
    }

    fn on_restart_launcher(&mut self) -> IpcOutcome {
        if self.ctrl.reject_while_session_busy(self.webview) {
            return IpcOutcome::Continue;
        }
        self.single_instance.release();
        match restart_launcher_process() {
            Ok(()) => {
                self.ctrl.auth_cancel.store(true, Ordering::Relaxed);
                IpcOutcome::ExitApp
            }
            Err(e) => {
                if let Some(reacquired) = SingleInstanceGuard::acquire(false) {
                    *self.single_instance = reacquired;
                }
                Controller::push_toast(self.webview, &e, true);
                IpcOutcome::Continue
            }
        }
    }

    fn on_set_auto_update(&mut self, enabled: bool) -> IpcOutcome {
        self.ctrl.prefs.auto_update_check = enabled;
        let _ = save_launcher_prefs(&self.ctrl.prefs);
        self.ctrl.push_full_state(self.webview);
        IpcOutcome::Continue
    }

    fn on_set_github_repo(&mut self, repo: String) -> IpcOutcome {
        match sanitize_repo(&repo) {
            Ok(clean_repo) => {
                self.ctrl.prefs.github_repo = clean_repo;
                let _ = save_launcher_prefs(&self.ctrl.prefs);
                self.ctrl.push_full_state(self.webview);
                self.ctrl.spawn_update_check(true, self.webview, self.proxy);
            }
            Err(e) => Controller::push_toast(self.webview, &e, true),
        }
        IpcOutcome::Continue
    }

    // -- Game Launch & Singularity Curtain ------------------------------------

    fn on_launch_game(&mut self) -> IpcOutcome {
        try_trigger_game_launch(self.ctrl, self.window, self.webview, self.proxy);
        IpcOutcome::Continue
    }

    fn on_plunge_darkness_reached(&mut self) -> IpcOutcome {
        self.ctrl.plunge_darkness_reached = true;
        self.ctrl
            .try_schedule_seamless_handoff(self.window, self.proxy);
        IpcOutcome::Continue
    }

    fn on_abort_launch_curtain(&mut self) -> IpcOutcome {
        self.ctrl.cancel_pending_launch();
        self.ctrl
            .restore_normal_window(self.window, self.webview, self.tray);
        IpcOutcome::Continue
    }

    // -- Music Module (Windows SMTC + LRCLIB) ---------------------------------

    fn on_music_toggle(&mut self, enabled: bool) -> IpcOutcome {
        self.ctrl.prefs.music_module_enabled = enabled;
        let _ = save_launcher_prefs(&self.ctrl.prefs);
        self.ctrl.music_state = self.ctrl.music_bridge.set_enabled(enabled);
        self.ctrl.push_full_state(self.webview);
        self.ctrl.push_music_state(self.webview);
        IpcOutcome::Continue
    }

    fn on_music_control(&mut self, action: String) -> IpcOutcome {
        if let Some(act) = music::MusicControlAction::parse(&action) {
            self.ctrl.music_bridge.send_control(act);
        }
        IpcOutcome::Continue
    }

    fn on_music_refresh(&mut self) -> IpcOutcome {
        self.ctrl.music_state = self.ctrl.music_bridge.current_snapshot();
        self.ctrl.push_music_state(self.webview);
        self.ctrl.music_bridge.request_poll();
        IpcOutcome::Continue
    }
}

/// Routeur IPC exhaustif et extensible : chaque variante validée d'`IpcCommand` est
/// acheminée vers son gestionnaire métier dédié sur `IpcContext`.
fn dispatch_ipc(cmd: IpcCommand, ctx: &mut IpcContext<'_>) -> IpcOutcome {
    ctx.ctrl.absorb_game_side_config_changes();
    match cmd {
        // Window & Lifecycle
        IpcCommand::UiReady => ctx.on_ui_ready(),
        IpcCommand::DragWindow => ctx.on_drag_window(),
        IpcCommand::Minimize => ctx.on_minimize(),
        IpcCommand::MinimizeToTray => ctx.on_minimize_to_tray(),
        IpcCommand::ToggleMaximize => ctx.on_toggle_maximize(),
        IpcCommand::Close => ctx.on_close(),

        // Profiles
        IpcCommand::SetProfile { profile } => ctx.on_set_profile(profile),
        IpcCommand::SaveCustomProfile { name } => ctx.on_save_custom_profile(name),
        IpcCommand::ApplyCustomProfile { id } => ctx.on_apply_custom_profile(id),
        IpcCommand::DeleteCustomProfile { id } => ctx.on_delete_custom_profile(id),
        IpcCommand::ExportProfileJson { id } => ctx.on_export_profile_json(id),
        IpcCommand::ImportProfileJson => ctx.on_import_profile_json(),

        // Settings, Modules & HUD
        IpcCommand::SetSetting { key, value } => ctx.on_set_setting(key, value),
        IpcCommand::SaveModuleEntry {
            mod_id,
            entry,
            setting_key,
        } => ctx.on_save_module_entry(mod_id, entry, setting_key),
        IpcCommand::ResetModuleEntry {
            mod_id,
            default_entry,
            setting_key,
        } => ctx.on_reset_module_entry(mod_id, default_entry, setting_key),
        IpcCommand::SaveHudLayout { positions } => ctx.on_save_hud_layout(positions),
        IpcCommand::ResetHudLayout { defaults } => ctx.on_reset_hud_layout(defaults),

        // Third-Party Mods
        IpcCommand::RefreshModsList => ctx.on_refresh_mods_list(),
        IpcCommand::ImportModsDialog => ctx.on_import_mods_dialog(),
        IpcCommand::ToggleThirdPartyMod { file_name } => ctx.on_toggle_third_party_mod(file_name),
        IpcCommand::DeleteThirdPartyMod { file_name } => ctx.on_delete_third_party_mod(file_name),
        IpcCommand::OpenModsFolder => ctx.on_open_mods_folder(),

        // Diagnostics & Crash Recovery
        IpcCommand::OpenCrashReport { path } => ctx.on_open_crash_report(path),
        IpcCommand::ForceKillGame => ctx.on_force_kill_game(),
        IpcCommand::RequestHangDiagnostic => ctx.on_request_hang_diagnostic(),

        // Runtime & Launcher Preferences
        IpcCommand::SetInstanceFlavor { flavor } => ctx.on_set_instance_flavor(flavor),
        IpcCommand::SetRam { ram_mb } => ctx.on_set_ram(ram_mb),
        IpcCommand::SetOfflineName { name } => ctx.on_set_offline_name(name),
        IpcCommand::SetJavaPath { path } => ctx.on_set_java_path(path),
        IpcCommand::InstallTemurinJava8 => ctx.on_install_temurin_java8(),
        IpcCommand::SetGameDir { path } => ctx.on_set_game_dir(path),
        IpcCommand::SetLaunchMode { mode } => ctx.on_set_launch_mode(mode),
        IpcCommand::SetLanguage { language } => ctx.on_set_language(language),
        IpcCommand::SetTheme { theme } => ctx.on_set_theme(theme),
        IpcCommand::SetDisplayMode { mode } => ctx.on_set_display_mode(mode),
        IpcCommand::SetBorderlessDwmSafe { enabled } => ctx.on_set_borderless_dwm_safe(enabled),

        // Quick Servers
        IpcCommand::ToggleQuickHypixel => ctx.on_toggle_quick_hypixel(),
        IpcCommand::SelectQuickServer { server } => ctx.on_select_quick_server(server),
        IpcCommand::QuickConnectServer { id, name, address } => {
            ctx.on_quick_connect_server(id, name, address)
        }
        IpcCommand::AddCustomServer { name, address } => ctx.on_add_custom_server(name, address),
        IpcCommand::RemoveCustomServer { id } => ctx.on_remove_custom_server(id),

        // Microsoft Auth
        IpcCommand::StartMsLogin => ctx.on_start_ms_login(),
        IpcCommand::CancelMsLogin => ctx.on_cancel_ms_login(),
        IpcCommand::OpenMsLink => ctx.on_open_ms_link(),
        IpcCommand::CopyCode { code } => ctx.on_copy_code(code),
        IpcCommand::RefreshMs => ctx.on_refresh_ms(),
        IpcCommand::SwitchMsAccount { uuid } => ctx.on_switch_ms_account(uuid),
        IpcCommand::RemoveMsAccount { uuid } => ctx.on_remove_ms_account(uuid),
        IpcCommand::LogoutMs => ctx.on_logout_ms(),

        // Auto-Updater
        IpcCommand::CheckUpdates { manual } => ctx.on_check_updates(manual),
        IpcCommand::InstallUpdate => ctx.on_install_update(),
        IpcCommand::RestartLauncher => ctx.on_restart_launcher(),
        IpcCommand::SetAutoUpdate { enabled } => ctx.on_set_auto_update(enabled),
        IpcCommand::SetGithubRepo { repo } => ctx.on_set_github_repo(repo),

        // Launch & Curtain
        IpcCommand::LaunchGame => ctx.on_launch_game(),
        IpcCommand::PlungeDarknessReached => ctx.on_plunge_darkness_reached(),
        IpcCommand::AbortLaunchCurtain => ctx.on_abort_launch_curtain(),

        // Music Module
        IpcCommand::MusicToggle { enabled } => ctx.on_music_toggle(enabled),
        IpcCommand::MusicControl { action } => ctx.on_music_control(action),
        IpcCommand::MusicRefresh => ctx.on_music_refresh(),
    }
}

fn is_trusted_webview_uri(uri: &str) -> bool {
    uri == "about:blank" || uri.starts_with("about:blank#") || uri.starts_with("data:text/html")
}

fn build_mash_webview(
    window: &Window,
    context: &mut wry::WebContext,
    proxy: &EventLoopProxy<AppEvent>,
) -> wry::Result<wry::WebView> {
    let ipc_proxy = proxy.clone();
    let builder = WebViewBuilder::new_with_web_context(context)
        .with_autoplay(true)
        .with_devtools(false)
        .with_background_color((0, 0, 0, 255))
        .with_html(UI_HTML)
        .with_navigation_handler(|uri| is_trusted_webview_uri(&uri))
        .with_new_window_req_handler(|_, _| wry::NewWindowResponse::Deny)
        .with_download_started_handler(|_, _| false)
        .with_ipc_handler(move |req: wry::http::Request<String>| {
            let (parts, body) = req.into_parts();
            let origin = parts.uri.to_string();
            let trusted_origin = origin.is_empty() || is_trusted_webview_uri(&origin);
            if !trusted_origin || body.len() > MAX_IPC_PAYLOAD_BYTES {
                return;
            }
            let _ = ipc_proxy.send_event(AppEvent::IpcRaw(body));
        });
    #[cfg(windows)]
    let builder = builder
        .with_default_context_menus(false)
        .with_browser_accelerator_keys(false);
    builder.build(window)
}

fn main() -> wry::Result<()> {
    // Active immédiatement la compatibilité DPI Per-Monitor V2 Windows 10/11 avant toute création de fenêtre
    platform::enable_process_dpi_awareness();

    // Mode headless QA (`--qa-launch`) : contourne SingleInstanceGuard et WebView2
    match runner::parse_qa_launch_args(std::env::args().skip(1)) {
        Ok(Some(opts)) => match runner::run_qa_headless_launch(opts) {
            Ok(code) => std::process::exit(code),
            Err(err) => {
                use std::io::Write;
                let _ = writeln!(std::io::stderr(), "QA launch error: {err}");
                let _ = std::io::stderr().flush();
                std::process::exit(1);
            }
        },
        Ok(None) => {}
        Err(err) => {
            use std::io::Write;
            let _ = writeln!(std::io::stderr(), "QA CLI error: {err}");
            let _ = std::io::stderr().flush();
            std::process::exit(1);
        }
    }

    // Mode profilage live (`--live-prof-launch`) : contourne SingleInstanceGuard et WebView2
    match runner::parse_live_prof_launch_args(std::env::args().skip(1)) {
        Ok(Some(args)) => {
            let code = runner::run_live_prof_launch(args);
            std::process::exit(code);
        }
        Ok(None) => {}
        Err(err) => {
            use std::io::Write;
            let _ = writeln!(std::io::stderr(), "[LIVE-PROF] CLI error: {err}");
            let _ = std::io::stderr().flush();
            std::process::exit(1);
        }
    }

    let after_update = std::env::args().any(|arg| arg == "--after-update");
    let Some(mut single_instance) = SingleInstanceGuard::acquire(after_update) else {
        // Une instance de MashClient est déjà ouverte en arrière-plan : elle a été réveillée et ramenée au premier plan.
        return Ok(());
    };

    cleanup_old_launcher_binary();

    #[cfg(not(debug_assertions))]
    std::env::set_var(
        "WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS",
        "--autoplay-policy=no-user-gesture-required",
    );
    #[cfg(debug_assertions)]
    if std::env::var_os("WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS").is_none() {
        std::env::set_var(
            "WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS",
            "--autoplay-policy=no-user-gesture-required",
        );
    }

    let event_loop = EventLoopBuilder::<AppEvent>::with_user_event().build();
    let proxy = event_loop.create_proxy();

    let ui_watchdog = UiHangWatchdog::start(proxy.clone());
    ui_watchdog.set_op("Initialisation du System Tray et de la fenêtre");

    let boot_prefs = config::load_launcher_prefs_readonly(&app_storage_dir());
    let boot_is_fr = boot_prefs.language == "fr";
    platform::ui::set_ui_language(&boot_prefs.language);

    let mut tray = SystemTray::new(proxy.clone());
    let win_icon = Icon::from_rgba(WINDOW_ICON_64_RGBA.to_vec(), 64, 64).ok();

    let window = match WindowBuilder::new()
        .with_title("MashClient")
        .with_window_icon(win_icon)
        .with_decorations(false)
        .with_visible(false)
        .with_inner_size(Size::Logical(LogicalSize::new(1240.0, 780.0)))
        .with_min_inner_size(Size::Logical(LogicalSize::new(1024.0, 680.0)))
        .build(&event_loop)
    {
        Ok(w) => w,
        Err(e) => {
            ui_watchdog.stop();
            tray.shutdown();
            platform::show_native_error_box(
                if boot_is_fr {
                    "MashClient — Erreur fenêtre"
                } else {
                    "MashClient — Window Error"
                },
                &if boot_is_fr {
                    format!("Impossible de créer la fenêtre principale de MashClient : {e}")
                } else {
                    format!("Failed to create the main MashClient window: {e}")
                },
            );
            return Ok(());
        }
    };

    platform::apply_window_win10_11_styling(platform::window_hwnd_bits(&window), false);

    ui_watchdog.set_op("Initialisation Microsoft Edge WebView2 (Windows 10/11)");
    let webview_data_dir = app_storage_dir().join("webview2-cache");
    let _ = std::fs::create_dir_all(&webview_data_dir);
    let mut context = wry::WebContext::new(Some(webview_data_dir));
    let mut fallback_context_holder: Option<wry::WebContext> = None;

    let webview = match build_mash_webview(&window, &mut context, &proxy) {
        Ok(wv) => wv,
        Err(first_err) => {
            // Repli Windows 10/11 dans le dossier utilisateur privé (%APPDATA%) plutôt que %TEMP% partagé
            let fallback_dir = app_storage_dir().join(format!(
                "webview2-cache-fallback-{}",
                std::process::id()
            ));
            let _ = std::fs::create_dir_all(&fallback_dir);
            let fallback_ctx =
                fallback_context_holder.insert(wry::WebContext::new(Some(fallback_dir)));
            match build_mash_webview(&window, fallback_ctx, &proxy) {
                Ok(wv) => wv,
                Err(second_err) => {
                    ui_watchdog.stop();
                    tray.shutdown();
                    let wv2_present = platform::is_webview2_runtime_installed();
                    let os_name = platform::detect_windows_version().display_name;
                    let msg = if !wv2_present {
                        if boot_is_fr {
                            format!(
                                "MashClient nécessite le composant Microsoft Edge WebView2 Runtime sur {os_name}.\n\n\
                                 Téléchargez et installez « Evergreen Standalone Installer (x64) » depuis :\n\
                                 https://developer.microsoft.com/microsoft-edge/webview2/\n\n\
                                 Détail technique : {first_err} / {second_err}"
                            )
                        } else {
                            format!(
                                "MashClient requires Microsoft Edge WebView2 Runtime on {os_name}.\n\n\
                                 Download and install the Evergreen Standalone Installer (x64) from:\n\
                                 https://developer.microsoft.com/microsoft-edge/webview2/\n\n\
                                 Technical details: {first_err} / {second_err}"
                            )
                        }
                    } else if boot_is_fr {
                        format!(
                            "Impossible d'initialiser l'interface WebView2 de MashClient sur {os_name}.\n\n\
                             Vérifiez qu'aucun antivirus ne bloque msedgewebview2.exe puis relancez.\n\n\
                             Détail technique : {first_err} / {second_err}"
                        )
                    } else {
                        format!(
                            "Failed to initialize the MashClient WebView2 interface on {os_name}.\n\n\
                             Ensure no antivirus blocks msedgewebview2.exe, then relaunch.\n\n\
                             Technical details: {first_err} / {second_err}"
                        )
                    };
                    platform::show_native_error_box(
                        if boot_is_fr {
                            "MashClient — Compatibilité Windows 10/11"
                        } else {
                            "MashClient — Windows 10/11 Compatibility"
                        },
                        &msg,
                    );
                    return Err(second_err);
                }
            }
        }
    };
    let _keep_fallback_ctx = &fallback_context_holder;

    ui_watchdog.set_op("Chargement de la configuration et des mods");
    let mut ctrl = Controller::new(proxy.clone());
    platform::ui::set_ui_language(&ctrl.prefs.language);
    tray.set_language(&ctrl.prefs.language);
    ui_watchdog.set_op("Boucle principale UI prête");

    window.set_visible(true);
    window.set_focus();

    #[derive(Clone, Copy)]
    struct UiTickState {
        stop: bool,
        idle: bool,
    }
    let tick_state = Arc::new((
        std::sync::Mutex::new(UiTickState {
            stop: false,
            idle: false,
        }),
        std::sync::Condvar::new(),
    ));
    {
        let p_tick = proxy.clone();
        let st_tick = Arc::clone(&tick_state);
        std::thread::spawn(move || {
            let (lock, cvar) = &*st_tick;
            let Ok(mut state) = lock.lock() else {
                return;
            };
            while !state.stop {
                // Réduit drastiquement les réveils en arrière-plan (jeu actif / tray : 2500 ms vs 250 ms)
                // tout en conservant un battement < UI_HANG_THRESHOLD_MS (6000 ms) pour UiHangWatchdog.
                let interval = if state.idle {
                    Duration::from_millis(2500)
                } else {
                    Duration::from_millis(250)
                };
                let (next_state, _) = match cvar.wait_timeout(state, interval) {
                    Ok(res) => res,
                    Err(_) => break,
                };
                state = next_state;
                if state.stop {
                    break;
                }
                drop(state);
                if p_tick.send_event(AppEvent::UiTick).is_err() {
                    break;
                }
                state = match lock.lock() {
                    Ok(g) => g,
                    Err(_) => break,
                };
            }
        });
    }

    event_loop.run(move |event, _, control_flow| {
        // Maintient `tray`, `single_instance` et `ui_watchdog` en vie pendant toute l'exécution de l'application
        ui_watchdog.heartbeat();
        *control_flow = ControlFlow::Wait;

        let set_tick_idle = |idle: bool| {
            let (lock, cvar) = &*tick_state;
            if let Ok(mut state) = lock.lock() {
                if state.idle != idle {
                    state.idle = idle;
                    if !idle {
                        cvar.notify_all();
                    }
                }
            }
        };

        let stop_tick_thread = || {
            let (lock, cvar) = &*tick_state;
            if let Ok(mut state) = lock.lock() {
                state.stop = true;
                cvar.notify_all();
            }
        };

        let request_exit = |ctrl: &Controller, cf: &mut ControlFlow| {
            stop_tick_thread();
            ui_watchdog.stop();
            ctrl.auth_cancel.store(true, Ordering::Release);
            ctrl.music_bridge.shutdown();
            *cf = ControlFlow::Exit;
        };

        match event {
            Event::LoopDestroyed => {
                stop_tick_thread();
                ui_watchdog.stop();
                ctrl.auth_cancel.store(true, Ordering::Release);
                ctrl.music_bridge.shutdown();
                tray.shutdown();
                single_instance.release();
            }
            Event::WindowEvent {
                event: WindowEvent::CloseRequested,
                ..
            } => {
                if ctrl.game_running {
                    ctrl.suspend_to_system_tray(&window, &webview, &tray, true);
                } else {
                    ctrl.cancel_pending_launch();
                    request_exit(&ctrl, control_flow);
                }
            }
            Event::WindowEvent {
                event: WindowEvent::Focused(false),
                ..
            } => {
                if ctrl.curtain_active {
                    window.set_always_on_top(false);
                }
            }
            Event::UserEvent(app_evt) => match app_evt {
                AppEvent::UiTick => {
                    ctrl.drain_ready_skin_heads(&webview);
                    if !ctrl.hidden_in_tray {
                        ctrl.flush_deferred_logs(&webview);
                    }
                }
                AppEvent::IpcRaw(raw) => match IpcCommand::parse_and_validate(&raw) {
                    Ok(cmd) => {
                        ui_watchdog.set_op(format!("IPC {}", cmd.name()));
                        let outcome = {
                            let mut ctx = IpcContext {
                                ctrl: &mut ctrl,
                                window: &window,
                                webview: &webview,
                                tray: &tray,
                                single_instance: &mut single_instance,
                                proxy: &proxy,
                            };
                            dispatch_ipc(cmd, &mut ctx)
                        };
                        if outcome == IpcOutcome::ExitApp {
                            request_exit(&ctrl, control_flow);
                        }
                        ui_watchdog.set_op("Boucle principale UI active");
                    }
                    Err(err) => {
                        let line = if ctrl.is_fr() {
                            format!("[IPC] Requête invalide ignorée : {err}")
                        } else {
                            format!("[IPC] Invalid request ignored: {err}")
                        };
                        ctrl.append_or_buffer_log(&webview, line);
                    }
                },
                AppEvent::PreLaunchModSynced => {
                    ctrl.prelaunch_syncing = false;
                    let active_dir = ctrl.active_game_dir();
                    ctrl.update_view.installed_jar_version =
                        installed_mod_version(&active_dir).map(format_semver);
                    ctrl.installed_mods = mods_manager::list_installed_mods(&active_dir);
                    ctrl.push_full_state(&webview);
                    if !ctrl.is_session_busy() && !ctrl.curtain_active {
                        begin_singularity_launch_now(&mut ctrl, &window, &webview, &proxy);
                    }
                }
                AppEvent::TemurinInstalled(res) => {
                    ctrl.java_installing = false;
                    match res {
                        Ok((javaw_path, label)) => {
                            ctrl.prefs.java_path = javaw_path;
                            ctrl.refresh_java_probe();
                            let _ = save_launcher_prefs(&ctrl.prefs);
                            let msg = if ctrl.is_fr() {
                                format!("{label} configuré automatiquement.")
                            } else {
                                format!("{label} configured automatically.")
                            };
                            Controller::push_toast(&webview, &msg, false);
                        }
                        Err(e) => Controller::push_toast(&webview, &e, true),
                    }
                    ctrl.push_full_state(&webview);
                }
                AppEvent::ModsImported(res) => match res {
                    Ok(count) => {
                        ctrl.installed_mods =
                            mods_manager::list_installed_mods(&ctrl.active_game_dir());
                        if count > 0 {
                            let msg = if ctrl.is_fr() {
                                format!("{count} mod(s) .jar importé(s).")
                            } else if count == 1 {
                                "1 .jar mod imported.".to_owned()
                            } else {
                                format!("{count} .jar mods imported.")
                            };
                            Controller::push_toast(&webview, &msg, false);
                        }
                        ctrl.push_full_state(&webview);
                    }
                    Err(e) => Controller::push_toast(&webview, &e, true),
                },
                AppEvent::ProfileImported(res) => match res {
                    Ok(imported) => {
                        ctrl.activate_custom_profile(
                            imported,
                            true,
                            "importé et activé",
                            "imported and activated",
                            &webview,
                        );
                    }
                    Err(e) => Controller::push_toast(&webview, &e, true),
                },
                AppEvent::DeviceCodeStarted { flow_id, result } => {
                    if flow_id != ctrl.auth_flow_id || ctrl.auth_cancel.load(Ordering::Acquire) {
                        return;
                    }
                    match result {
                        Ok(challenge) => {
                            copy_to_windows_clipboard(&challenge.user_code);
                            open_verification_browser(&challenge.verification_uri);
                            ctrl.active_challenge = Some(challenge.clone());
                            ctrl.push_full_state(&webview);

                            let cancel = Arc::clone(&ctrl.auth_cancel);
                            let p = proxy.clone();
                            std::thread::spawn(move || {
                                let poll_res = poll_device_code_until_complete(&challenge, &cancel);
                                let _ = p.send_event(AppEvent::AuthCompleted {
                                    flow_id: Some(flow_id),
                                    result: poll_res,
                                });
                            });
                        }
                        Err(e) => Controller::push_toast(&webview, &e, true),
                    }
                }
                AppEvent::AuthCompleted { flow_id, result } => {
                    if flow_id.is_some_and(|id| id != ctrl.auth_flow_id) {
                        return;
                    }
                    match result {
                        Ok(acc) => {
                            // Sans `flow_id`, c'est un simple rafraîchissement : un compte retiré entre-temps le reste.
                            let saved = if flow_id.is_some() {
                                save_microsoft_account(&acc).map(|()| true)
                            } else {
                                update_existing_microsoft_account(&acc)
                            };
                            match saved {
                                Ok(true) => {}
                                Ok(false) => return,
                                Err(e) => {
                                    ctrl.active_challenge = None;
                                    ctrl.push_full_state(&webview);
                                    Controller::push_toast(
                                        &webview,
                                        &format!("Compte Microsoft non enregistré : {e}"),
                                        true,
                                    );
                                    return;
                                }
                            }
                            ctrl.refresh_accounts_cache();
                            ctrl.active_challenge = None;
                            ctrl.prefs.launch_mode = LaunchMode::DirectMicrosoft;
                            let _ = save_launcher_prefs(&ctrl.prefs);
                            ctrl.push_full_state(&webview);
                            ctrl.schedule_skin_head_fetches(&proxy, Some(&acc.uuid));
                            let msg = if ctrl.is_fr() {
                                format!("Connecté à Microsoft : {}", acc.username)
                            } else {
                                format!("Signed in to Microsoft: {}", acc.username)
                            };
                            Controller::push_toast(&webview, &msg, false);
                        }
                        Err(e) => {
                            if flow_id.is_some() {
                                ctrl.active_challenge = None;
                                ctrl.push_full_state(&webview);
                            }
                            if !e.contains("annulée") && !e.to_ascii_lowercase().contains("cancel") {
                                Controller::push_toast(&webview, &e, true);
                            }
                        }
                    }
                }
                AppEvent::UpdateChecked { manual, result } => {
                    let is_fr = ctrl.is_fr();
                    match result {
                        Ok(UpdateCheckOutcome::UpToDate {
                            latest_version,
                            installed_jar,
                        }) => {
                            ctrl.pending_update = None;
                            ctrl.update_view.status = "up_to_date".to_owned();
                            ctrl.update_view.installed_jar_version = installed_jar;
                            ctrl.update_view.has_exe_update = false;
                            ctrl.update_view.has_jar_update = false;
                            ctrl.update_view.download_percent = 0;
                            ctrl.update_view.message = if is_fr {
                                format!("MashClient est à jour (v{latest_version}).")
                            } else {
                                format!("MashClient is up to date (v{latest_version}).")
                            };
                            ctrl.append_or_buffer_log(
                                &webview,
                                if is_fr {
                                    format!(
                                        "[Auto-Updater] À jour sur GitHub Releases (v{latest_version})."
                                    )
                                } else {
                                    format!(
                                        "[Auto-Updater] Up to date on GitHub Releases (v{latest_version})."
                                    )
                                },
                            );
                            if manual {
                                let msg = if is_fr {
                                    format!("MashClient v{latest_version} est déjà à jour.")
                                } else {
                                    format!("MashClient v{latest_version} is already up to date.")
                                };
                                Controller::push_toast(&webview, &msg, false);
                            }
                            ctrl.update_view.latest_version = Some(latest_version);
                        }
                        Ok(UpdateCheckOutcome::NoReleaseYet { repo }) => {
                            ctrl.pending_update = None;
                            ctrl.update_view.status = "no_release".to_owned();
                            ctrl.update_view.latest_version = None;
                            ctrl.update_view.has_exe_update = false;
                            ctrl.update_view.has_jar_update = false;
                            ctrl.update_view.download_percent = 0;
                            ctrl.update_view.message = if is_fr {
                                format!(
                                    "Aucune GitHub Release publiée sur {repo} pour l'instant."
                                )
                            } else {
                                format!("No GitHub Release published on {repo} yet.")
                            };
                            ctrl.append_or_buffer_log(
                                &webview,
                                if is_fr {
                                    format!(
                                        "[Auto-Updater] Dépôt {repo} joint (aucune Release publiée pour l'instant)."
                                    )
                                } else {
                                    format!(
                                        "[Auto-Updater] Reached repo {repo} (no Release published yet)."
                                    )
                                },
                            );
                            if manual {
                                let msg = if is_fr {
                                    format!(
                                        "Dépôt {repo} joint : aucune Release publiée pour l'instant."
                                    )
                                } else {
                                    format!("Reached repo {repo}: no Release published yet.")
                                };
                                Controller::push_toast(&webview, &msg, false);
                            }
                        }
                        Ok(UpdateCheckOutcome::Available(plan)) => {
                            let ver = &plan.version;
                            ctrl.update_view.status = "available".to_owned();
                            ctrl.update_view.latest_version = Some(ver.clone());
                            ctrl.update_view.release_notes =
                                (!plan.body.trim().is_empty()).then(|| plan.body.clone());
                            ctrl.update_view.has_exe_update = plan.exe_asset.is_some();
                            ctrl.update_view.has_jar_update = plan.jar_asset.is_some();
                            ctrl.update_view.download_percent = 0;
                            ctrl.update_view.message = if is_fr {
                                format!(
                                    "Nouvelle version v{ver} disponible sur GitHub Releases."
                                )
                            } else {
                                format!("New version v{ver} available on GitHub Releases.")
                            };
                            let log_msg = if is_fr {
                                format!("[Auto-Updater] Mise à jour disponible : v{ver}.")
                            } else {
                                format!("[Auto-Updater] Update available: v{ver}.")
                            };
                            let toast_msg = if is_fr {
                                format!("Mise à jour MashClient v{ver} disponible.")
                            } else {
                                format!("MashClient v{ver} update available.")
                            };
                            ctrl.pending_update = Some(plan);
                            ctrl.append_or_buffer_log(&webview, log_msg);
                            Controller::push_toast(&webview, &toast_msg, false);
                        }
                        Err(err_msg) => {
                            ctrl.update_view.status = "error".to_owned();
                            ctrl.append_or_buffer_log(
                                &webview,
                                if is_fr {
                                    format!("[Auto-Updater] Erreur : {err_msg}")
                                } else {
                                    format!("[Auto-Updater] Error: {err_msg}")
                                },
                            );
                            if manual {
                                Controller::push_toast(&webview, &err_msg, true);
                            }
                            ctrl.update_view.message = err_msg;
                        }
                    }
                    ctrl.push_full_state(&webview);
                }
                AppEvent::UpdateProgress { percent, message } => {
                    ctrl.update_view.status = "downloading".to_owned();
                    ctrl.update_view.download_percent = percent;
                    ctrl.update_view.message = message;
                    ctrl.push_full_state(&webview);
                }
                AppEvent::UpdateInstalled(res) => {
                    let is_fr = ctrl.is_fr();
                    match res {
                        Ok(outcome) => {
                            ctrl.pending_update = None;
                            ctrl.update_view.download_percent = 100;
                            let active_dir = ctrl.active_game_dir();
                            ctrl.update_view.installed_jar_version =
                                installed_mod_version(&active_dir).map(format_semver);
                            ctrl.installed_mods = mods_manager::list_installed_mods(&active_dir);
                            if let Some(ref jar_name) = outcome.jar_installed {
                                ctrl.append_or_buffer_log(
                                    &webview,
                                    if is_fr {
                                        format!(
                                            "[Auto-Updater] Archive {jar_name} déployée dans mods/."
                                        )
                                    } else {
                                        format!(
                                            "[Auto-Updater] Archive {jar_name} deployed to mods/."
                                        )
                                    },
                                );
                            }
                            if outcome.exe_staged_for_restart {
                                ctrl.update_view.status = "ready_restart".to_owned();
                                ctrl.update_view.message = if is_fr {
                                    format!(
                                        "Mise à jour v{} prête — relancez MashClient pour activer le nouvel exécutable.",
                                        outcome.version
                                    )
                                } else {
                                    format!(
                                        "Update v{} ready — restart MashClient to activate the new executable.",
                                        outcome.version
                                    )
                                };
                                let toast_msg = if is_fr {
                                    format!(
                                        "MashClient v{} installé. Cliquez sur Relancer.",
                                        outcome.version
                                    )
                                } else {
                                    format!(
                                        "MashClient v{} installed. Click Restart.",
                                        outcome.version
                                    )
                                };
                                Controller::push_toast(&webview, &toast_msg, false);
                            } else {
                                ctrl.update_view.status = "up_to_date".to_owned();
                                ctrl.update_view.has_jar_update = false;
                                ctrl.update_view.has_exe_update = false;
                                ctrl.update_view.message = if is_fr {
                                    format!(
                                        "Mod MashClient v{} installé dans mods/.",
                                        outcome.version
                                    )
                                } else {
                                    format!(
                                        "MashClient mod v{} installed in mods/.",
                                        outcome.version
                                    )
                                };
                                let toast_msg = if is_fr {
                                    format!(
                                        "Mod MashClient v{} mis à jour.",
                                        outcome.version
                                    )
                                } else {
                                    format!(
                                        "MashClient mod v{} updated.",
                                        outcome.version
                                    )
                                };
                                Controller::push_toast(&webview, &toast_msg, false);
                            }
                        }
                        Err(err_msg) => {
                            ctrl.update_view.status = "error".to_owned();
                            ctrl.append_or_buffer_log(
                                &webview,
                                if is_fr {
                                    format!("[Auto-Updater] Échec installation : {err_msg}")
                                } else {
                                    format!("[Auto-Updater] Install failed: {err_msg}")
                                },
                            );
                            Controller::push_toast(&webview, &err_msg, true);
                            ctrl.update_view.message = err_msg;
                        }
                    }
                    ctrl.push_full_state(&webview);
                }
                AppEvent::LaunchProgress(info) => {
                    ctrl.launch_progress = info;
                    ctrl.push_launch_progress(&webview);
                }
                AppEvent::GameRunning(running) => {
                    ctrl.game_running = running;
                    tray.set_game_running_mode(running);
                    if !running {
                        ctrl.launch_progress = LaunchProgressInfo::inactive();
                        ctrl.refresh_accounts_cache();
                        ctrl.pull_newer_watched_configs_and_reload();
                        platform::ui::set_ui_language(&ctrl.prefs.language);
                        tray.set_language(&ctrl.prefs.language);
                        if ctrl.curtain_active
                            || ctrl.hidden_in_tray
                            || window.is_minimized()
                            || !window.is_visible()
                        {
                            ctrl.restore_normal_window(&window, &webview, &tray);
                        } else {
                            Controller::set_webview_suspended(&webview, false);
                        }
                    }
                    ctrl.push_full_state(&webview);
                }
                AppEvent::GameCrashed(report) => {
                    ctrl.game_running = false;
                    ctrl.launch_progress = LaunchProgressInfo::inactive();
                    ctrl.refresh_accounts_cache();
                    ctrl.pull_newer_watched_configs_and_reload();
                    platform::ui::set_ui_language(&ctrl.prefs.language);
                    tray.set_language(&ctrl.prefs.language);
                    ctrl.restore_normal_window(&window, &webview, &tray);
                    ctrl.push_full_state(&webview);
                    Controller::push_log(
                        &webview,
                        &format!(
                            "[{}] {} : {}",
                            ctrl.tr("ERREUR", "ERROR"),
                            report.title,
                            report.summary
                        ),
                    );
                    Controller::push_crash(&webview, &report);
                }
                AppEvent::GameHangDetected(report) => {
                    ctrl.restore_normal_window(&window, &webview, &tray);
                    ctrl.push_full_state(&webview);
                    Controller::push_log(
                        &webview,
                        &format!("[NOT RESPONDING] {} : {}", report.title, report.summary),
                    );
                    Controller::push_crash(&webview, &report);
                }
                AppEvent::LauncherHangRecovered(report) => {
                    diagnostics::clear_pending_ui_hang_marker();
                    if ctrl.curtain_active || ctrl.hidden_in_tray {
                        ctrl.restore_normal_window(&window, &webview, &tray);
                    }
                    Controller::push_log(
                        &webview,
                        &format!("[UI-WATCHDOG] {} : {}", report.title, report.summary),
                    );
                    Controller::push_crash(&webview, &report);
                }
                AppEvent::MinecraftMenuReady => {
                    ctrl.mc_menu_ready = true;
                    ctrl.try_schedule_seamless_handoff(&window, &proxy);
                    if ctrl.curtain_active && !ctrl.handoff_dispatched {
                        let expected_id = ctrl.curtain_id;
                        let p_quick = proxy.clone();
                        std::thread::spawn(move || {
                            std::thread::sleep(Duration::from_millis(3200));
                            let _ = p_quick.send_event(AppEvent::CurtainSafetyTimeout(expected_id));
                        });
                    }
                }
                AppEvent::RevealMinecraftNow(id) => {
                    if ctrl.curtain_active && ctrl.curtain_id == id {
                        ctrl.dismiss_curtain_for_game(&window, &webview, &tray);
                    }
                }
                AppEvent::CurtainSafetyTimeout(id) => {
                    if ctrl.curtain_active && ctrl.curtain_id == id {
                        if ctrl.mc_menu_ready || platform::has_visible_lwjgl_window() {
                            ctrl.plunge_darkness_reached = true;
                            ctrl.mc_menu_ready = true;
                            if !ctrl.handoff_dispatched {
                                ctrl.try_schedule_seamless_handoff(&window, &proxy);
                            } else {
                                ctrl.dismiss_curtain_for_game(&window, &webview, &tray);
                            }
                        } else {
                            ctrl.restore_normal_window(&window, &webview, &tray);
                        }
                    }
                }
                AppEvent::LaunchAborted(err_msg) if err_msg == runner::LAUNCH_CANCELLED => {
                    ctrl.game_running = false;
                    ctrl.launch_progress = LaunchProgressInfo::inactive();
                    ctrl.push_launch_progress(&webview);
                    ctrl.push_full_state(&webview);
                    Controller::push_toast(
                        &webview,
                        ctrl.tr("Lancement annulé.", "Launch cancelled."),
                        false,
                    );
                }
                AppEvent::LaunchAborted(err_msg) => {
                    ctrl.game_running = false;
                    ctrl.launch_progress = LaunchProgressInfo::inactive();
                    ctrl.refresh_accounts_cache();
                    ctrl.restore_normal_window(&window, &webview, &tray);
                    ctrl.push_full_state(&webview);
                    let env_lines = ctrl.collect_env_diagnostic_lines();
                    Controller::push_log(
                        &webview,
                        &format!("[{}] {err_msg}", ctrl.tr("ERREUR", "ERROR")),
                    );
                    let crash_loc: String = err_msg.chars().take(160).collect();
                    Controller::push_crash(
                        &webview,
                        &CrashReportInfo {
                            title: ctrl
                                .tr(
                                    "Échec du lancement de Minecraft",
                                    "Minecraft Launch Aborted",
                                )
                                .to_owned(),
                            summary: err_msg.clone(),
                            details: err_msg.clone(),
                            exit_code: None,
                            report_path: None,
                            suspected_mod_file: None,
                            is_not_responding: false,
                            crash_location: Some(crash_loc),
                            environment_lines: env_lines,
                            diagnostic_steps: vec![runner::DiagnosticItem {
                                time: "+ABORT".to_owned(),
                                level: "error".to_owned(),
                                stage: "LAUNCH".to_owned(),
                                message: err_msg,
                            }],
                            thread_stack_lines: Vec::new(),
                            can_force_kill: false,
                        },
                    );
                }
                AppEvent::TrayRestore => {
                    ctrl.restore_normal_window(&window, &webview, &tray);
                }
                AppEvent::TrayQuit => request_exit(&ctrl, control_flow),
                AppEvent::LogLine(line) => {
                    ctrl.append_or_buffer_log(&webview, line);
                }
                AppEvent::Toast { message, is_error } => {
                    Controller::push_toast(&webview, &message, is_error);
                }
                AppEvent::MusicStateChanged(snapshot) => {
                    ctrl.music_state = snapshot;
                    ctrl.push_music_state(&webview);
                }
            },
            _ => {}
        }
        if *control_flow != ControlFlow::Exit {
            set_tick_idle(ctrl.hidden_in_tray || ctrl.game_running);
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_is_unc_or_control_path_rejects_mixed_slashes_and_controls() {
        assert!(is_unc_or_control_path(r"\\server\share"));
        assert!(is_unc_or_control_path("//server/share"));
        assert!(is_unc_or_control_path(r"\/server\share"));
        assert!(is_unc_or_control_path(r"/\server\share"));
        assert!(is_unc_or_control_path("C:\\test\nfoo"));
        assert!(is_unc_or_control_path("C:\\test\x7f"));
        assert!(!is_unc_or_control_path(r"C:\Users\Player\.PureFPS"));
        assert!(!is_unc_or_control_path("/home/player/.PureFPS"));
    }

    #[test]
    fn test_strip_windows_verbatim_prefix_only_strips_local_drives() {
        assert_eq!(
            platform::strip_windows_verbatim_prefix(Path::new(r"\\?\C:\Users\Test\crash.txt")),
            PathBuf::from(r"C:\Users\Test\crash.txt")
        );
        assert_eq!(
            platform::strip_windows_verbatim_prefix(Path::new(r"\\?\UNC\server\share\crash.txt")),
            PathBuf::from(r"\\?\UNC\server\share\crash.txt")
        );
        assert_eq!(
            platform::strip_windows_verbatim_prefix(Path::new("/tmp/crash.txt")),
            PathBuf::from("/tmp/crash.txt")
        );
    }

    #[test]
    fn test_validate_game_dir_path_blocks_system_subtrees() {
        assert!(validate_game_dir_path("/etc/passwd").is_err());
        assert!(validate_game_dir_path("/usr/local/bin").is_err());
        assert!(validate_game_dir_path(r"\/server\share").is_err());
        assert!(validate_game_dir_path("/tmp/ok/../escape").is_err());
        let valid_dir = std::env::temp_dir().join("mashclient_test_dir");
        assert!(validate_game_dir_path(&valid_dir.to_string_lossy()).is_ok());
    }

    #[test]
    fn test_apply_hud_positions_map_clamps_and_skips_non_finite() {
        let mut root = json!("not-an-object");
        let mut positions = std::collections::BTreeMap::new();
        positions.insert("fps".to_owned(), [12.34, 56.78]);
        positions.insert("overflow".to_owned(), [1e38_f32, -1e38_f32]);
        positions.insert("nan".to_owned(), [f32::NAN, 10.0]);
        positions.insert("inf".to_owned(), [f32::INFINITY, 10.0]);

        apply_hud_positions_map(&mut root, &positions);

        let mods = root.get("modules").and_then(|v| v.as_object()).unwrap();
        assert!(mods.get("nan").is_none());
        assert!(mods.get("inf").is_none());
        let ov = mods.get("overflow").and_then(|v| v.as_object()).unwrap();
        assert_eq!(ov.get("x").and_then(|v| v.as_f64()), Some(10_000.0));
        assert_eq!(ov.get("y").and_then(|v| v.as_f64()), Some(-10_000.0));
        let fps = mods.get("fps").and_then(|v| v.as_object()).unwrap();
        assert!((fps.get("x").and_then(|v| v.as_f64()).unwrap() - 12.3).abs() < 0.01);
        assert!((fps.get("y").and_then(|v| v.as_f64()).unwrap() - 56.8).abs() < 0.01);
    }

    #[test]
    fn test_merge_module_entry_handles_corrupt_root_without_panic() {
        let mut root = json!(12345);
        let merged = merge_module_entry(&mut root, "cps", &json!({"enabled": true}), false);
        assert_eq!(merged.get("enabled").and_then(|v| v.as_bool()), Some(true));
    }

    #[test]
    fn test_atomic_flag_guard_resets_on_drop() {
        let flag = Arc::new(AtomicBool::new(false));
        {
            let _guard = AtomicFlagGuard::try_acquire(&flag).expect("should acquire");
            assert!(flag.load(Ordering::Acquire));
            assert!(AtomicFlagGuard::try_acquire(&flag).is_none());
        }
        assert!(!flag.load(Ordering::Acquire));
    }

    #[test]
    fn test_build_webview_push_script_escapes_script_tag_and_line_separators() {
        let script = build_webview_push_script("{\"a\":\"</script>\u{2028}x\u{2029}\"}");
        assert_eq!(
            script,
            r#"if(window.__purePush)window.__purePush({"a":"<\/script>\u2028x\u2029"});"#
        );
    }

    #[test]
    fn test_ensure_modules_map_uses_current_package_version() {
        let mut root = json!(null);
        assert!(ensure_modules_map(&mut root).is_some());
        assert_eq!(
            root.get("version").and_then(|v| v.as_str()),
            Some(env!("CARGO_PKG_VERSION"))
        );
    }

    #[test]
    fn test_build_skin_head_ready_script_and_public_account_dto() {
        let valid_url = "data:image/png;base64,iVBORw0KGgo=";
        let script = build_skin_head_ready_script("069a79f444e94726a5befca90e38aaf5", valid_url)
            .expect("valid uuid + png data url must produce JS callback");
        assert_eq!(
            script,
            r#"if(window.onSkinHeadReady)window.onSkinHeadReady("069a79f444e94726a5befca90e38aaf5","data:image/png;base64,iVBORw0KGgo=");"#
        );

        // Reject any JS injection attempt in UUID or data URL
        assert!(build_skin_head_ready_script("abc');alert(1)//", valid_url).is_none());
        assert!(build_skin_head_ready_script("", valid_url).is_none());
        assert!(build_skin_head_ready_script(
            "069a79f444e94726a5befca90e38aaf5",
            "data:image/png;base64,AAAA');alert(1)//"
        )
        .is_none());
        assert!(build_skin_head_ready_script(
            "069a79f444e94726a5befca90e38aaf5",
            "data:image/svg+xml;base64,AAAA"
        )
        .is_none());
        assert!(build_skin_head_ready_script(
            "069a79f444e94726a5befca90e38aaf5",
            "https://evil.example/a.png"
        )
        .is_none());

        // PublicAccountView DTO serialization: omit when None, emit when Some
        let mut view = PublicAccountView {
            username: "Notch".to_owned(),
            uuid: "069a79f444e94726a5befca90e38aaf5".to_owned(),
            active: true,
            skin_head_data_url: None,
        };
        let without_skin = serde_json::to_value(&view).unwrap();
        assert!(without_skin.get("skin_head_data_url").is_none());
        view.skin_head_data_url = Some(valid_url.to_owned());
        let with_skin = serde_json::to_value(&view).unwrap();
        assert_eq!(
            with_skin.get("skin_head_data_url").and_then(|v| v.as_str()),
            Some(valid_url)
        );
    }

    #[test]
    fn test_webview_push_payload_music_state_wire_contract() {
        let snap = music::MusicStateSnapshot::idle(true, true);
        let val = serde_json::to_value(WebviewPushPayload::MusicState { data: &snap }).unwrap();
        assert_eq!(val["kind"], "music_state");
        assert_eq!(val["data"]["enabled"], true);
        assert_eq!(val["data"]["available"], true);
        assert_eq!(val["data"]["status"], "idle");
        assert_eq!(val["data"]["source"], "none");
        assert_eq!(val["data"]["lyrics_status"], "idle");
    }
}
