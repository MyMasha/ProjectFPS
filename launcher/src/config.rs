//! Configuration unifiée MashClient 4.5 (`purefps.properties` + `launcher.json` + `accounts.json` + `custom_profiles.json`).

use crate::fs_utils::is_regular_file;
use serde::{Deserialize, Serialize};
use std::borrow::Cow;
use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::sync::{Mutex, MutexGuard};

static ACCOUNT_STORE_LOCK: Mutex<()> = Mutex::new(());
static CUSTOM_PROFILES_LOCK: Mutex<()> = Mutex::new(());

const MAX_MIGRATION_COPY_DEPTH: usize = 16;
const MAX_IMPORT_PROFILE_BYTES: u64 = 1024 * 1024;

/// Version de schéma alignée sur la version du crate (`Cargo.toml`).
pub const CONFIG_SCHEMA_VERSION: &str = env!("CARGO_PKG_VERSION");

pub const MIN_RAM_MB: u32 = 2048;
pub const MAX_RAM_MB: u32 = 65536;
pub const DEFAULT_RAM_MB: u32 = 3072;
pub const DEFAULT_MC_PORT: u16 = 25565;

pub const MIN_GAME_WIDTH: u32 = 640;
pub const MIN_GAME_HEIGHT: u32 = 480;
pub const MAX_GAME_WIDTH: u32 = 7680;
pub const MAX_GAME_HEIGHT: u32 = 4320;
pub const DEFAULT_GAME_WIDTH: u32 = 1920;
pub const DEFAULT_GAME_HEIGHT: u32 = 1080;

pub const MAX_CUSTOM_SERVERS: usize = 64;
pub const MAX_CUSTOM_PROFILES: usize = 128;
pub const MAX_PROFILE_NAME_LEN: usize = 64;
pub const MAX_OFFLINE_USERNAME_LEN: usize = 16;

pub fn clamp_ram_mb(ram_mb: u32) -> u32 {
    ram_mb.clamp(MIN_RAM_MB, MAX_RAM_MB)
}

/// Normalise et borne une résolution d'écran/fenêtre Minecraft (`640x480` .. `7680x4320`).
pub fn sanitize_resolution(width: u32, height: u32) -> (u32, u32) {
    if width == 0 || height == 0 {
        return (DEFAULT_GAME_WIDTH, DEFAULT_GAME_HEIGHT);
    }
    (
        width.clamp(MIN_GAME_WIDTH, MAX_GAME_WIDTH),
        height.clamp(MIN_GAME_HEIGHT, MAX_GAME_HEIGHT),
    )
}

/// Valide et normalise un pseudo Minecraft hors-ligne (`[A-Za-z0-9_]{1,16}`).
pub fn sanitize_offline_username(raw: &str) -> Option<String> {
    let clean: String = raw
        .trim()
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || *c == '_')
        .take(MAX_OFFLINE_USERNAME_LEN)
        .collect();
    (!clean.is_empty()).then_some(clean)
}

/// Valide et normalise un nom de profil personnalisé (sans caractères de contrôle, max 64 caractères).
pub fn sanitize_profile_name(raw: &str) -> Option<String> {
    let trimmed = raw.trim_matches(|c: char| c.is_control() || c.is_whitespace());
    let clean: String = trimmed
        .chars()
        .filter(|c| !c.is_control())
        .take(MAX_PROFILE_NAME_LEN)
        .collect();
    let clean = clean.trim().to_owned();
    (!clean.is_empty()).then_some(clean)
}

fn lock_unpoisoned(m: &Mutex<()>) -> MutexGuard<'_, ()> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

fn non_empty_env(key: &str) -> Option<String> {
    std::env::var(key).ok().filter(|v| !v.trim().is_empty())
}

fn parse_json_i32(value: &serde_json::Value) -> Option<i32> {
    if let Some(n) = value.as_i64() {
        Some(n.clamp(i64::from(i32::MIN), i64::from(i32::MAX)) as i32)
    } else if let Some(n) = value.as_u64() {
        Some(n.min(i32::MAX as u64) as i32)
    } else {
        value.as_f64().filter(|f| f.is_finite()).map(|f| {
            f.round()
                .clamp(f64::from(i32::MIN), f64::from(i32::MAX)) as i32
        })
    }
}

fn parse_json_f32(value: &serde_json::Value) -> Option<f32> {
    value
        .as_f64()
        .filter(|f| f.is_finite())
        .map(|f| f as f32)
}

fn parse_json_argb_i32(value: &serde_json::Value) -> Option<i32> {
    if let Some(n) = value.as_i64() {
        if n >= i64::from(i32::MIN) && n <= i64::from(i32::MAX) {
            return Some(n as i32);
        }
        if n >= 0 && n <= i64::from(u32::MAX) {
            return Some((n as u32) as i32);
        }
        return Some(n.clamp(i64::from(i32::MIN), i64::from(i32::MAX)) as i32);
    }
    if let Some(n) = value.as_u64() {
        if n <= u64::from(u32::MAX) {
            return Some((n as u32) as i32);
        }
        return Some(i32::MAX);
    }
    value.as_f64().filter(|f| f.is_finite()).map(|f| {
        let r = f.round();
        if r >= f64::from(i32::MIN) && r <= f64::from(i32::MAX) {
            r as i32
        } else if r >= 0.0 && r <= f64::from(u32::MAX) {
            (r as u32) as i32
        } else {
            r.clamp(f64::from(i32::MIN), f64::from(i32::MAX)) as i32
        }
    })
}

pub fn sanitize_f32(val: f32, min: f32, max: f32, default: f32) -> f32 {
    if !val.is_finite() {
        return default;
    }
    let clamped = val.clamp(min, max);
    if clamped == 0.0 {
        0.0
    } else {
        clamped
    }
}

fn format_prop_f32(val: f32, min: f32, max: f32, default: f32) -> String {
    let clamped = sanitize_f32(val, min, max, default);
    let rounded = (f64::from(clamped) * 100.0).round() / 100.0;
    let rounded = if rounded == 0.0 { 0.0 } else { rounded };
    let mut s = format!("{rounded}");
    if !s.contains('.') {
        s.push_str(".0");
    }
    s
}

fn parse_prop_u32_clamped(raw: &str, min: u32, max: u32) -> Option<u32> {
    let t = raw.trim();
    if let Ok(n) = t.parse::<i64>() {
        return Some(n.clamp(i64::from(min), i64::from(max)) as u32);
    }
    t.parse::<f64>()
        .ok()
        .filter(|f| f.is_finite())
        .map(|f| f.round().clamp(f64::from(min), f64::from(max)) as u32)
}

fn parse_prop_argb_i32(raw: &str) -> Option<i32> {
    let t = raw.trim();
    if let Some(hex) = t.strip_prefix("0x").or_else(|| t.strip_prefix("0X")) {
        return u32::from_str_radix(hex, 16).ok().map(|v| v as i32);
    }
    if let Ok(v) = t.parse::<i32>() {
        return Some(v);
    }
    t.parse::<u32>().ok().map(|v| v as i32)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum PureProfile {
    Fps,
    Balanced,
    Quality,
    Custom,
}

impl PureProfile {
    pub fn id(self) -> &'static str {
        match self {
            Self::Fps => "fps",
            Self::Balanced => "balanced",
            Self::Quality => "quality",
            Self::Custom => "custom",
        }
    }

    pub fn from_id(raw: &str) -> Self {
        let t = raw.trim();
        if t.eq_ignore_ascii_case("fps") {
            Self::Fps
        } else if t.eq_ignore_ascii_case("balanced") {
            Self::Balanced
        } else if t.eq_ignore_ascii_case("quality") {
            Self::Quality
        } else {
            Self::Custom
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
pub enum LaunchMode {
    #[default]
    #[serde(alias = "Microsoft")]
    DirectMicrosoft,
    #[serde(alias = "Offline")]
    DirectOffline,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum InstanceFlavor {
    #[default]
    Standard,
    VulkanBeta,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct QuickServerEntry {
    pub id: String,
    pub name: String,
    pub address: String,
}

pub fn builtin_quick_servers() -> Vec<QuickServerEntry> {
    vec![
        QuickServerEntry {
            id: "hypixel".to_owned(),
            name: "Hypixel".to_owned(),
            address: "mc.hypixel.net".to_owned(),
        },
        QuickServerEntry {
            id: "minemen".to_owned(),
            name: "Minemen Club".to_owned(),
            address: "eu.minemen.club".to_owned(),
        },
    ]
}

fn parse_strict_port(port_str: &str) -> Option<u16> {
    if port_str.is_empty()
        || port_str.len() > 5
        || !port_str.bytes().all(|b| b.is_ascii_digit())
    {
        return None;
    }
    port_str.parse::<u16>().ok().filter(|&p| p >= 1)
}

fn is_valid_server_host(host: &str) -> bool {
    if host.is_empty()
        || host.len() > 253
        || host.starts_with('-')
        || host.starts_with('.')
        || host.ends_with('.')
        || host.contains("..")
        || !host
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-' | b'_'))
    {
        return false;
    }
    host.split('.').all(|label| {
        !label.is_empty()
            && label.len() <= 63
            && !label.starts_with('-')
            && !label.ends_with('-')
    })
}

/// Valide et normalise une adresse de serveur Minecraft (`host` ou `host:port`) :
/// rejette les caractères de contrôle (`\r`, `\n`), espaces, schémas/chemins, ports hors `[1..=65535]`
/// et préfixes `-` (anti-injection CLI).
pub fn sanitize_server_address(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    let without_scheme = crate::fs_utils::strip_prefix_ci(trimmed, "https://")
        .or_else(|| crate::fs_utils::strip_prefix_ci(trimmed, "http://"))
        .unwrap_or(trimmed);
    let clean = without_scheme.trim_end_matches('/');
    if clean.is_empty()
        || clean.len() > 255
        || clean.starts_with('-')
        || clean
            .bytes()
            .any(|b| b <= 0x20 || b == 0x7F || matches!(b, b'/' | b'\\'))
    {
        return None;
    }

    if let Some((host, port_str)) = clean.split_once(':') {
        if port_str.contains(':') || !is_valid_server_host(host) {
            return None;
        }
        let port = parse_strict_port(port_str)?;
        Some(format!("{host}:{port}"))
    } else {
        if !is_valid_server_host(clean) {
            return None;
        }
        Some(clean.to_owned())
    }
}

pub fn sanitize_server_name(raw: &str, fallback: &str) -> String {
    let trimmed = raw.trim_matches(|c: char| c.is_control() || c.is_whitespace());
    let mut clean = String::with_capacity(trimmed.len().min(64));
    for c in trimmed.chars().filter(|c| !c.is_control()).take(64) {
        clean.push(c);
    }
    if clean.is_empty() {
        fallback.to_owned()
    } else {
        clean
    }
}

pub fn sanitize_server_id(raw: &str, fallback: &str) -> String {
    let clean: String = raw
        .trim()
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '-'))
        .take(64)
        .collect();
    if clean.is_empty() {
        fallback.to_owned()
    } else {
        clean
    }
}

pub fn sanitize_quick_server_entry(entry: &QuickServerEntry) -> Option<QuickServerEntry> {
    let address = sanitize_server_address(&entry.address)?;
    let name = sanitize_server_name(&entry.name, &address);
    let id = sanitize_server_id(&entry.id, "custom");
    Some(QuickServerEntry { id, name, address })
}

pub fn split_server_host_port(address: &str) -> (String, u16) {
    let trimmed = address.trim();
    if let Some((host, port_str)) = trimmed.rsplit_once(':') {
        if !host.is_empty() && !host.contains(':') {
            if let Some(port) = parse_strict_port(port_str) {
                return (host.to_owned(), port);
            }
        }
    }
    (trimmed.to_owned(), DEFAULT_MC_PORT)
}

fn default_github_repo() -> String {
    "MyMasha/ProjectFPS".to_owned()
}

fn default_true() -> bool {
    true
}

pub fn default_language() -> String {
    "en".to_owned()
}

pub fn default_display_mode() -> String {
    "borderless".to_owned()
}

/// Liste canonique des 6 thèmes d'interface partagés entre le Launcher et le client Minecraft.
pub const VALID_UI_THEMES: [&str; 6] = [
    "carbon",
    "obsidian_gold",
    "nord_slate",
    "crimson_noir",
    "emerald_matte",
    "arctic_light",
];

pub fn default_ui_theme() -> String {
    "carbon".to_owned()
}

/// Retourne l'identifiant canonique si `raw` correspond (insensible à la casse) à l'un des 6 thèmes autorisés.
pub fn parse_ui_theme(raw: &str) -> Option<&'static str> {
    let trimmed = raw.trim();
    VALID_UI_THEMES
        .iter()
        .copied()
        .find(|&id| trimmed.eq_ignore_ascii_case(id))
}

/// Normalise un identifiant de thème parmi les 6 thèmes autorisés (`"carbon"` par défaut).
pub fn normalize_ui_theme(raw: &str) -> String {
    parse_ui_theme(raw).unwrap_or("carbon").to_owned()
}

/// Paliers matériels adaptatifs partagés entre le Launcher et le client Minecraft.
pub const VALID_ADAPTIVE_PERFORMANCE_TIERS: [&str; 4] = ["auto", "low", "mid", "high"];

pub fn default_adaptive_performance_tier() -> String {
    "auto".to_owned()
}

/// Normalise un palier matériel adaptatif (`"auto"`, `"low"`, `"mid"`, `"high"` ; défaut `"auto"`).
pub fn normalize_adaptive_performance_tier(raw: &str) -> String {
    let t = raw.trim();
    if t.eq_ignore_ascii_case("low") {
        "low".to_owned()
    } else if t.eq_ignore_ascii_case("mid") || t.eq_ignore_ascii_case("medium") {
        "mid".to_owned()
    } else if t.eq_ignore_ascii_case("high") {
        "high".to_owned()
    } else {
        "auto".to_owned()
    }
}

fn default_global_hud_scale() -> f32 {
    1.0
}

fn default_global_hud_bg_alpha() -> u32 {
    80
}

fn default_global_hud_border_width() -> f32 {
    1.0
}

fn default_global_hud_radius() -> f32 {
    4.0
}

pub fn normalize_display_mode(raw: &str) -> String {
    let t = raw.trim();
    if t.eq_ignore_ascii_case("windowed") {
        "windowed".to_owned()
    } else if t.eq_ignore_ascii_case("fullscreen") {
        "fullscreen".to_owned()
    } else {
        "borderless".to_owned()
    }
}

pub fn normalize_language(raw: &str) -> String {
    if raw
        .trim()
        .as_bytes()
        .get(..2)
        .is_some_and(|head| head.eq_ignore_ascii_case(b"fr"))
    {
        "fr".to_owned()
    } else {
        "en".to_owned()
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LauncherPrefs {
    pub ram_mb: u32,
    pub offline_username: String,
    #[serde(default)]
    pub quick_join_hypixel: bool,
    pub launch_mode: LaunchMode,
    pub java_path: String,
    pub game_dir: String,
    pub libraries_dir: String,
    pub assets_dir: String,
    #[serde(default = "default_github_repo")]
    pub github_repo: String,
    #[serde(default = "default_true")]
    pub auto_update_check: bool,
    #[serde(default)]
    pub instance_flavor: InstanceFlavor,
    #[serde(default)]
    pub selected_server: Option<QuickServerEntry>,
    #[serde(default)]
    pub custom_servers: Vec<QuickServerEntry>,
    #[serde(default = "default_language")]
    pub language: String,
    #[serde(default = "default_display_mode")]
    pub display_mode: String,
    #[serde(default = "default_true")]
    pub borderless_dwm_safe: bool,
    /// Vrai dès que l'utilisateur a choisi lui-même son dossier de jeu : ce choix n'est plus jamais remplacé.
    #[serde(default)]
    pub game_dir_user_set: bool,
    /// Active le module musique temps réel (détection Windows SMTC Spotify/Apple Music + paroles LRCLIB).
    #[serde(default = "default_true")]
    pub music_module_enabled: bool,
}

/// Detects and ranks all available 64-bit Java 8 installations on the machine,
/// prioritizing modern Hotspot builds (`8u300+` / Temurin managed in `.PureFPS`)
/// over legacy `jre-legacy` (`1.8.0_51`).
pub fn detect_java8_path(appdata: &str, local_appdata: &str) -> String {
    let mut candidates: Vec<PathBuf> = Vec::new();

    // 1. Managed Temurin Java 8 runtime inside %APPDATA%\.PureFPS (or legacy MashClient)
    for folder in [".PureFPS", "MashClient"] {
        let managed_root = Path::new(appdata)
            .join(folder)
            .join("runtimes")
            .join("temurin-jre8");
        if let Some(javaw) = crate::runtimes::find_javaw_inside_dir(&managed_root) {
            candidates.push(javaw);
        }
    }

    // 2. JAVA_HOME if set on the machine
    if let Ok(java_home) = std::env::var("JAVA_HOME") {
        if let Some(javaw) = crate::runtimes::find_javaw_inside_dir(Path::new(&java_home)) {
            candidates.push(javaw);
        }
    }

    // 3. Standard 64-bit Java 8 distribution folders (+ PrismLauncher managed Java)
    let search_roots = [
        PathBuf::from(r"C:\Program Files\Eclipse Adoptium"),
        PathBuf::from(r"C:\Program Files\AdoptOpenJDK"),
        PathBuf::from(r"C:\Program Files\Zulu"),
        PathBuf::from(r"C:\Program Files\BellSoft"),
        PathBuf::from(r"C:\Program Files\Java"),
        PathBuf::from(r"C:\Program Files\Amazon Corretto"),
        PathBuf::from(r"C:\Program Files\Microsoft"),
        Path::new(appdata).join("PrismLauncher").join("java"),
        Path::new(local_appdata)
            .join("Programs")
            .join("PrismLauncher")
            .join("java"),
    ];
    for root in &search_roots {
        let Ok(entries) = std::fs::read_dir(root) else {
            continue;
        };
        for entry in entries.flatten() {
            let folder_name = entry.file_name().to_string_lossy().to_ascii_lowercase();
            if folder_name.contains('8')
                || folder_name.contains("1.8")
                || folder_name.contains("legacy")
            {
                if let Some(javaw) = crate::runtimes::find_javaw_inside_dir(&entry.path()) {
                    candidates.push(javaw);
                }
            }
        }
    }

    // 4. Known exact fallback locations (Mojang runtime)
    let exact_fallbacks = [
        format!(
            r"{local_appdata}\Packages\Microsoft.4297127D64EC6_8wekyb3d8bbwe\LocalCache\Local\runtime\jre-legacy\windows-x64\jre-legacy\bin\javaw.exe"
        ),
        r"C:\Program Files (x86)\Minecraft Launcher\runtime\jre-legacy\windows-x64\jre-legacy\bin\javaw.exe"
            .to_owned(),
    ];
    for raw in &exact_fallbacks {
        let p = PathBuf::from(raw);
        if p.is_file() {
            candidates.push(p);
        }
    }

    let mut best: Option<(i64, PathBuf)> = None;
    for cand in candidates {
        if !cand.is_file() {
            continue;
        }
        let probe = crate::runtimes::probe_java8_executable(&cand);
        if !probe.is_java8 {
            continue;
        }
        let mut score: i64 = 10_000 + i64::from(probe.update_version) * 10;
        if probe.is_64bit {
            score += 5_000;
        }
        if probe.update_version > 0 && probe.update_version < 161 {
            // Legacy Java 8 (< 8u161) lacks modern TLS 1.2 default & DigiCert Global Root G2
            score -= 3_000;
        }
        let low = cand.to_string_lossy().to_ascii_lowercase();
        if low.contains(".purefps") {
            score += 300;
        } else if low.contains("temurin-jre8") {
            score += 250;
        }
        if best.as_ref().is_none_or(|(cur, _)| score > *cur) {
            best = Some((score, cand));
        }
    }

    best.map(|(_, p)| p.to_string_lossy().into_owned())
        .unwrap_or_default()
}

pub fn detect_minecraft_189_dirs(appdata: &str, _local_appdata: &str) -> (String, String, String) {
    let purefps_root = Path::new(appdata).join(".PureFPS");
    let game_dir = purefps_root.to_string_lossy().into_owned();
    let libs_dir = purefps_root.join("libraries").to_string_lossy().into_owned();
    let assets_dir = purefps_root.join("assets").to_string_lossy().into_owned();
    (game_dir, libs_dir, assets_dir)
}

pub fn resolve_user_appdata() -> String {
    if let Some(v) = non_empty_env("APPDATA") {
        return v;
    }
    if let Some(profile) = non_empty_env("USERPROFILE") {
        return Path::new(&profile)
            .join("AppData")
            .join("Roaming")
            .to_string_lossy()
            .into_owned();
    }
    if let Some(home) = non_empty_env("HOME") {
        return Path::new(&home)
            .join(".local")
            .join("share")
            .to_string_lossy()
            .into_owned();
    }
    ".".to_owned()
}

pub fn resolve_user_local_appdata() -> String {
    if let Some(v) = non_empty_env("LOCALAPPDATA") {
        return v;
    }
    if let Some(profile) = non_empty_env("USERPROFILE") {
        return Path::new(&profile)
            .join("AppData")
            .join("Local")
            .to_string_lossy()
            .into_owned();
    }
    resolve_user_appdata()
}

impl Default for LauncherPrefs {
    fn default() -> Self {
        let appdata = resolve_user_appdata();
        let local_appdata = resolve_user_local_appdata();

        let java_path = detect_java8_path(&appdata, &local_appdata);
        let (game_dir, libraries_dir, assets_dir) =
            detect_minecraft_189_dirs(&appdata, &local_appdata);

        Self {
            ram_mb: DEFAULT_RAM_MB,
            offline_username: "MashPlayer".to_owned(),
            quick_join_hypixel: false,
            launch_mode: LaunchMode::DirectMicrosoft,
            java_path,
            game_dir,
            libraries_dir,
            assets_dir,
            github_repo: default_github_repo(),
            auto_update_check: true,
            instance_flavor: InstanceFlavor::Standard,
            selected_server: None,
            custom_servers: Vec::new(),
            language: default_language(),
            display_mode: default_display_mode(),
            borderless_dwm_safe: true,
            game_dir_user_set: false,
            music_module_enabled: true,
        }
    }
}

impl LauncherPrefs {
    /// Normalise et borne l'ensemble des préférences (RAM, langue, mode d'affichage, pseudo, repo GitHub, serveurs).
    pub fn sanitize(&mut self) {
        self.ram_mb = clamp_ram_mb(self.ram_mb);
        self.language = normalize_language(&self.language);
        self.display_mode = normalize_display_mode(&self.display_mode);
        self.offline_username = sanitize_offline_username(&self.offline_username)
            .unwrap_or_else(|| "MashPlayer".to_owned());
        self.github_repo = crate::updater::sanitize_repo(&self.github_repo)
            .unwrap_or_else(|_| default_github_repo());
        self.selected_server = self
            .selected_server
            .as_ref()
            .and_then(sanitize_quick_server_entry);

        let mut cleaned_servers = Vec::with_capacity(self.custom_servers.len().min(MAX_CUSTOM_SERVERS));
        for srv in &self.custom_servers {
            if cleaned_servers.len() >= MAX_CUSTOM_SERVERS {
                break;
            }
            if let Some(clean) = sanitize_quick_server_entry(srv) {
                if !cleaned_servers
                    .iter()
                    .any(|existing: &QuickServerEntry| existing.id == clean.id)
                {
                    cleaned_servers.push(clean);
                }
            }
        }
        self.custom_servers = cleaned_servers;
    }
}

#[derive(Clone, Serialize, Deserialize)]
pub struct MicrosoftAccount {
    pub username: String,
    pub uuid: String,
    pub access_token: String,
    pub refresh_token: String,
    pub obtained_epoch_secs: u64,
}

impl std::fmt::Debug for MicrosoftAccount {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("MicrosoftAccount")
            .field("username", &self.username)
            .field("uuid", &self.uuid)
            .field("access_token", &"[REDACTED]")
            .field("refresh_token", &"[REDACTED]")
            .field("obtained_epoch_secs", &self.obtained_epoch_secs)
            .finish()
    }
}

/// Retourne `true` uniquement si au moins un compte Microsoft Minecraft: Java Edition
/// vérifié est présent dans le magasin local (requis avant d'autoriser le mode hors-ligne).
pub fn has_verified_minecraft_account(store: &AccountStore) -> bool {
    store.accounts.iter().any(|acc| {
        !acc.username.trim().is_empty()
            && acc.uuid.bytes().filter(u8::is_ascii_hexdigit).count() == 32
            && (!acc.refresh_token.trim().is_empty() || !acc.access_token.trim().is_empty())
    })
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
pub struct AccountStore {
    pub active_uuid: Option<String>,
    #[serde(default)]
    pub accounts: Vec<MicrosoftAccount>,
}

/// Vue publique sans jetons secrets transmise à l'interface WebView2.
#[derive(Debug, Clone, Serialize)]
pub struct PublicAccountView {
    pub username: String,
    pub uuid: String,
    pub active: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub skin_head_data_url: Option<String>,
}

impl From<&MicrosoftAccount> for PublicAccountView {
    fn from(acc: &MicrosoftAccount) -> Self {
        Self {
            username: acc.username.clone(),
            uuid: acc.uuid.clone(),
            active: true,
            skin_head_data_url: None,
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CustomProfile {
    pub id: String,
    pub name: String,
    pub settings: PureClientSettings,
    pub modules: serde_json::Value,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CustomProfileSummary {
    pub id: String,
    pub name: String,
}

fn default_client_name() -> String {
    "MashClient".to_owned()
}

fn default_bundle_version() -> String {
    CONFIG_SCHEMA_VERSION.to_owned()
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct ExportedProfileBundle {
    #[serde(default = "default_client_name")]
    pub client: String,
    #[serde(default = "default_bundle_version")]
    pub version: String,
    pub name: String,
    pub settings: PureClientSettings,
    pub modules: serde_json::Value,
}

/// Table unique des réglages synchronisés entre JSON UI (`set_field`), bornes (`sanitize_bounds`)
/// et fichier Java `purefps.properties` (`load_from_game_dir` / `save_to_game_dir`).
macro_rules! for_each_pure_setting {
    ($cb:ident) => {
        $cb! {
            ui_strings: [
                (ui_theme, "uiTheme", normalize_ui_theme),
                (adaptive_performance_tier, "adaptivePerformanceTier", normalize_adaptive_performance_tier),
            ],
            ui_bools: [
                (custom_main_menu, "customMainMenu"),
                (sfx_enabled, "sfxEnabled"),
                (black_hole_menu_sound, "blackHoleMenuSound"),
                (tnt_timer, "tntTimer"),
                (borderless_fullscreen, "borderlessFullscreen"),
                (borderless_dwm_safe, "borderlessDwmSafe"),
                (smooth_client_font, "smoothClientFont"),
                (show_f3_stats, "showF3Stats"),
                (hud_enabled, "hudEnabled"),
                (hud_fps_cps, "hudFpsCps"),
                (hud_ping, "hudPing"),
                (hud_sprint_status, "hudSprintStatus"),
                (hud_keystrokes, "hudKeystrokes"),
                (hud_armor, "hudArmor"),
                (hud_anti_overlap, "hudAntiOverlap"),
                (global_hud_style_enabled, "globalHudStyleEnabled"),
                (global_hud_bg, "globalHudBg"),
                (global_hud_border, "globalHudBorder"),
                (global_hud_shadow, "globalHudShadow"),
                (toggle_sprint, "toggleSprint"),
                (sprint_toggled_active, "sprintToggledActive"),
                (zoom_enabled, "zoomEnabled"),
                (zoom_smooth_camera, "zoomSmoothCamera"),
                (fullbright, "fullbright"),
                (low_fire, "lowFire"),
                (no_hurt_cam, "noHurtCam"),
                (static_fov, "staticFov"),
                (transparent_chat, "transparentChat"),
                (transparent_nametags, "transparentNametags"),
            ],
            ui_u32s: [
                (global_hud_bg_alpha, "globalHudBgAlpha", 0u32, 100u32),
            ],
            ui_argb_i32s: [
                (global_hud_bg_color, "globalHudBgColor"),
                (global_hud_border_color, "globalHudBorderColor"),
                (global_hud_text_color, "globalHudTextColor"),
                (global_hud_accent_color, "globalHudAccentColor"),
            ],
            ui_f32s: [
                (global_hud_scale, "globalHudScale", 0.50f32, 2.00f32, 1.0f32),
                (global_hud_border_width, "globalHudBorderWidth", 0.5f32, 3.0f32, 1.0f32),
                (global_hud_radius, "globalHudRadius", 0.0f32, 12.0f32, 4.0f32),
            ],
            engine_bools: [
                (enabled, "enabled"),
                (disable_gl_error_checks, "disableGlErrorChecks"),
                (hardware_region_vao, "hardwareRegionVao"),
                (region_multi_draw, "regionMultiDraw"),
                (lazy_terrain_setup, "lazyTerrainSetup"),
                (limit_distant_glint, "limitDistantGlint"),
                (fast_item_render, "fastItemRender"),
                (fast_baked_item_models, "fastBakedItemModels"),
                (skip_void_fog_loop, "skipVoidFogLoop"),
                (fast_fbo_blit, "fastFboBlit"),
                (fast_frustum_pvertex, "fastFrustumPVertex"),
                (async_skin_upload_pacing, "asyncSkinUploadPacing"),
                (fast_scoreboard, "fastScoreboard"),
                (hud_cache, "hudCache"),
                (fast_nametags, "fastNametags"),
                (fast_armor_stands, "fastArmorStands"),
                (fast_item_frames, "fastItemFrames"),
                (fast_player_rendering, "fastPlayerRendering"),
                (fast_sign_text, "fastSignText"),
                (multi_threaded_chunk_build, "multiThreadedChunkBuild"),
                (entity_distance_culling, "entityDistanceCulling"),
                (entity_occlusion_culling, "entityOcclusionCulling"),
                (tile_entity_frustum_culling, "tileEntityFrustumCulling"),
                (tile_entity_distance_culling, "tileEntityDistanceCulling"),
                (particle_frustum_culling, "particleFrustumCulling"),
                (fast_particle_physics, "fastParticlePhysics"),
                (fast_block_break_particles, "fastBlockBreakParticles"),
                (fast_skull_rendering, "fastSkullRendering"),
                (fast_font_renderer, "fastFontRenderer"),
                (fast_biome_colors, "fastBiomeColors"),
                (zero_alloc_smooth_lighting, "zeroAllocSmoothLighting"),
                (fast_world_vertex_sort, "fastWorldVertexSort"),
                (disable_world_load_gc, "disableWorldLoadGC"),
                (disable_vignette, "disableVignette"),
                (smart_animations, "smartAnimations"),
                (skip_client_skylight_updates, "skipClientSkylightUpdates"),
                (unfocused_fps_limiter, "unfocusedFpsLimiter"),
                (island_core_culling, "islandCoreCulling"),
                (smart_chunk_updates, "smartChunkUpdates"),
                (menu_world_unload, "menuWorldUnload"),
            ],
            engine_ints: [
                (chunk_worker_threads, "chunkWorkerThreads", 0, 8),
                (max_item_frame_distance, "maxItemFrameDistance", 16, 160),
                (max_entity_render_distance, "maxEntityRenderDistance", 16, 160),
                (max_tile_entity_render_distance, "maxTileEntityRenderDistance", 16, 160),
                (max_particles_per_layer, "maxParticlesPerLayer", 100, 4000),
                (unfocused_fps_limit, "unfocusedFpsLimit", 5, 60),
            ],
        }
    };
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PureClientSettings {
    pub active_profile: PureProfile,
    pub enabled: bool,

    // Modules MashClient 4.4
    #[serde(default = "default_ui_theme")]
    pub ui_theme: String,
    pub custom_main_menu: bool,
    #[serde(default = "default_true")]
    pub sfx_enabled: bool,
    #[serde(default = "default_true")]
    pub black_hole_menu_sound: bool,
    #[serde(default = "default_true")]
    pub tnt_timer: bool,
    #[serde(default = "default_true")]
    pub borderless_fullscreen: bool,
    #[serde(default = "default_true")]
    pub borderless_dwm_safe: bool,
    #[serde(default = "default_display_mode")]
    pub display_mode: String,
    pub smooth_client_font: bool,
    #[serde(default = "default_true")]
    pub show_f3_stats: bool,
    pub hud_enabled: bool,
    pub hud_fps_cps: bool,
    pub hud_ping: bool,
    pub hud_sprint_status: bool,
    pub hud_keystrokes: bool,
    pub hud_armor: bool,
    // Échelle globale HUD & Style Visuel Global partagé
    #[serde(default = "default_global_hud_scale")]
    pub global_hud_scale: f32,
    #[serde(default = "default_true")]
    pub hud_anti_overlap: bool,
    #[serde(default)]
    pub global_hud_style_enabled: bool,
    #[serde(default = "default_true")]
    pub global_hud_bg: bool,
    #[serde(default = "default_global_hud_bg_alpha")]
    pub global_hud_bg_alpha: u32,
    #[serde(default)]
    pub global_hud_bg_color: i32,
    #[serde(default = "default_true")]
    pub global_hud_border: bool,
    #[serde(default)]
    pub global_hud_border_color: i32,
    #[serde(default = "default_global_hud_border_width")]
    pub global_hud_border_width: f32,
    #[serde(default = "default_global_hud_radius")]
    pub global_hud_radius: f32,
    #[serde(default = "default_true")]
    pub global_hud_shadow: bool,
    #[serde(default)]
    pub global_hud_text_color: i32,
    #[serde(default)]
    pub global_hud_accent_color: i32,
    // Profil matériel adaptatif Multi-PC
    #[serde(default = "default_adaptive_performance_tier")]
    pub adaptive_performance_tier: String,
    pub toggle_sprint: bool,
    pub sprint_toggled_active: bool,
    pub zoom_enabled: bool,
    pub zoom_smooth_camera: bool,
    pub fullbright: bool,
    pub low_fire: bool,
    pub no_hurt_cam: bool,
    pub static_fov: bool,
    pub transparent_chat: bool,
    #[serde(default)]
    pub transparent_nametags: bool,

    // Moteur GPU & CPU v4.0
    pub disable_gl_error_checks: bool,
    pub hardware_region_vao: bool,
    pub region_multi_draw: bool,
    pub lazy_terrain_setup: bool,
    pub limit_distant_glint: bool,
    pub fast_item_render: bool,
    pub fast_baked_item_models: bool,
    pub skip_void_fog_loop: bool,
    pub fast_fbo_blit: bool,
    pub fast_frustum_pvertex: bool,
    pub async_skin_upload_pacing: bool,
    pub fast_scoreboard: bool,
    #[serde(default = "default_true")]
    pub hud_cache: bool,
    pub fast_nametags: bool,
    pub fast_armor_stands: bool,
    pub fast_item_frames: bool,
    pub max_item_frame_distance: i32,
    pub fast_player_rendering: bool,
    pub fast_sign_text: bool,
    pub multi_threaded_chunk_build: bool,
    #[serde(default)]
    pub chunk_worker_threads: i32,
    #[serde(default = "default_true")]
    pub entity_distance_culling: bool,
    pub entity_occlusion_culling: bool,
    #[serde(default = "default_true")]
    pub tile_entity_frustum_culling: bool,
    #[serde(default = "default_true")]
    pub tile_entity_distance_culling: bool,
    #[serde(default = "default_true")]
    pub particle_frustum_culling: bool,
    #[serde(default = "default_true")]
    pub fast_particle_physics: bool,
    #[serde(default = "default_true")]
    pub fast_block_break_particles: bool,
    #[serde(default = "default_true")]
    pub fast_skull_rendering: bool,
    #[serde(default = "default_true")]
    pub fast_font_renderer: bool,
    #[serde(default = "default_true")]
    pub fast_biome_colors: bool,
    #[serde(default = "default_true")]
    pub zero_alloc_smooth_lighting: bool,
    #[serde(default = "default_true")]
    pub fast_world_vertex_sort: bool,
    #[serde(default = "default_true")]
    pub disable_world_load_gc: bool,
    #[serde(default = "default_true")]
    pub disable_vignette: bool,
    pub smart_animations: bool,
    pub max_entity_render_distance: i32,
    pub max_tile_entity_render_distance: i32,
    pub max_particles_per_layer: i32,
    pub skip_client_skylight_updates: bool,
    #[serde(default = "default_true")]
    pub unfocused_fps_limiter: bool,
    pub unfocused_fps_limit: i32,
    #[serde(default = "default_true")]
    pub island_core_culling: bool,
    #[serde(default = "default_true")]
    pub smart_chunk_updates: bool,
    #[serde(default = "default_true")]
    pub menu_world_unload: bool,
    #[serde(default = "default_language")]
    pub language: String,

    #[serde(skip)]
    extra_props: BTreeMap<String, String>,
}

impl Default for PureClientSettings {
    fn default() -> Self {
        Self {
            active_profile: PureProfile::Balanced,
            enabled: true,
            ui_theme: default_ui_theme(),
            custom_main_menu: true,
            sfx_enabled: true,
            black_hole_menu_sound: true,
            tnt_timer: true,
            borderless_fullscreen: true,
            borderless_dwm_safe: true,
            display_mode: default_display_mode(),
            smooth_client_font: true,
            show_f3_stats: true,
            hud_enabled: true,
            hud_fps_cps: true,
            hud_ping: true,
            hud_sprint_status: true,
            hud_keystrokes: false,
            hud_armor: true,
            global_hud_scale: default_global_hud_scale(),
            hud_anti_overlap: true,
            global_hud_style_enabled: false,
            global_hud_bg: true,
            global_hud_bg_alpha: default_global_hud_bg_alpha(),
            global_hud_bg_color: 0,
            global_hud_border: true,
            global_hud_border_color: 0,
            global_hud_border_width: default_global_hud_border_width(),
            global_hud_radius: default_global_hud_radius(),
            global_hud_shadow: true,
            global_hud_text_color: 0,
            global_hud_accent_color: 0,
            adaptive_performance_tier: default_adaptive_performance_tier(),
            toggle_sprint: true,
            sprint_toggled_active: true,
            zoom_enabled: true,
            zoom_smooth_camera: false,
            fullbright: true,
            low_fire: true,
            no_hurt_cam: false,
            static_fov: false,
            transparent_chat: false,
            transparent_nametags: false,
            disable_gl_error_checks: true,
            hardware_region_vao: true,
            region_multi_draw: true,
            lazy_terrain_setup: true,
            limit_distant_glint: true,
            fast_item_render: true,
            fast_baked_item_models: true,
            skip_void_fog_loop: true,
            fast_fbo_blit: true,
            fast_frustum_pvertex: true,
            async_skin_upload_pacing: true,
            fast_scoreboard: true,
            hud_cache: true,
            fast_nametags: true,
            fast_armor_stands: true,
            fast_item_frames: true,
            max_item_frame_distance: 48,
            fast_player_rendering: true,
            fast_sign_text: true,
            multi_threaded_chunk_build: true,
            chunk_worker_threads: 0,
            entity_distance_culling: true,
            entity_occlusion_culling: true,
            tile_entity_frustum_culling: true,
            tile_entity_distance_culling: true,
            particle_frustum_culling: true,
            fast_particle_physics: true,
            fast_block_break_particles: true,
            fast_skull_rendering: true,
            fast_font_renderer: true,
            fast_biome_colors: true,
            zero_alloc_smooth_lighting: true,
            fast_world_vertex_sort: true,
            disable_world_load_gc: true,
            disable_vignette: true,
            smart_animations: true,
            max_entity_render_distance: 64,
            max_tile_entity_render_distance: 48,
            max_particles_per_layer: 1000,
            skip_client_skylight_updates: false,
            unfocused_fps_limiter: true,
            unfocused_fps_limit: 30,
            island_core_culling: true,
            smart_chunk_updates: true,
            menu_world_unload: true,
            language: default_language(),
            extra_props: BTreeMap::new(),
        }
    }
}

macro_rules! impl_pure_settings_generated {
    (
        ui_strings: [$(($us_field:ident, $us_prop:literal, $us_norm:ident)),* $(,)?],
        ui_bools: [$(($ub_field:ident, $ub_prop:literal)),* $(,)?],
        ui_u32s: [$(($uu_field:ident, $uu_prop:literal, $uu_min:expr, $uu_max:expr)),* $(,)?],
        ui_argb_i32s: [$(($uc_field:ident, $uc_prop:literal)),* $(,)?],
        ui_f32s: [$(($uf_field:ident, $uf_prop:literal, $uf_min:expr, $uf_max:expr, $uf_def:expr)),* $(,)?],
        engine_bools: [$(($eb_field:ident, $eb_prop:literal)),* $(,)?],
        engine_ints: [$(($ei_field:ident, $ei_prop:literal, $ei_min:expr, $ei_max:expr)),* $(,)?],
    ) => {
        impl PureClientSettings {
            pub fn sanitize_bounds(&mut self) {
                $(self.$ei_field = self.$ei_field.clamp($ei_min, $ei_max);)*
                $(self.$uu_field = self.$uu_field.clamp($uu_min, $uu_max);)*
                $(self.$uf_field = sanitize_f32(self.$uf_field, $uf_min, $uf_max, $uf_def);)*
                $(self.$us_field = $us_norm(&self.$us_field);)*
                self.language = normalize_language(&self.language);
                self.display_mode = normalize_display_mode(&self.display_mode);
            }

            pub fn set_field(&mut self, key: &str, value: &serde_json::Value) -> bool {
                match key {
                    "language" => {
                        let Some(s) = value.as_str() else { return false; };
                        self.language = normalize_language(s);
                        true
                    }
                    "display_mode" => {
                        let Some(s) = value.as_str() else { return false; };
                        let norm = normalize_display_mode(s);
                        self.borderless_fullscreen = norm == "borderless";
                        self.display_mode = norm;
                        true
                    }
                    $(
                        stringify!($us_field) => {
                            let Some(s) = value.as_str() else { return false; };
                            self.$us_field = $us_norm(s);
                            true
                        }
                    )*
                    $(
                        stringify!($ub_field) => {
                            let Some(b) = value.as_bool() else { return false; };
                            self.$ub_field = b;
                            if stringify!($ub_field) == "borderless_fullscreen" {
                                if b {
                                    self.display_mode = "borderless".to_owned();
                                } else if self.display_mode == "borderless" {
                                    self.display_mode = "windowed".to_owned();
                                }
                            }
                            true
                        }
                    )*
                    $(
                        stringify!($uu_field) => {
                            let Some(n) = parse_json_i32(value) else { return false; };
                            self.$uu_field = n.clamp($uu_min as i32, $uu_max as i32) as u32;
                            true
                        }
                    )*
                    $(
                        stringify!($uc_field) => {
                            let Some(n) = parse_json_argb_i32(value) else { return false; };
                            self.$uc_field = n;
                            true
                        }
                    )*
                    $(
                        stringify!($uf_field) => {
                            let Some(v) = parse_json_f32(value) else { return false; };
                            self.$uf_field = sanitize_f32(v, $uf_min, $uf_max, $uf_def);
                            true
                        }
                    )*
                    $(
                        stringify!($eb_field) => {
                            let Some(b) = value.as_bool() else { return false; };
                            self.$eb_field = b;
                            self.active_profile = PureProfile::Custom;
                            true
                        }
                    )*
                    $(
                        stringify!($ei_field) => {
                            let Some(n) = parse_json_i32(value) else { return false; };
                            self.$ei_field = n.clamp($ei_min, $ei_max);
                            self.active_profile = PureProfile::Custom;
                            true
                        }
                    )*
                    _ => false,
                }
            }

            fn apply_properties_map(&mut self, map: &BTreeMap<String, String>) {
                if let Some(prof) = map.get("activeProfile") {
                    self.active_profile = PureProfile::from_id(prof);
                }
                if let Some(lang) = map.get("language") {
                    self.language = normalize_language(lang);
                }
                $(
                    if let Some(v) = map.get($us_prop) {
                        self.$us_field = $us_norm(v);
                    }
                )*
                $(
                    if let Some(v) = map.get($ub_prop) {
                        self.$ub_field = v.eq_ignore_ascii_case("true");
                    }
                )*
                $(
                    if let Some(n) = map.get($uu_prop).and_then(|v| parse_prop_u32_clamped(v, $uu_min, $uu_max)) {
                        self.$uu_field = n;
                    }
                )*
                $(
                    if let Some(n) = map.get($uc_prop).and_then(|v| parse_prop_argb_i32(v)) {
                        self.$uc_field = n;
                    }
                )*
                $(
                    if let Some(v) = map.get($uf_prop).and_then(|raw| raw.trim().parse::<f32>().ok()) {
                        self.$uf_field = sanitize_f32(v, $uf_min, $uf_max, $uf_def);
                    }
                )*
                $(
                    if let Some(v) = map.get($eb_prop) {
                        self.$eb_field = v.eq_ignore_ascii_case("true");
                    }
                )*
                $(
                    if let Some(n) = map.get($ei_prop).and_then(|v| v.parse::<i32>().ok()) {
                        self.$ei_field = n;
                    }
                )*
                if let Some(dm) = map.get("displayMode") {
                    self.display_mode = normalize_display_mode(dm);
                    self.borderless_fullscreen = self.display_mode == "borderless";
                } else if map.contains_key("borderlessFullscreen") {
                    self.display_mode = if self.borderless_fullscreen {
                        "borderless".to_owned()
                    } else {
                        "windowed".to_owned()
                    };
                }
            }

            fn populate_properties_map<'a>(&'a self, map: &mut BTreeMap<&'a str, Cow<'a, str>>) {
                let b_str = |b: bool| Cow::Borrowed(if b { "true" } else { "false" });
                map.insert("activeProfile", Cow::Borrowed(self.active_profile.id()));
                map.insert("language", Cow::Owned(normalize_language(&self.language)));
                map.insert("displayMode", Cow::Owned(normalize_display_mode(&self.display_mode)));
                $(map.insert($us_prop, Cow::Owned($us_norm(&self.$us_field)));)*
                $(map.insert($ub_prop, b_str(self.$ub_field));)*
                $(map.insert($uu_prop, Cow::Owned(self.$uu_field.clamp($uu_min, $uu_max).to_string()));)*
                $(map.insert($uc_prop, Cow::Owned(self.$uc_field.to_string()));)*
                $(map.insert($uf_prop, Cow::Owned(format_prop_f32(self.$uf_field, $uf_min, $uf_max, $uf_def)));)*
                $(map.insert($eb_prop, b_str(self.$eb_field));)*
                $(map.insert($ei_prop, Cow::Owned(self.$ei_field.clamp($ei_min, $ei_max).to_string()));)*
            }
        }
    };
}

for_each_pure_setting!(impl_pure_settings_generated);

impl PureClientSettings {
    pub fn apply_profile(&mut self, profile: PureProfile) {
        if profile == PureProfile::Custom {
            self.active_profile = PureProfile::Custom;
            return;
        }
        self.enabled = true;
        self.disable_gl_error_checks = true;
        self.hardware_region_vao = true;
        self.region_multi_draw = true;
        self.lazy_terrain_setup = true;
        self.fast_item_render = true;
        self.fast_baked_item_models = true;
        self.skip_void_fog_loop = true;
        self.fast_fbo_blit = true;
        self.fast_frustum_pvertex = true;
        self.async_skin_upload_pacing = true;
        self.fast_scoreboard = true;
        self.hud_cache = true;
        self.fast_armor_stands = true;
        self.fast_item_frames = true;
        self.tile_entity_frustum_culling = true;
        self.particle_frustum_culling = true;
        self.fast_skull_rendering = true;
        self.fast_font_renderer = true;
        self.fast_biome_colors = true;
        self.zero_alloc_smooth_lighting = true;
        self.fast_world_vertex_sort = true;
        self.disable_world_load_gc = true;
        self.multi_threaded_chunk_build = true;
        self.chunk_worker_threads = 0;
        self.unfocused_fps_limiter = true;
        self.unfocused_fps_limit = 30;

        let (opt, skip_skylight, item_dist, ent_dist, tile_dist, particles) = match profile {
            PureProfile::Fps => (true, true, 36, 48, 32, 250),
            PureProfile::Balanced => (true, false, 48, 64, 48, 1000),
            PureProfile::Quality => (false, false, 96, 128, 128, 4000),
            PureProfile::Custom => {
                self.active_profile = PureProfile::Custom;
                return;
            }
        };
        self.smart_animations = opt;
        self.limit_distant_glint = opt;
        self.disable_vignette = opt;
        self.entity_distance_culling = opt;
        self.entity_occlusion_culling = opt;
        self.tile_entity_distance_culling = opt;
        self.fast_particle_physics = opt;
        self.fast_block_break_particles = opt;
        self.fast_nametags = opt;
        self.fast_player_rendering = opt;
        self.fast_sign_text = opt;
        self.island_core_culling = opt;
        self.smart_chunk_updates = opt;
        self.menu_world_unload = opt;
        self.skip_client_skylight_updates = skip_skylight;
        self.max_item_frame_distance = item_dist;
        self.max_entity_render_distance = ent_dist;
        self.max_tile_entity_render_distance = tile_dist;
        self.max_particles_per_layer = particles;
        self.active_profile = profile;
    }

    pub fn load_from_game_dir(game_dir: &str) -> Self {
        let mut s = Self::default();
        let path = Path::new(game_dir).join("config").join("purefps.properties");
        let Ok(raw) = std::fs::read_to_string(&path) else {
            return s;
        };

        let mut map = BTreeMap::new();
        for line in raw.lines() {
            let trimmed = line.trim();
            if trimmed.is_empty() || trimmed.starts_with('#') || trimmed.starts_with('!') {
                continue;
            }
            if let Some((k, v)) = trimmed.split_once('=') {
                map.insert(k.trim().to_owned(), v.trim().to_owned());
            }
        }

        s.apply_properties_map(&map);
        s.sanitize_bounds();
        s.extra_props = map;
        s
    }

    pub fn save_to_game_dir(&self, game_dir: &str) -> Result<(), String> {
        let config_dir = Path::new(game_dir).join("config");
        std::fs::create_dir_all(&config_dir)
            .map_err(|e| format!("Création dossier config: {e}"))?;
        let path = config_dir.join("purefps.properties");

        let mut map: BTreeMap<&str, Cow<'_, str>> = self
            .extra_props
            .iter()
            .map(|(k, v)| (k.as_str(), Cow::Borrowed(v.as_str())))
            .collect();
        self.populate_properties_map(&mut map);

        let mut out = String::with_capacity(map.len() * 32 + 48);
        out.push_str("# MashClient ");
        out.push_str(CONFIG_SCHEMA_VERSION);
        out.push_str(" Configuration\n");
        for (k, v) in &map {
            let is_valid_key_char =
                |c: char| !c.is_control() && !matches!(c, '=' | ':' | '#' | '!' | '\r' | '\n');
            if !k.chars().any(is_valid_key_char) {
                continue;
            }
            for c in k.chars().filter(|&c| is_valid_key_char(c)) {
                out.push(c);
            }
            out.push('=');
            for c in v.chars().filter(|&c| !matches!(c, '\r' | '\n' | '\0')) {
                out.push(c);
            }
            out.push('\n');
        }
        write_file_atomic(&path, &out, false)
            .map_err(|e| format!("Écriture purefps.properties: {e}"))?;

        // VSync, plafond de FPS et VBO appartiennent au joueur : seul `fullscreen:` suit `display_mode`.
        self.sync_options_txt_fullscreen(game_dir);
        Ok(())
    }

    /// Synchronise uniquement la clé `fullscreen:` de `options.txt` avec `display_mode`
    /// (`fullscreen:true` uniquement en mode `"fullscreen"`, `fullscreen:false` sinon).
    pub fn sync_options_txt_fullscreen(&self, game_dir: &str) {
        let options_path = Path::new(game_dir).join("options.txt");
        let Ok(existing) = std::fs::read_to_string(&options_path) else {
            return;
        };
        let updated = merge_options_txt(&existing, &[self.fullscreen_option()]);
        if updated != existing {
            let _ = write_file_atomic(&options_path, &updated, false);
        }
    }

    fn fullscreen_option(&self) -> (&'static str, String) {
        let fs = normalize_display_mode(&self.display_mode) == "fullscreen";
        ("fullscreen", fs.to_string())
    }

    /// Applique à `options.txt` les réglages graphiques Minecraft du profil choisi (action explicite
    /// du joueur), à l'identique de `PureFPSConfig.applyVanillaGraphicsForProfile` côté mod.
    /// Le profil FPS ramène aussi la distance de rendu à 8 chunks si elle est plus élevée.
    pub fn apply_profile_to_options_txt(&self, game_dir: &str) {
        let options_path = Path::new(game_dir).join("options.txt");
        let existing = std::fs::read_to_string(&options_path).unwrap_or_default();
        let mut rules: Vec<(&str, String)> = match self.active_profile {
            PureProfile::Fps => vec![
                ("fancyGraphics", "false".into()),
                ("ao", "0".into()),
                ("renderClouds", "false".into()),
                ("particles", "2".into()),
                ("entityShadows", "false".into()),
            ],
            PureProfile::Balanced => vec![
                ("fancyGraphics", "false".into()),
                ("ao", "1".into()),
                ("renderClouds", "false".into()),
                ("particles", "1".into()),
                ("entityShadows", "false".into()),
            ],
            PureProfile::Quality => vec![
                ("fancyGraphics", "true".into()),
                ("ao", "2".into()),
                ("renderClouds", "true".into()),
                ("particles", "0".into()),
                ("entityShadows", "true".into()),
            ],
            PureProfile::Custom => return,
        };
        rules.push(("useVbo", "true".into()));
        if self.active_profile != PureProfile::Quality {
            rules.push(("enableVsync", "false".into()));
            rules.push(("maxFps", "260".into()));
        }
        if self.active_profile == PureProfile::Fps
            && read_option_i32(&existing, "renderDistance").unwrap_or(12) > FPS_RENDER_DISTANCE
        {
            rules.push(("renderDistance", FPS_RENDER_DISTANCE.to_string()));
        }
        rules.push(self.fullscreen_option());
        let updated = merge_options_txt(&existing, &rules);
        if updated != existing {
            let _ = write_file_atomic(&options_path, &updated, false);
        }
    }
}

/// Distance de rendu (chunks) conseillée pour les très hauts FPS en 1.8.9.
const FPS_RENDER_DISTANCE: i32 = 8;
/// Au-delà, le coût GPU explose en 1.8.9 (surface ~ carré de la distance).
const HEAVY_RENDER_DISTANCE: i32 = 12;
const OPTIONS_READY_MARKER: &str = ".mash_options_v1";

/// Valeurs de départ 1.8.9 orientées FPS : elles complètent les clés absentes, sans écraser un choix existant.
const TUNED_OPTIONS_189: &[(&str, &str)] = &[
    ("renderDistance", "8"),
    ("fancyGraphics", "false"),
    ("ao", "1"),
    ("renderClouds", "false"),
    ("particles", "1"),
    ("entityShadows", "false"),
    ("mipmapLevels", "4"),
];

fn option_value<'a>(raw: &'a str, key: &str) -> Option<&'a str> {
    raw.lines()
        .find_map(|l| l.strip_prefix(key)?.strip_prefix(':'))
        .map(str::trim)
}

fn read_option_i32(raw: &str, key: &str) -> Option<i32> {
    option_value(raw, key)?.parse().ok()
}

/// Remplace (ou ajoute) les clés de `rules` dans un `options.txt`, en gardant toutes les autres lignes.
fn merge_options_txt(existing: &str, rules: &[(&str, String)]) -> String {
    let mut out = String::with_capacity(existing.len() + rules.len() * 24);
    let mut seen = vec![false; rules.len()];
    for line in existing.lines() {
        let key = line.split(':').next().unwrap_or("");
        if let Some(i) = rules.iter().position(|(k, _)| *k == key) {
            if !seen[i] {
                seen[i] = true;
                out.push_str(&format!("{key}:{}\n", rules[i].1));
            }
        } else {
            out.push_str(line);
            out.push('\n');
        }
    }
    for (i, (k, v)) in rules.iter().enumerate() {
        if !seen[i] {
            out.push_str(&format!("{k}:{v}\n"));
        }
    }
    out
}

/// Convertit un `options.txt` de Minecraft moderne (1.9+, ligne `version:`) vers la 1.8.9.
/// Seuls les réglages de confort compatibles sont repris : distance de rendu, graphismes et touches
/// modernes sont soit très coûteux, soit illisibles en 1.8.9.
fn convert_modern_options_txt(raw: &str) -> String {
    const PORTABLE: &[&str] = &[
        "invertYMouse",
        "mouseSensitivity",
        "fov",
        "gamma",
        "guiScale",
        "chatVisibility",
        "chatColors",
        "chatLinks",
        "chatOpacity",
    ];
    let mut out = String::new();
    for line in raw.lines() {
        let Some((k, v)) = line.split_once(':') else {
            continue;
        };
        let legacy_key = k.starts_with("key_") && v.trim().parse::<i32>().is_ok();
        // Les options à valeur textuelle (ex. fov:"NORMAL") ne sont pas relisibles par la 1.8.9.
        let numeric_or_bool = v.trim().parse::<f64>().is_ok() || matches!(v.trim(), "true" | "false");
        if legacy_key
            || ((PORTABLE.contains(&k) || k.starts_with("soundCategory_")) && numeric_or_bool)
        {
            out.push_str(line.trim_end());
            out.push('\n');
        } else if k == "lang" {
            // `fr_fr` (moderne) -> `fr_FR` (1.8.9)
            if let Some((a, b)) = v.trim().trim_matches('"').split_once('_') {
                out.push_str(&format!("lang:{}_{}\n", a, b.to_ascii_uppercase()));
            }
        }
    }
    out
}

fn is_modern_options_txt(raw: &str) -> bool {
    option_value(raw, "version").is_some()
}

/// Prépare `options.txt` UNE SEULE FOIS par dossier de jeu : débride VSync / plafond de FPS et complète
/// les réglages absents. Ensuite, le fichier appartient entièrement au joueur.
pub fn prepare_options_txt_once(game_dir: &str) {
    let root = Path::new(game_dir);
    let marker = root.join("config").join(OPTIONS_READY_MARKER);
    if marker.exists() {
        return;
    }
    let options_path = root.join("options.txt");
    let mut raw = std::fs::read_to_string(&options_path).unwrap_or_default();
    if is_modern_options_txt(&raw) {
        raw = convert_modern_options_txt(&raw);
    }
    let mut rules: Vec<(&str, String)> = TUNED_OPTIONS_189
        .iter()
        .filter(|(k, _)| option_value(&raw, k).is_none())
        .map(|(k, v)| (*k, (*v).to_owned()))
        .collect();
    rules.push(("useVbo", "true".to_owned()));
    rules.push(("enableVsync", "false".to_owned()));
    if read_option_i32(&raw, "maxFps").is_none_or(|v| v <= 240) {
        rules.push(("maxFps", "260".to_owned()));
    }
    let updated = merge_options_txt(&raw, &rules);
    if write_file_atomic(&options_path, &updated, false).is_ok() {
        let _ = std::fs::create_dir_all(root.join("config"));
        let _ = write_file_atomic(&marker, "1\n", false);
    }
}

/// Réglages Minecraft actifs qui font chuter les FPS, en clair, pour le journal du launcher.
pub fn heavy_options_report(game_dir: &str, french: bool) -> Vec<String> {
    let raw = std::fs::read_to_string(Path::new(game_dir).join("options.txt")).unwrap_or_default();
    let mut out = Vec::new();
    if let Some(rd) = read_option_i32(&raw, "renderDistance").filter(|v| *v > HEAVY_RENDER_DISTANCE) {
        out.push(if french {
            format!("Distance de rendu élevée ({rd} chunks) : passez à {FPS_RENDER_DISTANCE} pour beaucoup plus de FPS")
        } else {
            format!("High render distance ({rd} chunks): use {FPS_RENDER_DISTANCE} for far more FPS")
        });
    }
    if option_value(&raw, "enableVsync") == Some("true") {
        out.push(
            if french { "VSync activée : FPS limités à la fréquence de l'écran" } else { "VSync is on: FPS capped to the display refresh rate" }
                .to_owned(),
        );
    }
    if let Some(cap) = read_option_i32(&raw, "maxFps").filter(|v| *v < 260) {
        out.push(if french { format!("Limite de FPS réglée à {cap}") } else { format!("FPS limit set to {cap}") });
    }
    if option_value(&raw, "fancyGraphics") == Some("true") {
        out.push(
            if french { "Graphismes « Détaillés » actifs : plus coûteux que « Rapides »" } else { "Fancy graphics are on: costlier than Fast" }
                .to_owned(),
        );
    }
    out
}

/// Lit un fichier JSON ; s'il est illisible, en garde une copie `.corrupt.bak` avant de repartir à neuf.
fn read_json_or_backup<T: serde::de::DeserializeOwned>(path: &Path) -> Option<T> {
    let raw = std::fs::read(path).ok()?;
    match serde_json::from_slice::<T>(&raw) {
        Ok(v) => Some(v),
        Err(e) => {
            if !raw.is_empty() {
                let backup = crate::fs_utils::with_appended_ext(path, "corrupt.bak");
                let _ = std::fs::copy(path, &backup);
                eprintln!(
                    "[MashClient] {} illisible ({e}) : copie conservée dans {}",
                    path.display(),
                    backup.display()
                );
            }
            None
        }
    }
}

pub fn empty_modules_json() -> serde_json::Value {
    serde_json::json!({ "client": "MashClient", "version": CONFIG_SCHEMA_VERSION, "modules": {} })
}

fn normalize_modules_root(
    root: &mut serde_json::Value,
) -> Option<&mut serde_json::Map<String, serde_json::Value>> {
    if !root.is_object() {
        *root = empty_modules_json();
    }
    let obj = root.as_object_mut()?;
    obj.insert("client".to_owned(), serde_json::Value::String("MashClient".to_owned()));
    obj.insert(
        "version".to_owned(),
        serde_json::Value::String(CONFIG_SCHEMA_VERSION.to_owned()),
    );
    if !obj.get("modules").is_some_and(serde_json::Value::is_object) {
        obj.insert("modules".to_owned(), serde_json::json!({}));
    }
    obj.get_mut("modules").and_then(serde_json::Value::as_object_mut)
}

pub fn load_modules_json(game_dir: &str) -> serde_json::Value {
    let path = Path::new(game_dir).join("config").join("mashclient_modules.json");
    let mut root = read_json_or_backup::<serde_json::Value>(&path)
        .filter(|v| v.is_object())
        .unwrap_or_else(empty_modules_json);
    let _ = normalize_modules_root(&mut root);
    root
}

pub fn save_modules_json(game_dir: &str, data: &serde_json::Value) -> Result<(), String> {
    let config_dir = Path::new(game_dir).join("config");
    std::fs::create_dir_all(&config_dir).map_err(|e| format!("Création dossier config: {e}"))?;
    let mut normalized = if data.is_object() { data.clone() } else { empty_modules_json() };
    let _ = normalize_modules_root(&mut normalized);
    let json = serde_json::to_string_pretty(&normalized)
        .map_err(|e| format!("Sérialisation mashclient_modules.json: {e}"))?;
    write_file_atomic(&config_dir.join("mashclient_modules.json"), &json, false)
        .map_err(|e| format!("Écriture mashclient_modules.json: {e}"))
}

fn ensure_mod_obj<'a>(
    mods_map: &'a mut serde_json::Map<String, serde_json::Value>,
    mod_id: &str,
) -> Option<&'a mut serde_json::Map<String, serde_json::Value>> {
    let entry = mods_map
        .entry(mod_id.to_owned())
        .or_insert_with(|| serde_json::Value::Object(serde_json::Map::new()));
    if !entry.is_object() {
        *entry = serde_json::Value::Object(serde_json::Map::new());
    }
    entry.as_object_mut()
}

fn set_mod_enabled_in_map(
    mods_map: &mut serde_json::Map<String, serde_json::Value>,
    mod_id: &str,
    enabled: bool,
) {
    if let Some(m) = ensure_mod_obj(mods_map, mod_id) {
        m.insert("enabled".to_owned(), serde_json::Value::Bool(enabled));
    }
}

fn set_mod_setting_in_map(
    mods_map: &mut serde_json::Map<String, serde_json::Value>,
    mod_id: &str,
    setting_key: &str,
    val: serde_json::Value,
) {
    let Some(m) = ensure_mod_obj(mods_map, mod_id) else {
        return;
    };
    if !m.get("settings").is_some_and(serde_json::Value::is_object) {
        m.insert("settings".to_owned(), serde_json::json!({}));
    }
    if let Some(s_obj) = m.get_mut("settings").and_then(serde_json::Value::as_object_mut) {
        s_obj.insert(setting_key.to_owned(), val);
    }
}

/// Source unique de vérité pour la synchronisation bidirectionnelle `PureClientSettings` <-> `mashclient_modules.json`.
macro_rules! define_module_bidirectional_sync {
    (
        ui_toggles: [$(($ui_id:literal => $ui_field:ident)),* $(,)?],
        engine_toggles: [$(($eng_id:literal => $eng_field:ident $(+ $eng_extra:ident)*)),* $(,)?],
        int_settings: [$(($si_id:literal, $si_key:literal => $si_field:ident, $si_min:expr, $si_max:expr)),* $(,)?],
        bool_settings: [$(($sb_id:literal, $sb_key:literal => $sb_field:ident, engine: $sb_eng:literal)),* $(,)?],
        inverted_bool_settings: [$(($ib_id:literal, $ib_key:literal => $ib_field:ident, engine: $ib_eng:literal)),* $(,)?],
    ) => {
        /// Synchronise les réglages `PureClientSettings` (`purefps.properties`) vers l'arbre JSON des modules (`mashclient_modules.json`).
        pub fn sync_pure_settings_to_modules_json(
            settings: &PureClientSettings,
            root: &mut serde_json::Value,
        ) {
            let Some(mods) = normalize_modules_root(root) else {
                return;
            };
            $(set_mod_enabled_in_map(mods, $eng_id, settings.$eng_field);)*
            $(set_mod_enabled_in_map(mods, $ui_id, settings.$ui_field);)*
            $(set_mod_setting_in_map(mods, $si_id, $si_key, serde_json::json!(settings.$si_field));)*
            $(set_mod_setting_in_map(mods, $sb_id, $sb_key, serde_json::json!(settings.$sb_field));)*
            $(set_mod_setting_in_map(mods, $ib_id, $ib_key, serde_json::json!(!settings.$ib_field));)*
            if settings.static_fov {
                set_mod_enabled_in_map(mods, "pvp_fov", true);
            }
            if settings.transparent_chat {
                set_mod_enabled_in_map(mods, "hyp_chat_pro", true);
            }
        }

        /// Répercute la modification d'un module (`mashclient_modules.json`) vers `PureClientSettings` (`purefps.properties`).
        pub fn apply_module_entry_to_pure_settings(
            mod_id: &str,
            entry: &serde_json::Value,
            settings: &mut PureClientSettings,
        ) {
            let mut engine_edited = false;
            let entry_enabled = entry.get("enabled").and_then(serde_json::Value::as_bool);
            if let Some(en) = entry_enabled {
                match mod_id {
                    $($ui_id => settings.$ui_field = en,)*
                    $($eng_id => {
                        settings.$eng_field = en;
                        $(settings.$eng_extra = en;)*
                        engine_edited = true;
                    })*
                    _ => {}
                }
                if mod_id == "wld_borderless" {
                    if en {
                        settings.display_mode = "borderless".to_owned();
                    } else if settings.display_mode == "borderless" {
                        settings.display_mode = "windowed".to_owned();
                    }
                }
                if mod_id == "pvp_fov" && !en {
                    settings.static_fov = false;
                }
                if mod_id == "hyp_chat_pro" && !en {
                    settings.transparent_chat = false;
                }
            }
            if let Some(cfg) = entry.get("settings").and_then(serde_json::Value::as_object) {
                $(
                    if mod_id == $si_id {
                        if let Some(n) = cfg.get($si_key).and_then(parse_json_i32) {
                            settings.$si_field = n.clamp($si_min, $si_max);
                            engine_edited = true;
                        }
                    }
                )*
                $(
                    if mod_id == $sb_id {
                        if let Some(b) = cfg.get($sb_key).and_then(serde_json::Value::as_bool) {
                            if $sb_id != "hyp_chat_pro" || entry_enabled != Some(false) {
                                settings.$sb_field = b;
                            }
                            if $sb_eng {
                                engine_edited = true;
                            }
                        }
                    }
                )*
                $(
                    if mod_id == $ib_id {
                        if let Some(b) = cfg.get($ib_key).and_then(serde_json::Value::as_bool) {
                            if $ib_id != "pvp_fov" || entry_enabled != Some(false) {
                                settings.$ib_field = !b;
                            }
                            if $ib_eng {
                                engine_edited = true;
                            }
                        }
                    }
                )*
            }
            if engine_edited {
                settings.active_profile = PureProfile::Custom;
            }
        }
    };
}

define_module_bidirectional_sync! {
    ui_toggles: [
        ("pvp_toggle_sprint" => toggle_sprint),
        ("pvp_zoom" => zoom_enabled),
        ("pvp_low_fire" => low_fire),
        ("pvp_no_hurtcam" => no_hurt_cam),
        ("vis_fullbright" => fullbright),
        ("vis_tnt_timer" => tnt_timer),
        ("vis_gui_font_hd" => smooth_client_font),
        ("wld_borderless" => borderless_fullscreen),
        ("wld_custom_main_menu" => custom_main_menu),
        ("wld_f3_enhancer" => show_f3_stats),
        ("hud_fps" => hud_fps_cps),
        ("hud_ping" => hud_ping),
        ("hud_sprint" => hud_sprint_status),
        ("hud_keystrokes" => hud_keystrokes),
        ("hud_armor" => hud_armor),
    ],
    engine_toggles: [
        ("eng_region_multidraw" => region_multi_draw + hardware_region_vao),
        ("eng_island_core_cull" => island_core_culling),
        ("eng_smart_chunk_updates" => smart_chunk_updates),
        ("eng_menu_world_unload" => menu_world_unload),
        ("eng_lazy_terrain_bfs" => lazy_terrain_setup),
        ("eng_frustum_pvertex" => fast_frustum_pvertex),
        ("eng_fbo_blit_gl30" => fast_fbo_blit),
        ("eng_no_gl_error" => disable_gl_error_checks),
        ("eng_smart_animations" => smart_animations),
        ("eng_entity_culling" => entity_distance_culling),
        ("eng_item_frame_opt" => fast_item_frames),
        ("eng_player_opt" => fast_player_rendering),
        ("eng_baked_items" => fast_baked_item_models + fast_item_render),
        ("eng_tile_culling" => tile_entity_frustum_culling + tile_entity_distance_culling),
        ("eng_skull_cache" => fast_skull_rendering),
        ("eng_fast_font" => fast_font_renderer),
        ("eng_fast_scoreboard_gpu" => fast_scoreboard),
        ("eng_particle_engine" => particle_frustum_culling + fast_particle_physics + fast_block_break_particles),
        ("eng_armor_stand_opt" => fast_armor_stands),
        ("eng_biome_cache" => fast_biome_colors),
        ("eng_smooth_lighting_zero" => zero_alloc_smooth_lighting),
        ("eng_quad_radix_sort" => fast_world_vertex_sort),
        ("eng_chunk_threads" => multi_threaded_chunk_build),
        ("eng_skin_pacing" => async_skin_upload_pacing),
        ("eng_distant_glint" => limit_distant_glint),
        ("eng_void_fog_skip" => skip_void_fog_loop),
        ("eng_world_gc_guard" => disable_world_load_gc),
        ("eng_unfocused_saver" => unfocused_fps_limiter),
        ("vis_vignette_ctrl" => disable_vignette),
        ("vis_bed_hide_plates" => fast_sign_text),
        ("vis_nametags" => fast_nametags),
    ],
    int_settings: [
        ("eng_entity_culling", "max_dist" => max_entity_render_distance, 16, 160),
        ("eng_item_frame_opt", "max_dist" => max_item_frame_distance, 16, 160),
        ("eng_tile_culling", "max_dist" => max_tile_entity_render_distance, 16, 160),
        ("eng_particle_engine", "max_particles" => max_particles_per_layer, 100, 4000),
        ("eng_chunk_threads", "threads" => chunk_worker_threads, 0, 8),
        ("eng_unfocused_saver", "fps_cap" => unfocused_fps_limit, 5, 60),
    ],
    bool_settings: [
        ("eng_entity_culling", "occlusion" => entity_occlusion_culling, engine: true),
        ("eng_smooth_lighting_zero", "skip_skylight" => skip_client_skylight_updates, engine: true),
        ("wld_borderless", "dwm_safe_plus1" => borderless_dwm_safe, engine: false),
        ("wld_custom_main_menu", "black_hole_sound" => black_hole_menu_sound, engine: false),
        ("pvp_zoom", "cinematic_cam" => zoom_smooth_camera, engine: false),
        ("hyp_chat_pro", "transparent_bg" => transparent_chat, engine: false),
        ("vis_nametags", "transparent_bg" => transparent_nametags, engine: false),
    ],
    inverted_bool_settings: [
        ("pvp_fov", "dynamic_fov" => static_fov, engine: false),
    ],
}

/// Active le style visuel global HUD et bascule `hud_use_global = true` sur tous les
/// modules HUD fournis ainsi que sur toute entrée `hud_*` déjà présente dans `modules_json`.
pub fn apply_global_hud_style_to_all_modules(
    settings: &mut PureClientSettings,
    modules_json: &mut serde_json::Value,
    hud_mod_ids: &[&str],
) -> usize {
    settings.global_hud_style_enabled = true;
    let Some(mods) = normalize_modules_root(modules_json) else {
        return 0;
    };
    let mut target_ids: Vec<String> = mods
        .keys()
        .filter(|k| k.starts_with("hud_"))
        .cloned()
        .collect();
    for &id in hud_mod_ids {
        let trimmed = id.trim();
        if trimmed.starts_with("hud_") && !target_ids.iter().any(|k| k == trimmed) {
            target_ids.push(trimmed.to_owned());
        }
    }
    let count = target_ids.len();
    for mod_id in target_ids {
        set_mod_setting_in_map(
            mods,
            &mod_id,
            "hud_use_global",
            serde_json::Value::Bool(true),
        );
    }
    count
}

/// Sauvegarde `purefps.properties` PUIS `mashclient_modules.json` afin que l'horodatage de
/// `mashclient_modules.json` soit toujours >= `purefps.properties` au chargement de `MashModules`.
pub fn save_all_client_configs(
    game_dir: &str,
    settings: &PureClientSettings,
    modules_json: &serde_json::Value,
) -> Result<(), String> {
    settings.save_to_game_dir(game_dir)?;
    save_modules_json(game_dir, modules_json)
}

pub fn app_storage_dir() -> PathBuf {
    static MIGRATE_ONCE: std::sync::Once = std::sync::Once::new();
    let base = resolve_user_appdata();
    let purefps_dir = Path::new(&base).join(".PureFPS");
    MIGRATE_ONCE.call_once(|| {
        let _ = std::fs::create_dir_all(&purefps_dir);
        let _ = std::fs::remove_file(purefps_dir.join("updater_token.txt"));
        for legacy_name in ["MashClient", "PureClient"] {
            let legacy_dir = Path::new(&base).join(legacy_name);
            if !legacy_dir.is_dir() {
                continue;
            }
            let _ = std::fs::remove_file(legacy_dir.join("updater_token.txt"));
            for fname in [
                "launcher.json",
                "accounts.json",
                "account.json",
                "custom_profiles.json",
                "ms_client_id.txt",
            ] {
                let src = legacy_dir.join(fname);
                let dst = purefps_dir.join(fname);
                if is_regular_file(&src) && !dst.exists() {
                    if matches!(fname, "accounts.json" | "account.json") {
                        if let Ok(raw) = std::fs::read_to_string(&src) {
                            if write_restricted_file(&dst, &raw).is_ok() {
                                // Supprime les anciennes copies en clair après migration sécurisée
                                let _ = std::fs::remove_file(&src);
                            }
                        }
                    } else {
                        let _ = std::fs::copy(&src, &dst);
                    }
                }
            }
            let src_runtimes = legacy_dir.join("runtimes");
            if src_runtimes.is_dir() {
                copy_dir_recursive_if_missing(&src_runtimes, &purefps_dir.join("runtimes"), 0);
            }
        }
    });
    purefps_dir
}

fn copy_dir_recursive_if_missing(src: &Path, dst: &Path, depth: usize) {
    if depth >= MAX_MIGRATION_COPY_DEPTH {
        return;
    }
    let Ok(entries) = std::fs::read_dir(src) else {
        return;
    };
    let _ = std::fs::create_dir_all(dst);
    for entry in entries.flatten() {
        let Ok(ft) = entry.file_type() else {
            continue;
        };
        if ft.is_symlink() {
            continue;
        }
        let p = entry.path();
        let d = dst.join(entry.file_name());
        if ft.is_dir() {
            copy_dir_recursive_if_missing(&p, &d, depth + 1);
        } else if ft.is_file() && !d.exists() {
            let _ = std::fs::copy(&p, &d);
        }
    }
}

fn migrate_legacy_game_dir_contents(src_game_dir: &Path, dst_game_dir: &Path, copy_mods: bool) {
    if !src_game_dir.is_dir() || src_game_dir == dst_game_dir {
        return;
    }
    for sub in ["config", "mods", "resourcepacks"] {
        let _ = std::fs::create_dir_all(dst_game_dir.join(sub));
    }

    for rel in [
        "config/purefps.properties",
        "config/mashclient_modules.json",
        "options.txt",
        "servers.dat",
    ] {
        let s = src_game_dir.join(rel);
        let d = dst_game_dir.join(rel);
        if is_regular_file(&s) && !d.exists() {
            let _ = std::fs::copy(&s, &d);
        }
    }

    copy_dir_recursive_if_missing(
        &src_game_dir.join("resourcepacks"),
        &dst_game_dir.join("resourcepacks"),
        0,
    );

    if copy_mods {
        if let Ok(entries) = std::fs::read_dir(src_game_dir.join("mods")) {
            let dst_mods = dst_game_dir.join("mods");
            for entry in entries.flatten() {
                if !entry.file_type().is_ok_and(|ft| ft.is_file()) {
                    continue;
                }
                let dst_p = dst_mods.join(entry.file_name());
                if !dst_p.exists() {
                    let _ = std::fs::copy(entry.path(), &dst_p);
                }
            }
        }
    }
}

pub fn load_launcher_prefs() -> LauncherPrefs {
    let path = app_storage_dir().join("launcher.json");
    let mut prefs = read_json_or_backup::<LauncherPrefs>(&path).unwrap_or_default();
    prefs.sanitize();

    if prefs.quick_join_hypixel && prefs.selected_server.is_none() {
        prefs.selected_server = builtin_quick_servers().into_iter().next();
        prefs.quick_join_hypixel = false;
    }

    let appdata = resolve_user_appdata();
    let local_appdata = resolve_user_local_appdata();
    let (std_game, std_libs, std_assets) = detect_minecraft_189_dirs(&appdata, &local_appdata);
    let needs_purefps_migration = prefs.game_dir.trim().is_empty()
        || (!prefs.game_dir_user_set && !prefs.game_dir.to_ascii_lowercase().contains(".purefps"));
    if needs_purefps_migration {
        let old_game_path = PathBuf::from(&prefs.game_dir);
        migrate_legacy_game_dir_contents(&old_game_path, Path::new(&std_game), true);
        prefs.game_dir = std_game;
        prefs.libraries_dir = std_libs;
        prefs.assets_dir = std_assets;
        let _ = save_launcher_prefs(&prefs);
    } else {
        if prefs.libraries_dir.trim().is_empty() {
            prefs.libraries_dir = std_libs;
        }
        if prefs.assets_dir.trim().is_empty() {
            prefs.assets_dir = std_assets;
        }
    }

    let game_path = Path::new(&prefs.game_dir);
    for sub in ["config", "mods", "resourcepacks"] {
        let _ = std::fs::create_dir_all(game_path.join(sub));
    }

    // Seed options.txt, servers.dat, and resourcepacks from %APPDATA%\.minecraft if not yet present in .PureFPS
    // (never copy vanilla .minecraft/mods to avoid pulling incompatible modern Minecraft mods into 1.8.9)
    let vanilla_mc = Path::new(&appdata).join(".minecraft");
    if vanilla_mc.is_dir() && vanilla_mc != game_path {
        migrate_legacy_game_dir_contents(&vanilla_mc, game_path, false);
    }
    prepare_options_txt_once(&prefs.game_dir);

    let cur_java_file = Path::new(&prefs.java_path);
    let cur_probe = crate::runtimes::probe_java8_executable(cur_java_file);
    let cur_java_legacy = !cur_probe.is_java8
        || (cur_probe.update_version > 0 && cur_probe.update_version < 161)
        || !cur_probe.is_64bit;
    if !cur_java_file.is_file() || cur_java_legacy {
        let detected_java = detect_java8_path(&appdata, &local_appdata);
        let det_path = Path::new(&detected_java);
        if det_path.is_file() {
            let det_probe = crate::runtimes::probe_java8_executable(det_path);
            if !cur_java_file.is_file()
                || !cur_probe.is_java8
                || (det_probe.is_64bit && !cur_probe.is_64bit)
                || det_probe.update_version > cur_probe.update_version
            {
                prefs.java_path = detected_java;
            }
        }
    }

    prefs
}

pub fn load_launcher_prefs_readonly(dir: &Path) -> LauncherPrefs {
    let path = dir.join("launcher.json");
    let mut prefs = crate::fs_utils::read_regular_file_head_lossy(&path, 1024 * 1024)
        .and_then(|s| serde_json::from_str::<LauncherPrefs>(&s).ok())
        .unwrap_or_default();
    prefs.sanitize();
    prefs
}

pub fn save_launcher_prefs(prefs: &LauncherPrefs) -> Result<(), String> {
    let dir = app_storage_dir();
    std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
    let mut sanitized = prefs.clone();
    sanitized.sanitize();
    let json = serde_json::to_string_pretty(&sanitized).map_err(|e| e.to_string())?;
    write_file_atomic(&dir.join("launcher.json"), &json, false)
}

// ---------------------------------------------------------------------------
// Chiffrement au repos des jetons OAuth2 (Windows DPAPI / permissions 0600 Unix)
// ---------------------------------------------------------------------------

#[cfg(windows)]
mod token_crypto {
    use core::ffi::c_void;
    use std::ptr::{null, null_mut};

    const CRYPTPROTECT_UI_FORBIDDEN: u32 = 0x01;
    const DPAPI_PREFIX: &str = "dpapi:";

    #[repr(C)]
    #[allow(non_snake_case)]
    struct DATA_BLOB {
        cbData: u32,
        pbData: *mut u8,
    }

    #[link(name = "crypt32")]
    extern "system" {
        fn CryptProtectData(
            pDataIn: *mut DATA_BLOB,
            szDataDescr: *const u16,
            pOptionalEntropy: *mut DATA_BLOB,
            pvReserved: *mut c_void,
            pPromptStruct: *mut c_void,
            dwFlags: u32,
            pDataOut: *mut DATA_BLOB,
        ) -> i32;

        fn CryptUnprotectData(
            pDataIn: *mut DATA_BLOB,
            ppszDataDescr: *mut *mut u16,
            pOptionalEntropy: *mut DATA_BLOB,
            pvReserved: *mut c_void,
            pPromptStruct: *mut c_void,
            dwFlags: u32,
            pDataOut: *mut DATA_BLOB,
        ) -> i32;
    }

    #[link(name = "kernel32")]
    extern "system" {
        fn LocalFree(hMem: *mut c_void) -> *mut c_void;
    }

    fn zeroize_slice(buf: &mut [u8]) {
        for b in buf.iter_mut() {
            unsafe {
                core::ptr::write_volatile(b, 0);
            }
        }
        core::sync::atomic::compiler_fence(core::sync::atomic::Ordering::SeqCst);
    }

    pub fn protect(plaintext: &str) -> Result<String, String> {
        if plaintext.is_empty() || plaintext.starts_with(DPAPI_PREFIX) {
            return Ok(plaintext.to_owned());
        }
        let mut input = plaintext.as_bytes().to_vec();
        let cb_data = u32::try_from(input.len()).map_err(|_| {
            zeroize_slice(&mut input);
            "Jeton OAuth2 trop volumineux.".to_owned()
        })?;
        let mut in_blob = DATA_BLOB {
            cbData: cb_data,
            pbData: input.as_mut_ptr(),
        };
        let mut out_blob = DATA_BLOB {
            cbData: 0,
            pbData: null_mut(),
        };
        let ok = unsafe {
            CryptProtectData(
                &mut in_blob,
                null(),
                null_mut(),
                null_mut(),
                null_mut(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut out_blob,
            )
        };
        zeroize_slice(&mut input);
        if ok == 0 || out_blob.pbData.is_null() {
            return Err("Chiffrement Windows DPAPI impossible pour les jetons OAuth2.".to_owned());
        }
        let cipher_hex = unsafe {
            let slice = core::slice::from_raw_parts(out_blob.pbData, out_blob.cbData as usize);
            let encoded = crate::fs_utils::hex_encode_lower(slice);
            let _ = LocalFree(out_blob.pbData as *mut c_void);
            encoded
        };
        Ok(format!("{DPAPI_PREFIX}{cipher_hex}"))
    }

    pub fn unprotect(stored: &str) -> Option<String> {
        let Some(hex_body) = stored.strip_prefix(DPAPI_PREFIX) else {
            return Some(stored.to_owned());
        };
        let mut cipher = crate::fs_utils::hex_decode(hex_body)?;
        if cipher.is_empty() {
            return Some(String::new());
        }
        let cb_data = u32::try_from(cipher.len()).ok()?;
        let mut in_blob = DATA_BLOB {
            cbData: cb_data,
            pbData: cipher.as_mut_ptr(),
        };
        let mut out_blob = DATA_BLOB {
            cbData: 0,
            pbData: null_mut(),
        };
        let ok = unsafe {
            CryptUnprotectData(
                &mut in_blob,
                null_mut(),
                null_mut(),
                null_mut(),
                null_mut(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut out_blob,
            )
        };
        if ok == 0 {
            return None;
        }
        if out_blob.cbData == 0 {
            if !out_blob.pbData.is_null() {
                unsafe {
                    let _ = LocalFree(out_blob.pbData as *mut c_void);
                }
            }
            return Some(String::new());
        }
        if out_blob.pbData.is_null() {
            return None;
        }
        unsafe {
            let slice = core::slice::from_raw_parts_mut(out_blob.pbData, out_blob.cbData as usize);
            let res = String::from_utf8(slice.to_vec()).ok();
            zeroize_slice(slice);
            let _ = LocalFree(out_blob.pbData as *mut c_void);
            res
        }
    }

    pub fn is_protected(stored: &str) -> bool {
        stored.is_empty() || stored.starts_with(DPAPI_PREFIX)
    }
}

#[cfg(not(windows))]
mod token_crypto {
    pub fn protect(plaintext: &str) -> Result<String, String> {
        Ok(plaintext.to_owned())
    }

    pub fn unprotect(stored: &str) -> Option<String> {
        if stored.starts_with("dpapi:") {
            None
        } else {
            Some(stored.to_owned())
        }
    }

    pub fn is_protected(_stored: &str) -> bool {
        true
    }
}

fn write_file_atomic(path: &Path, content: &str, restricted: bool) -> Result<(), String> {
    crate::fs_utils::write_text_atomic(path, content, restricted).map_err(|e| e.to_string())
}

fn write_restricted_file(path: &Path, content: &str) -> Result<(), String> {
    write_file_atomic(path, content, true)
}

fn uuids_equal(a: &str, b: &str) -> bool {
    let mut ia = a.trim().bytes().filter(|&c| c != b'-');
    let mut ib = b.trim().bytes().filter(|&c| c != b'-');
    loop {
        match (ia.next(), ib.next()) {
            (Some(ca), Some(cb)) => {
                if !ca.eq_ignore_ascii_case(&cb) {
                    return false;
                }
            }
            (None, None) => return true,
            _ => return false,
        }
    }
}

// ---------------------------------------------------------------------------
// Multi-comptes Microsoft (`accounts.json` chiffré DPAPI + migration `account.json`)
// ---------------------------------------------------------------------------

fn load_account_store_in_dir_unlocked(dir: &Path) -> AccountStore {
    let mut store: AccountStore =
        read_json_or_backup(&dir.join("accounts.json")).unwrap_or_default();

    let mut needs_resave = false;
    let legacy_path = dir.join("account.json");
    if let Some(legacy) = std::fs::read_to_string(&legacy_path)
        .ok()
        .and_then(|s| serde_json::from_str::<MicrosoftAccount>(&s).ok())
    {
        if !store
            .accounts
            .iter()
            .any(|a| uuids_equal(&a.uuid, &legacy.uuid))
        {
            if store.active_uuid.is_none() {
                store.active_uuid = Some(legacy.uuid.clone());
            }
            store.accounts.push(legacy);
        }
        needs_resave = true;
    }

    let mut had_unprotect_failure = false;
    for acc in &mut store.accounts {
        for tok in [&mut acc.access_token, &mut acc.refresh_token] {
            if !token_crypto::is_protected(tok) {
                needs_resave = true;
            }
            match token_crypto::unprotect(tok) {
                Some(plain) => *tok = plain,
                None => {
                    had_unprotect_failure = true;
                    tok.clear();
                }
            }
        }
    }

    if !store.accounts.is_empty() {
        let valid_active = store
            .active_uuid
            .as_ref()
            .is_some_and(|act| store.accounts.iter().any(|a| uuids_equal(&a.uuid, act)));
        if !valid_active {
            store.active_uuid = Some(store.accounts[0].uuid.clone());
        }
    } else {
        store.active_uuid = None;
    }

    if needs_resave && !had_unprotect_failure && !store.accounts.is_empty() {
        let _ = save_account_store_in_dir_unlocked(dir, &store);
    }

    store
}

fn save_account_store_in_dir_unlocked(dir: &Path, store: &AccountStore) -> Result<(), String> {
    std::fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    let mut protected_store = store.clone();
    for acc in &mut protected_store.accounts {
        acc.access_token = token_crypto::protect(&acc.access_token)?;
        acc.refresh_token = token_crypto::protect(&acc.refresh_token)?;
    }
    let json = serde_json::to_string_pretty(&protected_store).map_err(|e| e.to_string())?;
    write_restricted_file(&dir.join("accounts.json"), &json)?;

    // Ne plus jamais persister de copie en clair dans l'ancien fichier `account.json`
    let _ = std::fs::remove_file(dir.join("account.json"));
    Ok(())
}

pub fn load_account_store_in_dir(dir: &Path) -> AccountStore {
    let _guard = lock_unpoisoned(&ACCOUNT_STORE_LOCK);
    load_account_store_in_dir_unlocked(dir)
}

pub fn load_account_store() -> AccountStore {
    load_account_store_in_dir(&app_storage_dir())
}

pub fn public_account_views(store: &AccountStore) -> Vec<PublicAccountView> {
    let active_id = store.active_uuid.as_deref().unwrap_or("");
    store
        .accounts
        .iter()
        .map(|a| PublicAccountView {
            username: a.username.clone(),
            uuid: a.uuid.clone(),
            active: !active_id.is_empty() && uuids_equal(&a.uuid, active_id),
            skin_head_data_url: None,
        })
        .collect()
}

pub fn load_microsoft_account_readonly(dir: &Path) -> Result<Option<MicrosoftAccount>, String> {
    let _guard = lock_unpoisoned(&ACCOUNT_STORE_LOCK);
    let accounts_path = dir.join("accounts.json");
    let mut store: AccountStore = match std::fs::read_to_string(&accounts_path) {
        Ok(raw) => serde_json::from_str::<AccountStore>(&raw)
            .map_err(|_| "Fichier accounts.json illisible.".to_owned())?,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => AccountStore::default(),
        Err(e) => return Err(format!("Lecture de accounts.json impossible : {e}")),
    };

    let legacy_path = dir.join("account.json");
    if let Some(legacy) = std::fs::read_to_string(&legacy_path)
        .ok()
        .and_then(|s| serde_json::from_str::<MicrosoftAccount>(&s).ok())
    {
        if !store
            .accounts
            .iter()
            .any(|a| uuids_equal(&a.uuid, &legacy.uuid))
        {
            if store.active_uuid.is_none() {
                store.active_uuid = Some(legacy.uuid.clone());
            }
            store.accounts.push(legacy);
        }
    }

    let pos = store
        .active_uuid
        .as_ref()
        .and_then(|act| store.accounts.iter().position(|a| uuids_equal(&a.uuid, act)))
        .unwrap_or(0);
    let Some(mut acc) = store.accounts.into_iter().nth(pos) else {
        return Ok(None);
    };
    acc.access_token = token_crypto::unprotect(&acc.access_token)
        .ok_or_else(|| "Impossible de déchiffrer le jeton Microsoft DPAPI en cache.".to_owned())?;
    acc.refresh_token = token_crypto::unprotect(&acc.refresh_token).unwrap_or_default();
    Ok(Some(acc))
}

pub fn load_microsoft_account_in_dir(dir: &Path) -> Option<MicrosoftAccount> {
    let store = load_account_store_in_dir(dir);
    if let Some(ref act) = store.active_uuid {
        if let Some(pos) = store
            .accounts
            .iter()
            .position(|a| uuids_equal(&a.uuid, act))
        {
            return store.accounts.into_iter().nth(pos);
        }
    }
    store.accounts.into_iter().next()
}

pub fn load_microsoft_account() -> Option<MicrosoftAccount> {
    load_microsoft_account_in_dir(&app_storage_dir())
}

pub fn upsert_microsoft_account_in_dir(dir: &Path, acc: &MicrosoftAccount) -> Result<(), String> {
    let _guard = lock_unpoisoned(&ACCOUNT_STORE_LOCK);
    let mut store = load_account_store_in_dir_unlocked(dir);
    if let Some(existing) = store
        .accounts
        .iter_mut()
        .find(|a| uuids_equal(&a.uuid, &acc.uuid))
    {
        *existing = acc.clone();
    } else {
        store.accounts.push(acc.clone());
    }
    store.active_uuid = Some(acc.uuid.clone());
    save_account_store_in_dir_unlocked(dir, &store)
}

/// Met à jour les jetons d'un compte déjà enregistré, sans changer le compte actif.
/// Renvoie `false` si le compte a été retiré entre-temps : il n'est alors pas recréé.
pub fn update_existing_microsoft_account_in_dir(
    dir: &Path,
    acc: &MicrosoftAccount,
) -> Result<bool, String> {
    let _guard = lock_unpoisoned(&ACCOUNT_STORE_LOCK);
    let mut store = load_account_store_in_dir_unlocked(dir);
    let Some(existing) = store.accounts.iter_mut().find(|a| uuids_equal(&a.uuid, &acc.uuid)) else {
        return Ok(false);
    };
    *existing = acc.clone();
    save_account_store_in_dir_unlocked(dir, &store)?;
    Ok(true)
}

pub fn update_existing_microsoft_account(acc: &MicrosoftAccount) -> Result<bool, String> {
    update_existing_microsoft_account_in_dir(&app_storage_dir(), acc)
}

pub fn save_microsoft_account(acc: &MicrosoftAccount) -> Result<(), String> {
    upsert_microsoft_account_in_dir(&app_storage_dir(), acc)
}

pub fn switch_microsoft_account_in_dir(dir: &Path, uuid: &str) -> Result<MicrosoftAccount, String> {
    let _guard = lock_unpoisoned(&ACCOUNT_STORE_LOCK);
    let mut store = load_account_store_in_dir_unlocked(dir);
    let found = store
        .accounts
        .iter()
        .find(|a| uuids_equal(&a.uuid, uuid))
        .cloned()
        .ok_or_else(|| "Compte Microsoft introuvable.".to_owned())?;
    store.active_uuid = Some(found.uuid.clone());
    save_account_store_in_dir_unlocked(dir, &store)?;
    Ok(found)
}

pub fn switch_microsoft_account(uuid: &str) -> Result<MicrosoftAccount, String> {
    switch_microsoft_account_in_dir(&app_storage_dir(), uuid)
}

pub fn remove_microsoft_account_in_dir(
    dir: &Path,
    uuid: &str,
) -> Result<Option<MicrosoftAccount>, String> {
    let _guard = lock_unpoisoned(&ACCOUNT_STORE_LOCK);
    let mut store = load_account_store_in_dir_unlocked(dir);
    store.accounts.retain(|a| !uuids_equal(&a.uuid, uuid));
    if store
        .active_uuid
        .as_ref()
        .is_some_and(|act| uuids_equal(act, uuid))
    {
        store.active_uuid = store.accounts.first().map(|a| a.uuid.clone());
    }
    save_account_store_in_dir_unlocked(dir, &store)?;
    let next_active = store.active_uuid.as_deref().and_then(|act| {
        store
            .accounts
            .into_iter()
            .find(|a| uuids_equal(&a.uuid, act))
    });
    Ok(next_active)
}

pub fn remove_microsoft_account(uuid: &str) -> Result<Option<MicrosoftAccount>, String> {
    remove_microsoft_account_in_dir(&app_storage_dir(), uuid)
}

pub fn clear_microsoft_account() {
    let dir = app_storage_dir();
    if let Some(cur) = load_microsoft_account() {
        let _ = remove_microsoft_account_in_dir(&dir, &cur.uuid);
    } else {
        let _ = std::fs::remove_file(dir.join("account.json"));
    }
}

// ---------------------------------------------------------------------------
// Profils personnalisés + Import / Export `.json`
// ---------------------------------------------------------------------------

fn slugify_profile_id(name: &str) -> String {
    let mut out = String::with_capacity(name.len().min(32));
    for ch in name.trim().chars() {
        if ch.is_ascii_alphanumeric() {
            out.push(ch.to_ascii_lowercase());
        } else if matches!(ch, ' ' | '-' | '_') && !out.ends_with('_') && !out.is_empty() {
            out.push('_');
        }
    }
    let trimmed = out.trim_matches('_');
    if trimmed.is_empty() {
        "profil_perso".to_owned()
    } else {
        trimmed.chars().take(32).collect()
    }
}

fn load_custom_profiles_in_dir_unlocked(dir: &Path) -> Vec<CustomProfile> {
    let mut list: Vec<CustomProfile> =
        read_json_or_backup(&dir.join("custom_profiles.json")).unwrap_or_default();
    for profile in &mut list {
        profile.settings.sanitize_bounds();
        let _ = normalize_modules_root(&mut profile.modules);
    }
    list
}

fn save_custom_profiles_in_dir_unlocked(dir: &Path, list: &[CustomProfile]) -> Result<(), String> {
    std::fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    let json = serde_json::to_string_pretty(list).map_err(|e| e.to_string())?;
    write_file_atomic(&dir.join("custom_profiles.json"), &json, false)
}

pub fn load_custom_profiles_in_dir(dir: &Path) -> Vec<CustomProfile> {
    let _guard = lock_unpoisoned(&CUSTOM_PROFILES_LOCK);
    load_custom_profiles_in_dir_unlocked(dir)
}

pub fn load_custom_profiles() -> Vec<CustomProfile> {
    load_custom_profiles_in_dir(&app_storage_dir())
}

pub fn save_custom_profile_entry_in_dir(
    dir: &Path,
    name: &str,
    settings: &PureClientSettings,
    modules: &serde_json::Value,
) -> Result<CustomProfile, String> {
    let Some(clean_name) = sanitize_profile_name(name) else {
        return Err("Veuillez saisir un nom de profil.".to_owned());
    };
    let _guard = lock_unpoisoned(&CUSTOM_PROFILES_LOCK);
    let mut list = load_custom_profiles_in_dir_unlocked(dir);
    let mut saved_settings = settings.clone();
    saved_settings.sanitize_bounds();
    saved_settings.active_profile = PureProfile::Custom;

    let mut normalized_mods = if modules.is_object() {
        modules.clone()
    } else {
        empty_modules_json()
    };
    let _ = normalize_modules_root(&mut normalized_mods);

    if let Some(existing) = list
        .iter_mut()
        .find(|p| p.name.eq_ignore_ascii_case(&clean_name))
    {
        existing.name = clean_name;
        existing.settings = saved_settings;
        existing.modules = normalized_mods;
        let updated = existing.clone();
        save_custom_profiles_in_dir_unlocked(dir, &list)?;
        return Ok(updated);
    }

    if list.len() >= MAX_CUSTOM_PROFILES {
        return Err(format!(
            "Limite maximale de {MAX_CUSTOM_PROFILES} profils personnalisés atteinte."
        ));
    }

    let base_id = slugify_profile_id(&clean_name);
    let mut candidate_id = base_id.clone();
    let mut suffix = 2u32;
    while list.iter().any(|p| p.id == candidate_id) {
        candidate_id = format!("{base_id}_{suffix}");
        suffix = suffix.saturating_add(1);
    }

    let created = CustomProfile {
        id: candidate_id,
        name: clean_name,
        settings: saved_settings,
        modules: normalized_mods,
    };
    list.push(created.clone());
    save_custom_profiles_in_dir_unlocked(dir, &list)?;
    Ok(created)
}

pub fn save_custom_profile_entry(
    name: &str,
    settings: &PureClientSettings,
    modules: &serde_json::Value,
) -> Result<CustomProfile, String> {
    save_custom_profile_entry_in_dir(&app_storage_dir(), name, settings, modules)
}

pub fn delete_custom_profile_entry(id: &str) -> Result<(), String> {
    let dir = app_storage_dir();
    let _guard = lock_unpoisoned(&CUSTOM_PROFILES_LOCK);
    let mut list = load_custom_profiles_in_dir_unlocked(&dir);
    list.retain(|p| p.id != id);
    save_custom_profiles_in_dir_unlocked(&dir, &list)
}

pub fn export_profile_bundle_to_path(
    path: &Path,
    name: &str,
    settings: &PureClientSettings,
    modules: &serde_json::Value,
) -> Result<(), String> {
    let mut clean_settings = settings.clone();
    clean_settings.sanitize_bounds();
    let mut clean_modules = if modules.is_object() {
        modules.clone()
    } else {
        empty_modules_json()
    };
    let _ = normalize_modules_root(&mut clean_modules);

    let bundle = ExportedProfileBundle {
        client: "MashClient".to_owned(),
        version: CONFIG_SCHEMA_VERSION.to_owned(),
        name: sanitize_profile_name(name).unwrap_or_else(|| "Profil MashClient".to_owned()),
        settings: clean_settings,
        modules: clean_modules,
    };
    let json = serde_json::to_string_pretty(&bundle)
        .map_err(|e| format!("Sérialisation du profil impossible: {e}"))?;
    if let Some(parent) = path.parent().filter(|p| !p.as_os_str().is_empty()) {
        let _ = std::fs::create_dir_all(parent);
    }
    write_file_atomic(path, &json, false)
        .map_err(|e| format!("Écriture du profil impossible: {e}"))
}

pub fn import_profile_bundle_from_path_in_dir(
    storage_dir: &Path,
    path: &Path,
) -> Result<CustomProfile, String> {
    use std::io::Read;
    let file = std::fs::File::open(path)
        .map_err(|e| format!("Impossible d'accéder au fichier profil : {e}"))?;
    let meta = file
        .metadata()
        .map_err(|e| format!("Impossible d'accéder au fichier profil : {e}"))?;
    if !meta.is_file() {
        return Err("Le chemin sélectionné n'est pas un fichier profil valide.".to_owned());
    }
    if meta.len() > MAX_IMPORT_PROFILE_BYTES {
        return Err("Fichier profil trop volumineux (limite maximale : 1 Mo).".to_owned());
    }
    let initial_cap = usize::try_from(meta.len().min(MAX_IMPORT_PROFILE_BYTES)).unwrap_or(0);
    let mut buf = Vec::with_capacity(initial_cap);
    file.take(MAX_IMPORT_PROFILE_BYTES + 1)
        .read_to_end(&mut buf)
        .map_err(|e| format!("Impossible de lire le fichier profil : {e}"))?;
    if (buf.len() as u64) > MAX_IMPORT_PROFILE_BYTES {
        return Err("Fichier profil trop volumineux (limite maximale : 1 Mo).".to_owned());
    }
    let raw = String::from_utf8(buf)
        .map_err(|_| "Le fichier profil n'est pas encodé en UTF-8 valide.".to_owned())?;
    let mut bundle: ExportedProfileBundle = serde_json::from_str(&raw)
        .map_err(|e| format!("Format JSON de profil MashClient invalide : {e}"))?;
    bundle.settings.sanitize_bounds();
    let _ = normalize_modules_root(&mut bundle.modules);
    let name = sanitize_profile_name(&bundle.name)
        .or_else(|| {
            path.file_stem()
                .and_then(|s| sanitize_profile_name(&s.to_string_lossy()))
        })
        .unwrap_or_else(|| "Profil importé".to_owned());
    save_custom_profile_entry_in_dir(storage_dir, &name, &bundle.settings, &bundle.modules)
}

pub fn import_profile_bundle_from_path(path: &Path) -> Result<CustomProfile, String> {
    import_profile_bundle_from_path_in_dir(&app_storage_dir(), path)
}

/// Résout le Client ID Microsoft OAuth2 (Device Code Flow) sans clé en dur dans le dépôt public :
/// 1. Fichier local optionnel `%APPDATA%\.PureFPS\ms_client_id.txt`
/// 2. Variable d'environnement `MASHCLIENT_MS_CLIENT_ID`
/// 3. Secret injecté à la compilation (`MASHCLIENT_EMBEDDED_MS_CLIENT_ID` via GitHub Actions ou `launcher/.ms_client_id`)
pub fn effective_ms_client_id() -> Option<String> {
    let trimmed_opt = |s: String| {
        let t = s.trim();
        (!t.is_empty()).then(|| t.to_owned())
    };
    std::fs::read_to_string(app_storage_dir().join("ms_client_id.txt"))
        .ok()
        .and_then(trimmed_opt)
        .or_else(|| std::env::var("MASHCLIENT_MS_CLIENT_ID").ok().and_then(trimmed_opt))
        .or_else(|| {
            option_env!("MASHCLIENT_EMBEDDED_MS_CLIENT_ID")
                .map(str::trim)
                .filter(|t| !t.is_empty())
                .map(ToOwned::to_owned)
        })
}

/// Écrit ou nettoie le fichier pont `config/.purefps_quick_server` consommé par `GuiPureMainMenu`.
pub fn write_or_clear_quick_server_file(game_dir: &str, server: Option<&QuickServerEntry>) {
    let cfg_dir = Path::new(game_dir).join("config");
    let _ = std::fs::create_dir_all(&cfg_dir);
    let qs_path = cfg_dir.join(".purefps_quick_server");
    if let Some((addr, name)) = server.and_then(|s| {
        let clean_addr = sanitize_server_address(&s.address)?;
        let clean_name = sanitize_server_name(&s.name, &clean_addr);
        Some((clean_addr, clean_name))
    }) {
        let payload = format!("{addr}\n{name}\n");
        let _ = write_file_atomic(&qs_path, &payload, false);
    } else {
        let _ = std::fs::remove_file(&qs_path);
    }
}

/// Prépare les fichiers de synchronisation sans couture entre MashClient (rideau noir Trou Noir)
/// et Minecraft 1.8.9 : désactive `SplashProgress` (`enabled=false`) pour éviter que Forge ne crée
/// un `SharedDrawable` (`wglShareLists`) qui désactive la Threaded Optimization du pilote NVIDIA.
pub fn prepare_seamless_launch_files(game_dir: &str) {
    let cfg_dir = Path::new(game_dir).join("config");
    let _ = std::fs::create_dir_all(&cfg_dir);

    let _ = std::fs::remove_file(cfg_dir.join(".purefps_display_ready"));
    let _ = std::fs::remove_file(cfg_dir.join(".purefps_menu_ready"));
    let _ = write_file_atomic(&cfg_dir.join(".purefps_handoff"), "SINGULARITY_HANDOFF\n", false);

    const SPLASH_BLACK: &str = concat!(
        "# MashClient ",
        env!("CARGO_PKG_VERSION"),
        " — NVIDIA Threaded GL (No SharedDrawable)\n",
        "enabled=false\n",
        "background=0x000000\n",
        "font=0x000000\n",
        "barBackground=0x000000\n",
        "barBorder=0x000000\n",
        "bar=0x000000\n",
        "rotate=false\n"
    );
    let _ = write_file_atomic(&cfg_dir.join("splash.properties"), SPLASH_BLACK, false);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_profile_roundtrip_and_options_txt_unlock() {
        let tmp = std::env::temp_dir().join("mashclient_cfg_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();

        let opts_path = tmp.join("options.txt");
        std::fs::write(
            &opts_path,
            "fov:0.5\nmaxFps:120\nenableVsync:true\nuseVbo:false\nfullscreen:true\n",
        )
        .unwrap();

        let mut cfg = PureClientSettings::default();
        cfg.apply_profile(PureProfile::Fps);
        cfg.black_hole_menu_sound = false;
        cfg.tnt_timer = true;
        cfg.save_to_game_dir(&tmp.to_string_lossy()).unwrap();

        let reloaded = PureClientSettings::load_from_game_dir(&tmp.to_string_lossy());
        assert_eq!(reloaded.active_profile, PureProfile::Fps);
        assert!(!reloaded.black_hole_menu_sound);
        assert!(reloaded.tnt_timer);
        assert_eq!(reloaded.unfocused_fps_limit, 30);
        assert!(reloaded.borderless_fullscreen);
        assert!(reloaded.fast_baked_item_models);
        assert!(reloaded.fast_item_frames);
        assert_eq!(reloaded.max_item_frame_distance, 36);
        assert!(reloaded.fast_player_rendering);
        assert!(reloaded.fast_sign_text);
        assert!(reloaded.island_core_culling);
        assert!(reloaded.smart_chunk_updates);
        assert!(reloaded.menu_world_unload);

        // Une simple sauvegarde ne touche ni à la VSync ni au plafond de FPS du joueur
        let saved_opts = std::fs::read_to_string(&opts_path).unwrap();
        assert!(saved_opts.contains("maxFps:120"));
        assert!(saved_opts.contains("enableVsync:true"));
        assert!(saved_opts.contains("fullscreen:false"));

        // Première préparation du dossier -> débridage, une seule fois
        let dir_str = tmp.to_string_lossy().into_owned();
        prepare_options_txt_once(&dir_str);
        let patched_opts = std::fs::read_to_string(&opts_path).unwrap();
        assert!(patched_opts.contains("useVbo:true"));
        assert!(patched_opts.contains("enableVsync:false"));
        assert!(patched_opts.contains("maxFps:260"));
        assert!(patched_opts.contains("renderDistance:8"));
        assert!(patched_opts.contains("fov:0.5"));
        std::fs::write(&opts_path, "enableVsync:true\nmaxFps:144\nrenderDistance:24\n").unwrap();
        prepare_options_txt_once(&dir_str);
        assert!(std::fs::read_to_string(&opts_path).unwrap().contains("maxFps:144"));
        assert_eq!(heavy_options_report(&dir_str, true).len(), 3);

        // Choix explicite du profil FPS -> réglages graphiques rapides
        cfg.apply_profile_to_options_txt(&dir_str);
        let fps_opts = std::fs::read_to_string(&opts_path).unwrap();
        for expected in ["renderDistance:8", "fancyGraphics:false", "enableVsync:false", "maxFps:260"] {
            assert!(fps_opts.contains(expected), "{expected}");
        }
        assert!(heavy_options_report(&dir_str, true).is_empty());

        // Mode fullscreen explicite -> écrit fullscreen:true dans options.txt
        cfg.set_field("display_mode", &serde_json::json!("fullscreen"));
        assert_eq!(cfg.display_mode, "fullscreen");
        assert!(!cfg.borderless_fullscreen);
        cfg.save_to_game_dir(&tmp.to_string_lossy()).unwrap();
        assert!(std::fs::read_to_string(&opts_path).unwrap().contains("fullscreen:true"));
        let reloaded_fs = PureClientSettings::load_from_game_dir(&tmp.to_string_lossy());
        assert_eq!(reloaded_fs.display_mode, "fullscreen");
        assert!(reloaded_fs.borderless_dwm_safe);

        // Rétrocompatibilité: borderlessFullscreen=false sans displayMode -> windowed
        std::fs::write(
            tmp.join("config").join("purefps.properties"),
            "borderlessFullscreen=false\n",
        )
        .unwrap();
        let reloaded_legacy = PureClientSettings::load_from_game_dir(&tmp.to_string_lossy());
        assert_eq!(reloaded_legacy.display_mode, "windowed");
        assert!(reloaded_legacy.borderless_dwm_safe);

        prepare_seamless_launch_files(&tmp.to_string_lossy());
        let splash = std::fs::read_to_string(tmp.join("config").join("splash.properties")).unwrap();
        assert!(splash.contains("enabled=false"));
        assert!(splash.contains("background=0x000000"));

        let srv = QuickServerEntry {
            id: "hypixel".into(),
            name: "Hypixel".into(),
            address: "mc.hypixel.net".into(),
        };
        write_or_clear_quick_server_file(&tmp.to_string_lossy(), Some(&srv));
        let qs =
            std::fs::read_to_string(tmp.join("config").join(".purefps_quick_server")).unwrap();
        assert_eq!(qs, "mc.hypixel.net\nHypixel\n");
        write_or_clear_quick_server_file(&tmp.to_string_lossy(), None);
        assert!(!tmp.join("config").join(".purefps_quick_server").exists());

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_modules_json_bidirectional_sync() {
        let tmp = std::env::temp_dir().join("mashclient_mods_sync_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();
        let dir_str = tmp.to_string_lossy().to_string();

        let mut cfg = PureClientSettings::default();
        let mut mods = load_modules_json(&dir_str);
        sync_pure_settings_to_modules_json(&cfg, &mut mods);

        let item_frame_entry = serde_json::json!({
            "enabled": false,
            "settings": { "max_dist": 72 }
        });
        mods["modules"]["eng_item_frame_opt"] = item_frame_entry.clone();
        apply_module_entry_to_pure_settings("eng_item_frame_opt", &item_frame_entry, &mut cfg);

        assert!(!cfg.fast_item_frames);
        assert_eq!(cfg.max_item_frame_distance, 72);
        assert_eq!(cfg.active_profile, PureProfile::Custom);

        save_all_client_configs(&dir_str, &cfg, &mods).unwrap();
        let reloaded_mods = load_modules_json(&dir_str);
        assert_eq!(reloaded_mods["version"], CONFIG_SCHEMA_VERSION);
        assert_eq!(
            reloaded_mods["modules"]["eng_item_frame_opt"]["enabled"],
            false
        );
        assert_eq!(
            reloaded_mods["modules"]["eng_item_frame_opt"]["settings"]["max_dist"],
            72
        );

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_multi_account_migration_switch_and_remove() {
        let tmp = std::env::temp_dir().join("mashclient_accounts_store_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();

        assert!(!has_verified_minecraft_account(&AccountStore::default()));

        let legacy = MicrosoftAccount {
            username: "FirstUser".into(),
            uuid: "aaaa1111bbbb2222cccc3333dddd4444".into(),
            access_token: "tok1".into(),
            refresh_token: "ref1".into(),
            obtained_epoch_secs: 100,
        };
        let dbg_str = format!("{legacy:?}");
        assert!(!dbg_str.contains("tok1"));
        assert!(!dbg_str.contains("ref1"));

        std::fs::write(
            tmp.join("account.json"),
            serde_json::to_string(&legacy).unwrap(),
        )
        .unwrap();

        let store = load_account_store_in_dir(&tmp);
        assert!(has_verified_minecraft_account(&store));
        assert_eq!(store.accounts.len(), 1);
        assert_eq!(store.active_uuid.as_deref(), Some(legacy.uuid.as_str()));

        let second = MicrosoftAccount {
            username: "AltPlayer".into(),
            uuid: "ffff9999eeee8888dddd7777cccc6666".into(),
            access_token: "tok2".into(),
            refresh_token: "ref2".into(),
            obtained_epoch_secs: 200,
        };
        upsert_microsoft_account_in_dir(&tmp, &second).unwrap();
        let store2 = load_account_store_in_dir(&tmp);
        assert_eq!(store2.accounts.len(), 2);
        assert_eq!(store2.active_uuid.as_deref(), Some(second.uuid.as_str()));

        let switched = switch_microsoft_account_in_dir(&tmp, &legacy.uuid).unwrap();
        assert_eq!(switched.username, "FirstUser");

        let remaining = remove_microsoft_account_in_dir(&tmp, &legacy.uuid).unwrap();
        assert_eq!(remaining.unwrap().username, "AltPlayer");

        assert!(sanitize_server_address("mc.hypixel.net:25565").is_some());
        assert!(sanitize_server_address("-Xmx4G").is_none());
        assert!(sanitize_server_address("mc.hypixel.net\r\nevil").is_none());

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_custom_profile_save_export_and_import() {
        let tmp = std::env::temp_dir().join("mashclient_custom_prof_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();

        let mut cfg = PureClientSettings::default();
        cfg.apply_profile(PureProfile::Fps);
        cfg.no_hurt_cam = true;
        let mods = serde_json::json!({
            "client": "MashClient",
            "version": "4.5.1",
            "modules": {
                "hud_fps": { "enabled": true, "x": 120.0, "y": 40.0 }
            }
        });

        let saved = save_custom_profile_entry_in_dir(&tmp, "Ranked BedWars", &cfg, &mods).unwrap();
        assert_eq!(saved.id, "ranked_bedwars");
        assert_eq!(saved.settings.active_profile, PureProfile::Custom);

        let exported_file = tmp.join("exported_bedwars.json");
        export_profile_bundle_to_path(&exported_file, "Tournoi PvP", &saved.settings, &saved.modules)
            .unwrap();

        let imported = import_profile_bundle_from_path_in_dir(&tmp, &exported_file).unwrap();
        assert_eq!(imported.name, "Tournoi PvP");
        assert!(imported.settings.no_hurt_cam);
        assert_eq!(imported.modules["modules"]["hud_fps"]["x"], 120.0);
        assert_eq!(load_custom_profiles_in_dir(&tmp).len(), 2);

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_set_field_validation_float_overflow_and_bounds() {
        let mut cfg = PureClientSettings::default();
        cfg.apply_profile(PureProfile::Balanced);

        // Wrong JSON types must be rejected without mutating fields or profile
        assert!(!cfg.set_field("enabled", &serde_json::json!(null)));
        assert!(!cfg.set_field("max_entity_render_distance", &serde_json::json!("bad")));
        assert!(!cfg.set_field("language", &serde_json::json!(42)));
        assert!(cfg.enabled);
        assert_eq!(cfg.max_entity_render_distance, 64);
        assert_eq!(cfg.active_profile, PureProfile::Balanced);

        // Float values from JS sliders and huge i64 values must clamp safely without wrapping to 0
        assert!(cfg.set_field("max_entity_render_distance", &serde_json::json!(96.0)));
        assert_eq!(cfg.max_entity_render_distance, 96);
        assert!(cfg.set_field(
            "max_particles_per_layer",
            &serde_json::json!(4_294_967_296i64)
        ));
        assert_eq!(cfg.max_particles_per_layer, 4000);
        assert!(cfg.set_field("unfocused_fps_limit", &serde_json::json!(-999i64)));
        assert_eq!(cfg.unfocused_fps_limit, 5);
        assert_eq!(cfg.active_profile, PureProfile::Custom);

        // Server address hardening
        assert_eq!(
            sanitize_server_address("HTTPS://mc.hypixel.net/"),
            Some("mc.hypixel.net".to_owned())
        );
        assert!(sanitize_server_address("mc..hypixel.net").is_none());
    }

    #[test]
    fn test_account_uuid_normalization_and_unix_0600_atomic_save() {
        let tmp = std::env::temp_dir().join("mashclient_accounts_zone02_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();

        let acc_dashed = MicrosoftAccount {
            username: "PlayerOne".into(),
            uuid: "550e8400-e29b-41d4-a716-446655440000".into(),
            access_token: "tok_a".into(),
            refresh_token: "ref_a".into(),
            obtained_epoch_secs: 1000,
        };
        upsert_microsoft_account_in_dir(&tmp, &acc_dashed).unwrap();

        // Upsert with normalized (no-dash, uppercase) UUID must update instead of duplicating
        let acc_nodash = MicrosoftAccount {
            username: "PlayerOneRenamed".into(),
            uuid: "550E8400E29B41D4A716446655440000".into(),
            access_token: "tok_b".into(),
            refresh_token: "ref_b".into(),
            obtained_epoch_secs: 2000,
        };
        upsert_microsoft_account_in_dir(&tmp, &acc_nodash).unwrap();

        let store = load_account_store_in_dir(&tmp);
        assert_eq!(store.accounts.len(), 1);
        assert_eq!(store.accounts[0].username, "PlayerOneRenamed");

        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = std::fs::metadata(tmp.join("accounts.json"))
                .unwrap()
                .permissions()
                .mode()
                & 0o777;
            assert_eq!(mode, 0o600);
        }

        // Switching and removing with hyphenated UUID must match normalized stored UUID
        assert!(
            switch_microsoft_account_in_dir(&tmp, "550e8400-e29b-41d4-a716-446655440000").is_ok()
        );
        assert!(
            remove_microsoft_account_in_dir(&tmp, "550e8400-e29b-41d4-a716-446655440000")
                .unwrap()
                .is_none()
        );

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_modern_options_txt_is_converted_for_189() {
        let modern = "version:3465\nrenderDistance:32\nfov:0.25\nlang:fr_fr\ngraphicsMode:2\nkey_key.jump:key.keyboard.space\nmouseSensitivity:0.4\nmaxFps:120\n";
        assert!(is_modern_options_txt(modern));
        let out = convert_modern_options_txt(modern);
        assert_eq!(out, "fov:0.25\nlang:fr_FR\nmouseSensitivity:0.4\n");
        assert!(!is_modern_options_txt("renderDistance:12\nlang:fr_FR\n"));
    }

    #[test]
    fn test_corrupt_json_is_backed_up_and_removed_account_stays_removed() {
        let tmp = std::env::temp_dir().join("mashclient_corrupt_json_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();
        std::fs::write(tmp.join("custom_profiles.json"), "[{ cassé").unwrap();
        assert!(load_custom_profiles_in_dir(&tmp).is_empty());
        assert!(tmp.join("custom_profiles.json.corrupt.bak").is_file());

        let acc = MicrosoftAccount {
            uuid: "069a79f444e94726a5befca90e38aaf5".into(),
            username: "Joueur".into(),
            access_token: "a".into(),
            refresh_token: "b".into(),
            obtained_epoch_secs: 0,
        };
        assert!(!update_existing_microsoft_account_in_dir(&tmp, &acc).unwrap());
        assert!(load_account_store_in_dir(&tmp).accounts.is_empty());
        upsert_microsoft_account_in_dir(&tmp, &acc).unwrap();
        assert!(update_existing_microsoft_account_in_dir(&tmp, &acc).unwrap());
        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_vanilla_seeding_skips_mods_directory() {
        let tmp = std::env::temp_dir().join("mashclient_seed_mods_test");
        let _ = std::fs::remove_dir_all(&tmp);
        let src = tmp.join("vanilla_mc");
        let dst = tmp.join("purefps");
        std::fs::create_dir_all(src.join("mods")).unwrap();
        std::fs::create_dir_all(dst.join("mods")).unwrap();
        std::fs::write(src.join("options.txt"), "fov:0.5\n").unwrap();
        std::fs::write(src.join("mods").join("fabric-1.21.jar"), b"fake").unwrap();

        migrate_legacy_game_dir_contents(&src, &dst, false);
        assert!(dst.join("options.txt").is_file());
        assert!(!dst.join("mods").join("fabric-1.21.jar").exists());

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_ram_resolution_language_and_username_bounds() {
        assert_eq!(clamp_ram_mb(0), MIN_RAM_MB);
        assert_eq!(clamp_ram_mb(512), MIN_RAM_MB);
        assert_eq!(clamp_ram_mb(4096), 4096);
        assert_eq!(clamp_ram_mb(u32::MAX), MAX_RAM_MB);

        assert_eq!(sanitize_resolution(0, 1080), (DEFAULT_GAME_WIDTH, DEFAULT_GAME_HEIGHT));
        assert_eq!(sanitize_resolution(1920, 0), (DEFAULT_GAME_WIDTH, DEFAULT_GAME_HEIGHT));
        assert_eq!(sanitize_resolution(320, 200), (MIN_GAME_WIDTH, MIN_GAME_HEIGHT));
        assert_eq!(sanitize_resolution(1920, 1080), (1920, 1080));
        assert_eq!(sanitize_resolution(20_000, 12_000), (MAX_GAME_WIDTH, MAX_GAME_HEIGHT));

        assert_eq!(normalize_language("fr"), "fr");
        assert_eq!(normalize_language("FR-fr"), "fr");
        assert_eq!(normalize_language("  fr_CA "), "fr");
        assert_eq!(normalize_language("en-US"), "en");
        assert_eq!(normalize_language("de"), "en");
        assert_eq!(normalize_language(""), "en");

        assert_eq!(normalize_display_mode("windowed"), "windowed");
        assert_eq!(normalize_display_mode("FULLSCREEN"), "fullscreen");
        assert_eq!(normalize_display_mode(" borderless "), "borderless");
        assert_eq!(normalize_display_mode("invalid"), "borderless");
        assert_eq!(LauncherPrefs::default().display_mode, "borderless");
        assert!(LauncherPrefs::default().borderless_dwm_safe);
        assert!(LauncherPrefs::default().music_module_enabled);

        // Backward compatibility: legacy launcher.json without `music_module_enabled` defaults to `true`,
        // and explicit `false` round-trips cleanly.
        let mut prefs_val = serde_json::to_value(LauncherPrefs::default()).unwrap();
        prefs_val.as_object_mut().unwrap().remove("music_module_enabled");
        let legacy_loaded: LauncherPrefs = serde_json::from_value(prefs_val).unwrap();
        assert!(legacy_loaded.music_module_enabled);

        let disabled_prefs = LauncherPrefs {
            music_module_enabled: false,
            ..LauncherPrefs::default()
        };
        let disabled_json = serde_json::to_string(&disabled_prefs).unwrap();
        let disabled_reloaded: LauncherPrefs = serde_json::from_str(&disabled_json).unwrap();
        assert!(!disabled_reloaded.music_module_enabled);

        assert_eq!(sanitize_offline_username("  Steve_123  "), Some("Steve_123".to_owned()));
        assert_eq!(
            sanitize_offline_username("VeryLongPlayerName123456"),
            Some("VeryLongPlayerNa".to_owned())
        );
        assert_eq!(sanitize_offline_username("!!!"), None);
        assert_eq!(sanitize_offline_username("   "), None);
    }

    #[test]
    fn test_server_address_and_port_edge_cases() {
        assert_eq!(
            sanitize_server_address("mc.hypixel.net:25565"),
            Some("mc.hypixel.net:25565".to_owned())
        );
        assert_eq!(
            sanitize_server_address("play.example.com:1"),
            Some("play.example.com:1".to_owned())
        );
        assert_eq!(
            sanitize_server_address("play.example.com:65535"),
            Some("play.example.com:65535".to_owned())
        );
        // Invalid ports and injection attempts must be rejected
        assert!(sanitize_server_address("mc.hypixel.net:0").is_none());
        assert!(sanitize_server_address("mc.hypixel.net:65536").is_none());
        assert!(sanitize_server_address("mc.hypixel.net:+25565").is_none());
        assert!(sanitize_server_address("mc.hypixel.net:abc").is_none());
        assert!(sanitize_server_address("mc.hypixel.net:").is_none());
        assert!(sanitize_server_address("mc.hypixel.net:25565:25565").is_none());
        assert!(sanitize_server_address("mc.-bad.net").is_none());
        assert!(sanitize_server_address("mc.bad-.net").is_none());
        assert!(sanitize_server_address(".leading.net").is_none());
        assert!(sanitize_server_address("trailing.net.").is_none());

        assert_eq!(split_server_host_port("mc.hypixel.net:25565"), ("mc.hypixel.net".to_owned(), 25565));
        assert_eq!(split_server_host_port("mc.hypixel.net:0"), ("mc.hypixel.net:0".to_owned(), DEFAULT_MC_PORT));
        assert_eq!(split_server_host_port("mc.hypixel.net:+443"), ("mc.hypixel.net:+443".to_owned(), DEFAULT_MC_PORT));
        assert_eq!(split_server_host_port("eu.minemen.club"), ("eu.minemen.club".to_owned(), DEFAULT_MC_PORT));
    }

    #[test]
    fn test_launcher_prefs_sanitize_and_profile_edge_cases() {
        let mut prefs = LauncherPrefs {
            ram_mb: 128,
            offline_username: "###".to_owned(),
            github_repo: "not a valid repo!!!".to_owned(),
            language: "FR_FR".to_owned(),
            selected_server: Some(QuickServerEntry {
                id: "bad".to_owned(),
                name: "Bad".to_owned(),
                address: "-Xmx4G".to_owned(),
            }),
            custom_servers: vec![
                QuickServerEntry {
                    id: "dup".to_owned(),
                    name: "Hypixel\nInjected".to_owned(),
                    address: "https://mc.hypixel.net/".to_owned(),
                },
                QuickServerEntry {
                    id: "dup".to_owned(),
                    name: "Duplicate".to_owned(),
                    address: "eu.minemen.club".to_owned(),
                },
                QuickServerEntry {
                    id: "invalid_port".to_owned(),
                    name: "Broken".to_owned(),
                    address: "mc.hypixel.net:0".to_owned(),
                },
            ],
            ..LauncherPrefs::default()
        };

        prefs.sanitize();
        assert_eq!(prefs.ram_mb, MIN_RAM_MB);
        assert_eq!(prefs.offline_username, "MashPlayer");
        assert_eq!(prefs.github_repo, "MyMasha/ProjectFPS");
        assert_eq!(prefs.language, "fr");
        assert!(prefs.selected_server.is_none());
        assert_eq!(prefs.custom_servers.len(), 1);
        assert_eq!(prefs.custom_servers[0].address, "mc.hypixel.net");
        assert!(!prefs.custom_servers[0].name.contains('\n'));

        assert!(sanitize_profile_name("   \n\t  ").is_none());
        let long_name = "A".repeat(120);
        assert_eq!(
            sanitize_profile_name(&long_name).unwrap().len(),
            MAX_PROFILE_NAME_LEN
        );
    }

    #[test]
    fn test_load_microsoft_account_in_dir_and_schema_version_consistency() {
        let tmp = std::env::temp_dir().join("mashclient_active_acc_edge_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();

        assert!(load_microsoft_account_in_dir(&tmp).is_none());

        let acc = MicrosoftAccount {
            username: "ActivePlayer".into(),
            uuid: "11112222333344445555666677778888".into(),
            access_token: "tok".into(),
            refresh_token: "ref".into(),
            obtained_epoch_secs: 42,
        };
        upsert_microsoft_account_in_dir(&tmp, &acc).unwrap();
        let loaded = load_microsoft_account_in_dir(&tmp).unwrap();
        assert_eq!(loaded.username, "ActivePlayer");

        assert_eq!(CONFIG_SCHEMA_VERSION, env!("CARGO_PKG_VERSION"));
        assert_eq!(empty_modules_json()["version"], env!("CARGO_PKG_VERSION"));

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_ui_theme_and_sfx_enabled_validation_and_roundtrip() {
        let tmp = std::env::temp_dir().join("mashclient_theme_sfx_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();
        let dir_str = tmp.to_string_lossy().to_string();

        // Validation & normalization of all 6 allowed themes
        for &theme in &VALID_UI_THEMES {
            assert_eq!(parse_ui_theme(theme), Some(theme));
            assert_eq!(parse_ui_theme(&format!("  {}  ", theme.to_uppercase())), Some(theme));
            assert_eq!(normalize_ui_theme(theme), theme);
        }
        assert_eq!(parse_ui_theme("unknown_theme"), None);
        assert_eq!(parse_ui_theme(""), None);
        assert_eq!(normalize_ui_theme("neon_rainbow"), "carbon");

        // Defaults
        let mut cfg = PureClientSettings::default();
        assert_eq!(cfg.ui_theme, "carbon");
        assert!(cfg.sfx_enabled);

        // set_field validation
        assert!(!cfg.set_field("ui_theme", &serde_json::json!(123)));
        assert!(!cfg.set_field("sfx_enabled", &serde_json::json!("yes")));
        assert!(cfg.set_field("ui_theme", &serde_json::json!("Obsidian_Gold")));
        assert_eq!(cfg.ui_theme, "obsidian_gold");
        assert!(cfg.set_field("sfx_enabled", &serde_json::json!(false)));
        assert!(!cfg.sfx_enabled);
        // Editing UI theme / SFX must not clobber active profile
        assert_eq!(cfg.active_profile, PureProfile::Balanced);

        // Properties persistence roundtrip (`uiTheme` & `sfxEnabled`)
        cfg.save_to_game_dir(&dir_str).unwrap();
        let props_text =
            std::fs::read_to_string(tmp.join("config").join("purefps.properties")).unwrap();
        assert!(props_text.contains("uiTheme=obsidian_gold"));
        assert!(props_text.contains("sfxEnabled=false"));

        let reloaded = PureClientSettings::load_from_game_dir(&dir_str);
        assert_eq!(reloaded.ui_theme, "obsidian_gold");
        assert!(!reloaded.sfx_enabled);

        // Unknown uiTheme on disk safely falls back to "carbon"
        std::fs::write(
            tmp.join("config").join("purefps.properties"),
            "uiTheme=invalid_theme\nsfxEnabled=true\n",
        )
        .unwrap();
        let fallback = PureClientSettings::load_from_game_dir(&dir_str);
        assert_eq!(fallback.ui_theme, "carbon");
        assert!(fallback.sfx_enabled);

        // Backward-compatible serde deserialization when ui_theme / sfx_enabled / hud_cache are missing
        let mut serialized = serde_json::to_value(&cfg).unwrap();
        let obj = serialized.as_object_mut().unwrap();
        obj.remove("ui_theme");
        obj.remove("sfx_enabled");
        obj.remove("hud_cache");
        let compat: PureClientSettings = serde_json::from_value(serialized).unwrap();
        assert_eq!(compat.ui_theme, "carbon");
        assert!(compat.sfx_enabled);
        assert!(compat.hud_cache);

        // hud_cache (`hudCache`) persistence, set_field and profile reset
        let mut hud_cfg = PureClientSettings::default();
        assert!(hud_cfg.hud_cache);
        assert!(!hud_cfg.set_field("hud_cache", &serde_json::json!("invalid")));
        assert!(hud_cfg.set_field("hud_cache", &serde_json::json!(false)));
        assert!(!hud_cfg.hud_cache);
        assert_eq!(hud_cfg.active_profile, PureProfile::Custom);
        hud_cfg.save_to_game_dir(&dir_str).unwrap();
        let hud_props =
            std::fs::read_to_string(tmp.join("config").join("purefps.properties")).unwrap();
        assert!(hud_props.contains("hudCache=false"));
        let hud_reloaded = PureClientSettings::load_from_game_dir(&dir_str);
        assert!(!hud_reloaded.hud_cache);
        let mut hud_prof = hud_reloaded;
        hud_prof.apply_profile(PureProfile::Fps);
        assert!(hud_prof.hud_cache);

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_complete_bidirectional_module_sync_and_save_order() {
        let tmp = std::env::temp_dir().join("mashclient_full_bidir_sync_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();
        let dir_str = tmp.to_string_lossy().to_string();

        // 1. Forward sync: PureClientSettings -> mashclient_modules.json
        let cfg = PureClientSettings {
            entity_distance_culling: false,
            entity_occlusion_culling: true,
            tile_entity_frustum_culling: false,
            particle_frustum_culling: false,
            fast_skull_rendering: false,
            fast_font_renderer: false,
            fast_biome_colors: false,
            zero_alloc_smooth_lighting: false,
            fast_world_vertex_sort: false,
            disable_world_load_gc: false,
            disable_vignette: false,
            show_f3_stats: false,
            fast_sign_text: false,
            fast_nametags: false,
            hud_sprint_status: false,
            static_fov: true,
            transparent_chat: true,
            transparent_nametags: true,
            skip_client_skylight_updates: true,
            chunk_worker_threads: 4,
            ..PureClientSettings::default()
        };

        let mut mods = empty_modules_json();
        sync_pure_settings_to_modules_json(&cfg, &mut mods);

        assert_eq!(mods["modules"]["eng_entity_culling"]["enabled"], false);
        assert_eq!(mods["modules"]["eng_entity_culling"]["settings"]["occlusion"], true);
        assert_eq!(mods["modules"]["eng_tile_culling"]["enabled"], false);
        assert_eq!(mods["modules"]["eng_particle_engine"]["enabled"], false);
        assert_eq!(mods["modules"]["eng_skull_cache"]["enabled"], false);
        assert_eq!(mods["modules"]["eng_fast_font"]["enabled"], false);
        assert_eq!(mods["modules"]["eng_biome_cache"]["enabled"], false);
        assert_eq!(mods["modules"]["eng_smooth_lighting_zero"]["enabled"], false);
        assert_eq!(
            mods["modules"]["eng_smooth_lighting_zero"]["settings"]["skip_skylight"],
            true
        );
        assert_eq!(mods["modules"]["eng_quad_radix_sort"]["enabled"], false);
        assert_eq!(mods["modules"]["eng_world_gc_guard"]["enabled"], false);
        assert_eq!(mods["modules"]["eng_chunk_threads"]["settings"]["threads"], 4);
        assert_eq!(mods["modules"]["vis_vignette_ctrl"]["enabled"], false);
        assert_eq!(mods["modules"]["wld_f3_enhancer"]["enabled"], false);
        assert_eq!(mods["modules"]["vis_bed_hide_plates"]["enabled"], false);
        assert_eq!(mods["modules"]["vis_nametags"]["enabled"], false);
        assert_eq!(mods["modules"]["vis_nametags"]["settings"]["transparent_bg"], true);
        assert_eq!(mods["modules"]["hud_sprint"]["enabled"], false);
        assert_eq!(mods["modules"]["pvp_fov"]["enabled"], true);
        assert_eq!(mods["modules"]["pvp_fov"]["settings"]["dynamic_fov"], false);
        assert_eq!(mods["modules"]["hyp_chat_pro"]["enabled"], true);
        assert_eq!(mods["modules"]["hyp_chat_pro"]["settings"]["transparent_bg"], true);

        // 2. Reverse sync: mashclient_modules.json -> PureClientSettings
        let mut rev = PureClientSettings::default();
        apply_module_entry_to_pure_settings(
            "eng_entity_culling",
            &serde_json::json!({ "enabled": false, "settings": { "occlusion": true, "max_dist": 44 } }),
            &mut rev,
        );
        assert!(!rev.entity_distance_culling);
        assert!(rev.entity_occlusion_culling);
        assert_eq!(rev.max_entity_render_distance, 44);

        for (mod_id, val) in [
            ("eng_tile_culling", false),
            ("eng_particle_engine", false),
            ("eng_skull_cache", false),
            ("eng_fast_font", false),
            ("eng_biome_cache", false),
            ("eng_smooth_lighting_zero", false),
            ("eng_quad_radix_sort", false),
            ("eng_world_gc_guard", false),
            ("vis_vignette_ctrl", false),
            ("wld_f3_enhancer", false),
            ("vis_bed_hide_plates", false),
            ("vis_nametags", false),
            ("hud_sprint", false),
        ] {
            apply_module_entry_to_pure_settings(
                mod_id,
                &serde_json::json!({ "enabled": val }),
                &mut rev,
            );
        }
        assert!(!rev.tile_entity_frustum_culling);
        assert!(!rev.tile_entity_distance_culling);
        assert!(!rev.particle_frustum_culling);
        assert!(!rev.fast_particle_physics);
        assert!(!rev.fast_block_break_particles);
        assert!(!rev.fast_skull_rendering);
        assert!(!rev.fast_font_renderer);
        assert!(!rev.fast_biome_colors);
        assert!(!rev.zero_alloc_smooth_lighting);
        assert!(!rev.fast_world_vertex_sort);
        assert!(!rev.disable_world_load_gc);
        assert!(!rev.disable_vignette);
        assert!(!rev.show_f3_stats);
        assert!(!rev.fast_sign_text);
        assert!(!rev.fast_nametags);
        assert!(!rev.hud_sprint_status);

        apply_module_entry_to_pure_settings(
            "pvp_fov",
            &serde_json::json!({ "enabled": true, "settings": { "dynamic_fov": false } }),
            &mut rev,
        );
        assert!(rev.static_fov);
        apply_module_entry_to_pure_settings(
            "pvp_fov",
            &serde_json::json!({ "enabled": false, "settings": { "dynamic_fov": false } }),
            &mut rev,
        );
        assert!(!rev.static_fov);

        apply_module_entry_to_pure_settings(
            "hyp_chat_pro",
            &serde_json::json!({ "enabled": true, "settings": { "transparent_bg": true } }),
            &mut rev,
        );
        assert!(rev.transparent_chat);
        apply_module_entry_to_pure_settings(
            "hyp_chat_pro",
            &serde_json::json!({ "enabled": false, "settings": { "transparent_bg": true } }),
            &mut rev,
        );
        assert!(!rev.transparent_chat);

        apply_module_entry_to_pure_settings(
            "eng_smooth_lighting_zero",
            &serde_json::json!({ "enabled": true, "settings": { "skip_skylight": true } }),
            &mut rev,
        );
        assert!(rev.zero_alloc_smooth_lighting);
        assert!(rev.skip_client_skylight_updates);

        // 3. Ordering guarantee: purefps.properties MUST be written before mashclient_modules.json
        save_all_client_configs(&dir_str, &rev, &mods).unwrap();
        let props_mtime = std::fs::metadata(tmp.join("config").join("purefps.properties"))
            .unwrap()
            .modified()
            .unwrap();
        let mods_mtime = std::fs::metadata(tmp.join("config").join("mashclient_modules.json"))
            .unwrap()
            .modified()
            .unwrap();
        assert!(mods_mtime >= props_mtime);

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_embedded_ui_html_contract_themes_sfx_mouse_and_168_modules() {
        const UI_HTML: &str = include_str!("ui.html");

        // 1. All 6 canonical UI themes must be defined in CSS + JS and wired to `set_theme`
        for &theme in &VALID_UI_THEMES {
            assert!(
                UI_HTML.contains(&format!("html[data-theme=\"{theme}\"]")),
                "ui.html missing CSS theme selector for {theme}"
            );
            assert!(
                UI_HTML.contains(&format!("id: \"{theme}\"")),
                "ui.html missing JS theme entry for {theme}"
            );
        }
        assert!(UI_HTML.contains(r#"cmd: "set_theme""#));

        // 2. SFX toggle wired to `set_setting` (`sfx_enabled`), hud_cache wired, middle-click mapped to LWJGL2 `-98`
        assert!(UI_HTML.contains(r#"cmd: "set_setting", key: "sfx_enabled""#));
        assert!(UI_HTML.contains("hud_cache"));
        assert!(UI_HTML.contains("e.button === 1 ? -98"));
        assert!(UI_HTML.contains("Recommended: Borderless with the +1px option on."));

        // 3. Embedded MASH_CATALOG must expose exactly 168 unique modules with expected category totals
        let cat_marker = "const MASH_CATALOG = ";
        let cat_start = UI_HTML
            .find(cat_marker)
            .expect("MASH_CATALOG declaration missing in ui.html")
            + cat_marker.len();
        let cat_line_end = UI_HTML[cat_start..]
            .find(";\n")
            .or_else(|| UI_HTML[cat_start..].find(";\r\n"))
            .expect("MASH_CATALOG terminator missing in ui.html");
        let catalog: serde_json::Value =
            serde_json::from_str(&UI_HTML[cat_start..cat_start + cat_line_end])
                .expect("MASH_CATALOG must be valid JSON");
        let hud_common = catalog["hudCommon"]
            .as_array()
            .expect("MASH_CATALOG.hudCommon must be an array");
        let hud_common_ids: Vec<&str> = hud_common
            .iter()
            .filter_map(|entry| entry.get(1).and_then(serde_json::Value::as_str))
            .collect();
        assert!(
            hud_common_ids.contains(&"hud_use_global"),
            "MASH_CATALOG.hudCommon missing hud_use_global"
        );
        assert!(
            hud_common_ids.contains(&"hud_border_width"),
            "MASH_CATALOG.hudCommon missing hud_border_width"
        );
        let modules = catalog["modules"]
            .as_array()
            .expect("MASH_CATALOG.modules must be an array");
        assert_eq!(modules.len(), 168, "MASH_CATALOG must contain exactly 168 modules");

        let mut seen_ids = std::collections::HashSet::with_capacity(modules.len());
        let mut cat_counts: BTreeMap<&str, usize> = BTreeMap::new();
        for entry in modules {
            let id = entry["id"].as_str().expect("module entry must have string id");
            let cat = entry["cat"].as_str().expect("module entry must have string cat");
            assert!(seen_ids.insert(id), "duplicate module id in MASH_CATALOG: {id}");
            *cat_counts.entry(cat).or_insert(0) += 1;
        }
        assert_eq!(cat_counts.get("HUD").copied(), Some(66));
        assert_eq!(cat_counts.get("PVP").copied(), Some(22));
        assert_eq!(cat_counts.get("VISUAL").copied(), Some(24));
        assert_eq!(cat_counts.get("HYPIXEL").copied(), Some(12));
        assert_eq!(cat_counts.get("WORLD").copied(), Some(16));
        assert_eq!(cat_counts.get("ENGINE").copied(), Some(28));
        assert!(seen_ids.contains("wld_waypoints_local"));
        assert!(seen_ids.contains("wld_disconnect_confirm"));
        assert!(seen_ids.contains("hud_music"));

        let hud_music = modules
            .iter()
            .find(|m| m["id"].as_str() == Some("hud_music"))
            .expect("hud_music entry missing in MASH_CATALOG");
        assert_eq!(hud_music["cat"].as_str(), Some("HUD"));
        assert_eq!(hud_music["en"].as_str(), Some("Music"));
        assert_eq!(hud_music["fr"].as_str(), Some("Musique"));
        assert_eq!(hud_music["def"].as_i64(), Some(0));
        assert_eq!(hud_music["hud"].as_i64(), Some(1));
        let music_setting_ids: Vec<&str> = hud_music["s"]
            .as_array()
            .expect("hud_music.s must be an array")
            .iter()
            .filter_map(|s| s.get(1).and_then(serde_json::Value::as_str))
            .collect();
        assert_eq!(
            music_setting_ids,
            vec!["show_lyrics", "show_progress", "show_artist", "compact_mode"]
        );
        assert!(UI_HTML.contains("hud_music: [8, 224,"));

        // 4. Embedded MASH_EN_DESC must cover the exact same 168 module IDs
        let desc_marker = "const MASH_EN_DESC = ";
        let desc_start = UI_HTML
            .find(desc_marker)
            .expect("MASH_EN_DESC declaration missing in ui.html")
            + desc_marker.len();
        let desc_line_end = UI_HTML[desc_start..]
            .find(";\n")
            .or_else(|| UI_HTML[desc_start..].find(";\r\n"))
            .expect("MASH_EN_DESC terminator missing in ui.html");
        let en_desc: serde_json::Value =
            serde_json::from_str(&UI_HTML[desc_start..desc_start + desc_line_end])
                .expect("MASH_EN_DESC must be valid JSON");
        let en_desc_obj = en_desc
            .as_object()
            .expect("MASH_EN_DESC must be a JSON object");
        assert_eq!(en_desc_obj.len(), 168);
        assert_eq!(
            en_desc_obj.get("hud_music").and_then(serde_json::Value::as_str),
            Some("Displays Spotify / Apple Music title, artist, progress bar and live synced lyrics")
        );
        for &id in &seen_ids {
            assert!(en_desc_obj.contains_key(id), "MASH_EN_DESC missing {id}");
        }

        // 5. Zero removed legacy placebo module IDs anywhere in ui.html (38 ex-placebos)
        const REMOVED_PLACEBO_IDS: [&str; 38] = [
            "pvp_shield_sword_pos",
            "pvp_rod_tracer_vis",
            "pvp_potion_glint_col",
            "pvp_tall_grass_clear",
            "pvp_team_marker",
            "pvp_respawn_fast_ui",
            "pvp_hotbar_lock",
            "pvp_low_shield_fire_ext",
            "vis_motion_blur",
            "vis_menu_blur",
            "vis_scrollable_tooltips",
            "vis_clear_glass",
            "vis_hurt_flash_sky",
            "vis_void_tint",
            "vis_glint_particles",
            "vis_saturation_color",
            "vis_hotbar_style",
            "vis_xp_bar_clean",
            "vis_beacon_beam",
            "vis_falling_blocks",
            "hyp_autotip_reminder",
            "hyp_bedwars_team_color",
            "hyp_skywars_perk_timer",
            "hyp_bridge_goal_alert",
            "hyp_chat_copy",
            "hyp_friend_highlight",
            "hyp_party_chat_badge",
            "hyp_bed_destroy_alert",
            "hyp_sumo_border_warn",
            "hyp_quick_play_menu",
            "hyp_kill_counter",
            "hyp_winstreak_tracker",
            "hyp_chat_search",
            "hyp_anti_portal_trap_ui",
            "wld_lighting_debug",
            "wld_horse_stats",
            "wld_book_page_num",
            "wld_sign_search",
        ];
        for &legacy_id in &REMOVED_PLACEBO_IDS {
            assert!(
                !UI_HTML.contains(legacy_id),
                "ui.html still contains removed placebo module id: {legacy_id}"
            );
        }

        // 6. Global HUD scale, global visual style & adaptive hardware tier controls wired in ui.html
        for expected_key in [
            "global_hud_scale",
            "hud_anti_overlap",
            "global_hud_style_enabled",
            "global_hud_bg",
            "global_hud_bg_alpha",
            "global_hud_bg_color",
            "global_hud_border",
            "global_hud_border_color",
            "global_hud_border_width",
            "global_hud_radius",
            "global_hud_shadow",
            "global_hud_text_color",
            "global_hud_accent_color",
            "adaptive_performance_tier",
            "apply_global_hud_style_all",
        ] {
            assert!(
                UI_HTML.contains(expected_key),
                "ui.html missing control wiring for {expected_key}"
            );
        }
    }

    #[test]
    fn test_global_hud_and_adaptive_tier_properties_roundtrip_and_clamping() {
        let tmp = std::env::temp_dir().join("mashclient_global_hud_adaptive_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();
        let dir_str = tmp.to_string_lossy().into_owned();

        // 1. Exact defaults match purefps.properties contract
        let def = PureClientSettings::default();
        assert!((def.global_hud_scale - 1.0).abs() < 1e-5);
        assert!(def.hud_anti_overlap);
        assert!(!def.global_hud_style_enabled);
        assert!(def.global_hud_bg);
        assert_eq!(def.global_hud_bg_alpha, 80);
        assert_eq!(def.global_hud_bg_color, 0);
        assert!(def.global_hud_border);
        assert_eq!(def.global_hud_border_color, 0);
        assert!((def.global_hud_border_width - 1.0).abs() < 1e-5);
        assert!((def.global_hud_radius - 4.0).abs() < 1e-5);
        assert!(def.global_hud_shadow);
        assert_eq!(def.global_hud_text_color, 0);
        assert_eq!(def.global_hud_accent_color, 0);
        assert_eq!(def.adaptive_performance_tier, "auto");

        // 2. Round-trip write & read of all 14 keys in config/purefps.properties
        let mut cfg = PureClientSettings {
            global_hud_scale: 1.25,
            hud_anti_overlap: false,
            global_hud_style_enabled: true,
            global_hud_bg: false,
            global_hud_bg_alpha: 65,
            global_hud_bg_color: -15_658_735, // 0xFF111111
            global_hud_border: false,
            global_hud_border_color: -1_523_366, // 0xFFE8C15A
            global_hud_border_width: 2.5,
            global_hud_radius: 7.5,
            global_hud_shadow: false,
            global_hud_text_color: -1, // 0xFFFFFFFF
            global_hud_accent_color: -13_315_175, // 0xFF34D399
            adaptive_performance_tier: "high".to_owned(),
            ..PureClientSettings::default()
        };

        cfg.save_to_game_dir(&dir_str).unwrap();
        let props_text =
            std::fs::read_to_string(tmp.join("config").join("purefps.properties")).unwrap();
        for expected_line in [
            "globalHudScale=1.25",
            "hudAntiOverlap=false",
            "globalHudStyleEnabled=true",
            "globalHudBg=false",
            "globalHudBgAlpha=65",
            "globalHudBgColor=-15658735",
            "globalHudBorder=false",
            "globalHudBorderColor=-1523366",
            "globalHudBorderWidth=2.5",
            "globalHudRadius=7.5",
            "globalHudShadow=false",
            "globalHudTextColor=-1",
            "globalHudAccentColor=-13315175",
            "adaptivePerformanceTier=high",
        ] {
            assert!(
                props_text.contains(expected_line),
                "purefps.properties missing '{expected_line}'\ncontent:\n{props_text}"
            );
        }

        let reloaded = PureClientSettings::load_from_game_dir(&dir_str);
        assert!((reloaded.global_hud_scale - 1.25).abs() < 1e-5);
        assert!(!reloaded.hud_anti_overlap);
        assert!(reloaded.global_hud_style_enabled);
        assert!(!reloaded.global_hud_bg);
        assert_eq!(reloaded.global_hud_bg_alpha, 65);
        assert_eq!(reloaded.global_hud_bg_color, -15_658_735);
        assert!(!reloaded.global_hud_border);
        assert_eq!(reloaded.global_hud_border_color, -1_523_366);
        assert!((reloaded.global_hud_border_width - 2.5).abs() < 1e-5);
        assert!((reloaded.global_hud_radius - 7.5).abs() < 1e-5);
        assert!(!reloaded.global_hud_shadow);
        assert_eq!(reloaded.global_hud_text_color, -1);
        assert_eq!(reloaded.global_hud_accent_color, -13_315_175);
        assert_eq!(reloaded.adaptive_performance_tier, "high");

        // 3. Strict clamping via set_field & purefps.properties on out-of-range / invalid values
        let mut clamp_cfg = PureClientSettings::default();
        assert!(!clamp_cfg.set_field("global_hud_scale", &serde_json::json!("bad")));
        assert!(!clamp_cfg.set_field("global_hud_bg_alpha", &serde_json::json!("bad")));
        assert!(!clamp_cfg.set_field("adaptive_performance_tier", &serde_json::json!(42)));

        assert!(clamp_cfg.set_field("global_hud_scale", &serde_json::json!(5.0)));
        assert!((clamp_cfg.global_hud_scale - 2.0).abs() < 1e-5);
        assert!(clamp_cfg.set_field("global_hud_scale", &serde_json::json!(0.1)));
        assert!((clamp_cfg.global_hud_scale - 0.5).abs() < 1e-5);

        assert!(clamp_cfg.set_field("global_hud_bg_alpha", &serde_json::json!(250)));
        assert_eq!(clamp_cfg.global_hud_bg_alpha, 100);
        assert!(clamp_cfg.set_field("global_hud_bg_alpha", &serde_json::json!(-20)));
        assert_eq!(clamp_cfg.global_hud_bg_alpha, 0);

        assert!(clamp_cfg.set_field("global_hud_border_width", &serde_json::json!(9.0)));
        assert!((clamp_cfg.global_hud_border_width - 3.0).abs() < 1e-5);
        assert!(clamp_cfg.set_field("global_hud_border_width", &serde_json::json!(0.0)));
        assert!((clamp_cfg.global_hud_border_width - 0.5).abs() < 1e-5);

        assert!(clamp_cfg.set_field("global_hud_radius", &serde_json::json!(99.0)));
        assert!((clamp_cfg.global_hud_radius - 12.0).abs() < 1e-5);
        assert!(clamp_cfg.set_field("global_hud_radius", &serde_json::json!(-5.0)));
        assert!((clamp_cfg.global_hud_radius - 0.0).abs() < 1e-5);

        assert!(clamp_cfg.set_field("adaptive_performance_tier", &serde_json::json!("LOW")));
        assert_eq!(clamp_cfg.adaptive_performance_tier, "low");
        assert!(clamp_cfg.set_field("adaptive_performance_tier", &serde_json::json!("mid")));
        assert_eq!(clamp_cfg.adaptive_performance_tier, "mid");
        assert!(clamp_cfg.set_field("adaptive_performance_tier", &serde_json::json!("ultra")));
        assert_eq!(clamp_cfg.adaptive_performance_tier, "auto");
        // HUD appearance & adaptive tier edits must not clobber active profile
        assert_eq!(clamp_cfg.active_profile, PureProfile::Balanced);

        // Unsigned 32-bit ARGB input from JSON converts losslessly to signed i32
        assert!(clamp_cfg.set_field("global_hud_accent_color", &serde_json::json!(0xFF34_D399u32)));
        assert_eq!(clamp_cfg.global_hud_accent_color, 0xFF34_D399u32 as i32);

        // Disk out-of-range + NaN + hex ARGB clamping
        std::fs::write(
            tmp.join("config").join("purefps.properties"),
            "globalHudScale=9.5\n\
             globalHudBgAlpha=-15\n\
             globalHudBorderWidth=0.1\n\
             globalHudRadius=42.0\n\
             globalHudBgColor=0xCC111114\n\
             adaptivePerformanceTier=unknown_tier\n",
        )
        .unwrap();
        let disk_clamped = PureClientSettings::load_from_game_dir(&dir_str);
        assert!((disk_clamped.global_hud_scale - 2.0).abs() < 1e-5);
        assert_eq!(disk_clamped.global_hud_bg_alpha, 0);
        assert!((disk_clamped.global_hud_border_width - 0.5).abs() < 1e-5);
        assert!((disk_clamped.global_hud_radius - 12.0).abs() < 1e-5);
        assert_eq!(disk_clamped.global_hud_bg_color, 0xCC11_1114u32 as i32);
        assert_eq!(disk_clamped.adaptive_performance_tier, "auto");

        // NaN/Inf sanitization
        let mut nan_cfg = PureClientSettings {
            global_hud_scale: f32::NAN,
            global_hud_border_width: f32::INFINITY,
            global_hud_radius: f32::NEG_INFINITY,
            ..PureClientSettings::default()
        };
        nan_cfg.sanitize_bounds();
        assert!((nan_cfg.global_hud_scale - 1.0).abs() < 1e-5);
        assert!((nan_cfg.global_hud_border_width - 1.0).abs() < 1e-5);
        assert!((nan_cfg.global_hud_radius - 4.0).abs() < 1e-5);

        // 4. Backward-compatible serde deserialization when all 14 fields are absent + profile bundle round-trip
        let mut serialized = serde_json::to_value(&cfg).unwrap();
        let obj = serialized.as_object_mut().unwrap();
        for key in [
            "global_hud_scale",
            "hud_anti_overlap",
            "global_hud_style_enabled",
            "global_hud_bg",
            "global_hud_bg_alpha",
            "global_hud_bg_color",
            "global_hud_border",
            "global_hud_border_color",
            "global_hud_border_width",
            "global_hud_radius",
            "global_hud_shadow",
            "global_hud_text_color",
            "global_hud_accent_color",
            "adaptive_performance_tier",
        ] {
            obj.remove(key);
        }
        let compat: PureClientSettings = serde_json::from_value(serialized).unwrap();
        assert!((compat.global_hud_scale - 1.0).abs() < 1e-5);
        assert!(compat.hud_anti_overlap);
        assert!(!compat.global_hud_style_enabled);
        assert_eq!(compat.global_hud_bg_alpha, 80);
        assert_eq!(compat.adaptive_performance_tier, "auto");

        let export_path = tmp.join("global_hud_profile.json");
        let mut mods = empty_modules_json();
        mods["modules"]["hud_fps"] = serde_json::json!({
            "enabled": true,
            "x": 24.0,
            "y": 32.0,
            "settings": { "hud_use_global": false }
        });
        let updated_count = apply_global_hud_style_to_all_modules(
            &mut cfg,
            &mut mods,
            &["hud_fps", "hud_cps", "hud_ping", "pvp_zoom"],
        );
        assert_eq!(updated_count, 3);
        assert!(cfg.global_hud_style_enabled);
        assert_eq!(mods["modules"]["hud_fps"]["settings"]["hud_use_global"], true);
        assert_eq!(mods["modules"]["hud_fps"]["x"], 24.0);
        assert_eq!(mods["modules"]["hud_cps"]["settings"]["hud_use_global"], true);
        assert_eq!(mods["modules"]["hud_ping"]["settings"]["hud_use_global"], true);
        assert!(mods["modules"].get("pvp_zoom").is_none());

        export_profile_bundle_to_path(&export_path, "Global HUD Preset", &cfg, &mods).unwrap();
        let imported = import_profile_bundle_from_path_in_dir(&tmp, &export_path).unwrap();
        assert!((imported.settings.global_hud_scale - 1.25).abs() < 1e-5);
        assert!(imported.settings.global_hud_style_enabled);
        assert_eq!(imported.settings.global_hud_bg_alpha, 65);
        assert_eq!(imported.settings.adaptive_performance_tier, "high");

        let _ = std::fs::remove_dir_all(&tmp);
    }
}
