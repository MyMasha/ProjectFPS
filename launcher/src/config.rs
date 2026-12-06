//! Configuration unifiée MashClient 4.5 (`purefps.properties` + `launcher.json` + `accounts.json` + `custom_profiles.json`).

use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;

static ACCOUNT_STORE_LOCK: Mutex<()> = Mutex::new(());
static CUSTOM_PROFILES_LOCK: Mutex<()> = Mutex::new(());
static ATOMIC_TMP_COUNTER: AtomicU64 = AtomicU64::new(1);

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
        match raw.trim().to_ascii_lowercase().as_str() {
            "fps" => Self::Fps,
            "balanced" => Self::Balanced,
            "quality" => Self::Quality,
            _ => Self::Custom,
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

fn strip_scheme_ascii_ignore_case<'a>(s: &'a str, scheme: &str) -> Option<&'a str> {
    if s.len() >= scheme.len()
        && s.is_char_boundary(scheme.len())
        && s[..scheme.len()].eq_ignore_ascii_case(scheme)
    {
        Some(&s[scheme.len()..])
    } else {
        None
    }
}

/// Valide et normalise une adresse de serveur Minecraft (`host` ou `host:port`) :
/// rejette les caractères de contrôle (`\r`, `\n`), espaces, schémas/chemins et préfixes `-` (anti-injection CLI).
pub fn sanitize_server_address(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    let without_scheme = strip_scheme_ascii_ignore_case(trimmed, "https://")
        .or_else(|| strip_scheme_ascii_ignore_case(trimmed, "http://"))
        .unwrap_or(trimmed);
    let clean = without_scheme.trim_end_matches('/');
    if clean.is_empty()
        || clean.len() > 255
        || clean.starts_with('-')
        || clean.contains('/')
        || clean.contains('\\')
        || clean.bytes().any(|b| b <= 0x20 || b == 0x7F)
    {
        return None;
    }
    let (host, port) = split_server_host_port(clean);
    if host.is_empty()
        || host.starts_with('-')
        || host.starts_with('.')
        || host.ends_with('.')
        || host.contains("..")
        || port == 0
        || !host
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'.' | b'-' | b'_'))
    {
        return None;
    }
    if clean.contains(':') {
        Some(format!("{host}:{port}"))
    } else {
        Some(host)
    }
}

pub fn sanitize_server_name(raw: &str, fallback: &str) -> String {
    let clean: String = raw
        .chars()
        .filter(|c| !c.is_control())
        .collect::<String>()
        .trim()
        .chars()
        .take(64)
        .collect();
    if clean.is_empty() {
        fallback.to_owned()
    } else {
        clean
    }
}

pub fn split_server_host_port(address: &str) -> (String, u16) {
    let trimmed = address.trim();
    if let Some((host, port_str)) = trimmed.rsplit_once(':') {
        if !host.is_empty() && !host.contains(':') {
            if let Ok(port) = port_str.parse::<u16>() {
                return (host.to_owned(), port);
            }
        }
    }
    (trimmed.to_owned(), 25565)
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

pub fn normalize_language(raw: &str) -> String {
    if raw.trim().eq_ignore_ascii_case("fr") || raw.trim().to_ascii_lowercase().starts_with("fr") {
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
        let jh = PathBuf::from(java_home);
        if let Some(javaw) = crate::runtimes::find_javaw_inside_dir(&jh) {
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
        Path::new(local_appdata).join("Programs").join("PrismLauncher").join("java"),
    ];
    for root in &search_roots {
        let Ok(entries) = std::fs::read_dir(root) else {
            continue;
        };
        for entry in entries.flatten() {
            let folder_name = entry.file_name().to_string_lossy().to_ascii_lowercase();
            if folder_name.contains("8") || folder_name.contains("1.8") || folder_name.contains("legacy") {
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
        let mut score: i64 = 10_000;
        if probe.is_64bit {
            score += 5_000;
        }
        if probe.update_version > 0 && probe.update_version < 161 {
            // Legacy Java 8 (< 8u161) lacks modern TLS 1.2 default & DigiCert Global Root G2
            score -= 3_000;
        }
        score += i64::from(probe.update_version) * 10;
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

    best.map(|(_, p)| p.to_string_lossy().to_string())
        .unwrap_or_default()
}

pub fn detect_minecraft_189_dirs(appdata: &str, _local_appdata: &str) -> (String, String, String) {
    let purefps_root = Path::new(appdata).join(".PureFPS");
    let game_dir = purefps_root.to_string_lossy().to_string();
    let libs_dir = purefps_root.join("libraries").to_string_lossy().to_string();
    let assets_dir = purefps_root.join("assets").to_string_lossy().to_string();
    (game_dir, libs_dir, assets_dir)
}

pub fn resolve_user_appdata() -> String {
    if let Ok(v) = std::env::var("APPDATA") {
        if !v.trim().is_empty() {
            return v;
        }
    }
    if let Ok(profile) = std::env::var("USERPROFILE") {
        if !profile.trim().is_empty() {
            return Path::new(&profile)
                .join("AppData")
                .join("Roaming")
                .to_string_lossy()
                .to_string();
        }
    }
    if let Ok(home) = std::env::var("HOME") {
        if !home.trim().is_empty() {
            return Path::new(&home)
                .join(".local")
                .join("share")
                .to_string_lossy()
                .to_string();
        }
    }
    ".".to_owned()
}

pub fn resolve_user_local_appdata() -> String {
    if let Ok(v) = std::env::var("LOCALAPPDATA") {
        if !v.trim().is_empty() {
            return v;
        }
    }
    if let Ok(profile) = std::env::var("USERPROFILE") {
        if !profile.trim().is_empty() {
            return Path::new(&profile)
                .join("AppData")
                .join("Local")
                .to_string_lossy()
                .to_string();
        }
    }
    resolve_user_appdata()
}

impl Default for LauncherPrefs {
    fn default() -> Self {
        let appdata = resolve_user_appdata();
        let local_appdata = resolve_user_local_appdata();

        let java_path = detect_java8_path(&appdata, &local_appdata);
        let (game_dir, libraries_dir, assets_dir) = detect_minecraft_189_dirs(&appdata, &local_appdata);

        Self {
            ram_mb: 3072,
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
        }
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
        let uuid_clean: String = acc.uuid.chars().filter(|c| c.is_ascii_hexdigit()).collect();
        !acc.username.trim().is_empty()
            && uuid_clean.len() == 32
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
}

impl From<&MicrosoftAccount> for PublicAccountView {
    fn from(acc: &MicrosoftAccount) -> Self {
        Self {
            username: acc.username.clone(),
            uuid: acc.uuid.clone(),
            active: true,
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
    "1.0.0".to_owned()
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

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PureClientSettings {
    pub active_profile: PureProfile,
    pub enabled: bool,

    // Modules MashClient 4.4
    pub custom_main_menu: bool,
    #[serde(default = "default_true")]
    pub black_hole_menu_sound: bool,
    #[serde(default = "default_true")]
    pub tnt_timer: bool,
    #[serde(default = "default_true")]
    pub borderless_fullscreen: bool,
    #[serde(default)]
    pub borderless_dwm_safe: bool,
    pub smooth_client_font: bool,
    pub hud_enabled: bool,
    pub hud_fps_cps: bool,
    pub hud_ping: bool,
    pub hud_sprint_status: bool,
    pub hud_keystrokes: bool,
    pub hud_armor: bool,
    pub toggle_sprint: bool,
    pub sprint_toggled_active: bool,
    pub zoom_enabled: bool,
    pub zoom_smooth_camera: bool,
    pub fullbright: bool,
    pub low_fire: bool,
    pub no_hurt_cam: bool,
    pub static_fov: bool,
    pub transparent_chat: bool,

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
    pub fast_nametags: bool,
    pub fast_armor_stands: bool,
    pub fast_item_frames: bool,
    pub max_item_frame_distance: i32,
    pub fast_player_rendering: bool,
    pub fast_sign_text: bool,
    pub multi_threaded_chunk_build: bool,
    pub entity_occlusion_culling: bool,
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
            custom_main_menu: true,
            black_hole_menu_sound: true,
            tnt_timer: true,
            borderless_fullscreen: true,
            borderless_dwm_safe: false,
            smooth_client_font: true,
            hud_enabled: true,
            hud_fps_cps: true,
            hud_ping: true,
            hud_sprint_status: true,
            hud_keystrokes: false,
            hud_armor: true,
            toggle_sprint: true,
            sprint_toggled_active: true,
            zoom_enabled: true,
            zoom_smooth_camera: false,
            fullbright: true,
            low_fire: true,
            no_hurt_cam: false,
            static_fov: false,
            transparent_chat: false,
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
            fast_nametags: true,
            fast_armor_stands: true,
            fast_item_frames: true,
            max_item_frame_distance: 48,
            fast_player_rendering: true,
            fast_sign_text: true,
            multi_threaded_chunk_build: true,
            entity_occlusion_culling: true,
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
        self.fast_armor_stands = true;
        self.fast_item_frames = true;
        self.multi_threaded_chunk_build = true;

        match profile {
            PureProfile::Fps => {
                self.smart_animations = true;
                self.limit_distant_glint = true;
                self.entity_occlusion_culling = true;
                self.fast_nametags = true;
                self.max_item_frame_distance = 36;
                self.fast_player_rendering = true;
                self.fast_sign_text = true;
                self.max_entity_render_distance = 48;
                self.max_tile_entity_render_distance = 32;
                self.max_particles_per_layer = 250;
                self.skip_client_skylight_updates = true;
                self.unfocused_fps_limit = 30;
                self.island_core_culling = true;
                self.smart_chunk_updates = true;
                self.menu_world_unload = true;
            }
            PureProfile::Balanced => {
                self.smart_animations = true;
                self.limit_distant_glint = true;
                self.entity_occlusion_culling = true;
                self.fast_nametags = true;
                self.max_item_frame_distance = 48;
                self.fast_player_rendering = true;
                self.fast_sign_text = true;
                self.max_entity_render_distance = 64;
                self.max_tile_entity_render_distance = 48;
                self.max_particles_per_layer = 1000;
                self.skip_client_skylight_updates = false;
                self.unfocused_fps_limit = 30;
                self.island_core_culling = true;
                self.smart_chunk_updates = true;
                self.menu_world_unload = true;
            }
            PureProfile::Quality => {
                self.smart_animations = false;
                self.limit_distant_glint = false;
                self.entity_occlusion_culling = false;
                self.fast_nametags = false;
                self.max_item_frame_distance = 96;
                self.fast_player_rendering = false;
                self.fast_sign_text = false;
                self.max_entity_render_distance = 128;
                self.max_tile_entity_render_distance = 128;
                self.max_particles_per_layer = 4000;
                self.skip_client_skylight_updates = false;
                self.unfocused_fps_limit = 30;
                self.island_core_culling = false;
                self.smart_chunk_updates = false;
                self.menu_world_unload = false;
            }
            PureProfile::Custom => {}
        }
        self.active_profile = profile;
    }

    pub fn sanitize_bounds(&mut self) {
        self.max_item_frame_distance = self.max_item_frame_distance.clamp(16, 160);
        self.max_entity_render_distance = self.max_entity_render_distance.clamp(16, 160);
        self.max_tile_entity_render_distance = self.max_tile_entity_render_distance.clamp(16, 160);
        self.max_particles_per_layer = self.max_particles_per_layer.clamp(100, 4000);
        self.unfocused_fps_limit = self.unfocused_fps_limit.clamp(5, 60);
        self.language = normalize_language(&self.language);
    }

    pub fn set_field(&mut self, key: &str, value: &serde_json::Value) -> bool {
        let parse_i32 = || -> Option<i32> {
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
        };
        let mut engine_edited = false;

        match key {
            "enabled" => {
                let Some(b) = value.as_bool() else { return false; };
                self.enabled = b;
                engine_edited = true;
            }
            "custom_main_menu" => { let Some(b) = value.as_bool() else { return false; }; self.custom_main_menu = b; }
            "black_hole_menu_sound" => { let Some(b) = value.as_bool() else { return false; }; self.black_hole_menu_sound = b; }
            "tnt_timer" => { let Some(b) = value.as_bool() else { return false; }; self.tnt_timer = b; }
            "borderless_fullscreen" => { let Some(b) = value.as_bool() else { return false; }; self.borderless_fullscreen = b; }
            "borderless_dwm_safe" => { let Some(b) = value.as_bool() else { return false; }; self.borderless_dwm_safe = b; }
            "smooth_client_font" => { let Some(b) = value.as_bool() else { return false; }; self.smooth_client_font = b; }
            "hud_enabled" => { let Some(b) = value.as_bool() else { return false; }; self.hud_enabled = b; }
            "hud_fps_cps" => { let Some(b) = value.as_bool() else { return false; }; self.hud_fps_cps = b; }
            "hud_ping" => { let Some(b) = value.as_bool() else { return false; }; self.hud_ping = b; }
            "hud_sprint_status" => { let Some(b) = value.as_bool() else { return false; }; self.hud_sprint_status = b; }
            "hud_keystrokes" => { let Some(b) = value.as_bool() else { return false; }; self.hud_keystrokes = b; }
            "hud_armor" => { let Some(b) = value.as_bool() else { return false; }; self.hud_armor = b; }
            "toggle_sprint" => { let Some(b) = value.as_bool() else { return false; }; self.toggle_sprint = b; }
            "sprint_toggled_active" => { let Some(b) = value.as_bool() else { return false; }; self.sprint_toggled_active = b; }
            "zoom_enabled" => { let Some(b) = value.as_bool() else { return false; }; self.zoom_enabled = b; }
            "zoom_smooth_camera" => { let Some(b) = value.as_bool() else { return false; }; self.zoom_smooth_camera = b; }
            "fullbright" => { let Some(b) = value.as_bool() else { return false; }; self.fullbright = b; }
            "low_fire" => { let Some(b) = value.as_bool() else { return false; }; self.low_fire = b; }
            "no_hurt_cam" => { let Some(b) = value.as_bool() else { return false; }; self.no_hurt_cam = b; }
            "static_fov" => { let Some(b) = value.as_bool() else { return false; }; self.static_fov = b; }
            "transparent_chat" => { let Some(b) = value.as_bool() else { return false; }; self.transparent_chat = b; }

            "disable_gl_error_checks" => { let Some(b) = value.as_bool() else { return false; }; self.disable_gl_error_checks = b; engine_edited = true; }
            "hardware_region_vao" => { let Some(b) = value.as_bool() else { return false; }; self.hardware_region_vao = b; engine_edited = true; }
            "region_multi_draw" => { let Some(b) = value.as_bool() else { return false; }; self.region_multi_draw = b; engine_edited = true; }
            "lazy_terrain_setup" => { let Some(b) = value.as_bool() else { return false; }; self.lazy_terrain_setup = b; engine_edited = true; }
            "limit_distant_glint" => { let Some(b) = value.as_bool() else { return false; }; self.limit_distant_glint = b; engine_edited = true; }
            "fast_item_render" => { let Some(b) = value.as_bool() else { return false; }; self.fast_item_render = b; engine_edited = true; }
            "fast_baked_item_models" => { let Some(b) = value.as_bool() else { return false; }; self.fast_baked_item_models = b; engine_edited = true; }
            "skip_void_fog_loop" => { let Some(b) = value.as_bool() else { return false; }; self.skip_void_fog_loop = b; engine_edited = true; }
            "fast_fbo_blit" => { let Some(b) = value.as_bool() else { return false; }; self.fast_fbo_blit = b; engine_edited = true; }
            "fast_frustum_pvertex" => { let Some(b) = value.as_bool() else { return false; }; self.fast_frustum_pvertex = b; engine_edited = true; }
            "async_skin_upload_pacing" => { let Some(b) = value.as_bool() else { return false; }; self.async_skin_upload_pacing = b; engine_edited = true; }
            "fast_scoreboard" => { let Some(b) = value.as_bool() else { return false; }; self.fast_scoreboard = b; engine_edited = true; }
            "fast_nametags" => { let Some(b) = value.as_bool() else { return false; }; self.fast_nametags = b; engine_edited = true; }
            "fast_armor_stands" => { let Some(b) = value.as_bool() else { return false; }; self.fast_armor_stands = b; engine_edited = true; }
            "fast_item_frames" => { let Some(b) = value.as_bool() else { return false; }; self.fast_item_frames = b; engine_edited = true; }
            "fast_player_rendering" => { let Some(b) = value.as_bool() else { return false; }; self.fast_player_rendering = b; engine_edited = true; }
            "fast_sign_text" => { let Some(b) = value.as_bool() else { return false; }; self.fast_sign_text = b; engine_edited = true; }
            "multi_threaded_chunk_build" => { let Some(b) = value.as_bool() else { return false; }; self.multi_threaded_chunk_build = b; engine_edited = true; }
            "entity_occlusion_culling" => { let Some(b) = value.as_bool() else { return false; }; self.entity_occlusion_culling = b; engine_edited = true; }
            "smart_animations" => { let Some(b) = value.as_bool() else { return false; }; self.smart_animations = b; engine_edited = true; }
            "skip_client_skylight_updates" => { let Some(b) = value.as_bool() else { return false; }; self.skip_client_skylight_updates = b; engine_edited = true; }
            "unfocused_fps_limiter" => { let Some(b) = value.as_bool() else { return false; }; self.unfocused_fps_limiter = b; engine_edited = true; }
            "island_core_culling" => { let Some(b) = value.as_bool() else { return false; }; self.island_core_culling = b; engine_edited = true; }
            "smart_chunk_updates" => { let Some(b) = value.as_bool() else { return false; }; self.smart_chunk_updates = b; engine_edited = true; }
            "menu_world_unload" => { let Some(b) = value.as_bool() else { return false; }; self.menu_world_unload = b; engine_edited = true; }
            "max_item_frame_distance" => {
                let Some(n) = parse_i32() else { return false; };
                self.max_item_frame_distance = n.clamp(16, 160);
                engine_edited = true;
            }
            "max_entity_render_distance" => {
                let Some(n) = parse_i32() else { return false; };
                self.max_entity_render_distance = n.clamp(16, 160);
                engine_edited = true;
            }
            "max_tile_entity_render_distance" => {
                let Some(n) = parse_i32() else { return false; };
                self.max_tile_entity_render_distance = n.clamp(16, 160);
                engine_edited = true;
            }
            "max_particles_per_layer" => {
                let Some(n) = parse_i32() else { return false; };
                self.max_particles_per_layer = n.clamp(100, 4000);
                engine_edited = true;
            }
            "unfocused_fps_limit" => {
                let Some(n) = parse_i32() else { return false; };
                self.unfocused_fps_limit = n.clamp(5, 60);
                engine_edited = true;
            }
            "language" => {
                let Some(s) = value.as_str() else { return false; };
                self.language = normalize_language(s);
            }
            _ => return false,
        }

        if engine_edited {
            self.active_profile = PureProfile::Custom;
        }
        true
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

        let b = |m: &BTreeMap<String, String>, key: &str, def: bool| -> bool {
            m.get(key)
                .map(|v| v.eq_ignore_ascii_case("true"))
                .unwrap_or(def)
        };
        let i = |m: &BTreeMap<String, String>, key: &str, def: i32| -> i32 {
            m.get(key).and_then(|v| v.parse::<i32>().ok()).unwrap_or(def)
        };

        if let Some(prof) = map.get("activeProfile") {
            s.active_profile = PureProfile::from_id(prof);
        }
        if let Some(lang) = map.get("language") {
            s.language = normalize_language(lang);
        }
        s.enabled = b(&map, "enabled", s.enabled);
        s.custom_main_menu = b(&map, "customMainMenu", s.custom_main_menu);
        s.black_hole_menu_sound = b(&map, "blackHoleMenuSound", s.black_hole_menu_sound);
        s.tnt_timer = b(&map, "tntTimer", s.tnt_timer);
        s.borderless_fullscreen = b(&map, "borderlessFullscreen", s.borderless_fullscreen);
        s.borderless_dwm_safe = b(&map, "borderlessDwmSafe", s.borderless_dwm_safe);
        s.smooth_client_font = b(&map, "smoothClientFont", s.smooth_client_font);
        s.hud_enabled = b(&map, "hudEnabled", s.hud_enabled);
        s.hud_fps_cps = b(&map, "hudFpsCps", s.hud_fps_cps);
        s.hud_ping = b(&map, "hudPing", s.hud_ping);
        s.hud_sprint_status = b(&map, "hudSprintStatus", s.hud_sprint_status);
        s.hud_keystrokes = b(&map, "hudKeystrokes", s.hud_keystrokes);
        s.hud_armor = b(&map, "hudArmor", s.hud_armor);
        s.toggle_sprint = b(&map, "toggleSprint", s.toggle_sprint);
        s.sprint_toggled_active = b(&map, "sprintToggledActive", s.sprint_toggled_active);
        s.zoom_enabled = b(&map, "zoomEnabled", s.zoom_enabled);
        s.zoom_smooth_camera = b(&map, "zoomSmoothCamera", s.zoom_smooth_camera);
        s.fullbright = b(&map, "fullbright", s.fullbright);
        s.low_fire = b(&map, "lowFire", s.low_fire);
        s.no_hurt_cam = b(&map, "noHurtCam", s.no_hurt_cam);
        s.static_fov = b(&map, "staticFov", s.static_fov);
        s.transparent_chat = b(&map, "transparentChat", s.transparent_chat);

        s.disable_gl_error_checks = b(&map, "disableGlErrorChecks", s.disable_gl_error_checks);
        s.hardware_region_vao = b(&map, "hardwareRegionVao", s.hardware_region_vao);
        s.region_multi_draw = b(&map, "regionMultiDraw", s.region_multi_draw);
        s.lazy_terrain_setup = b(&map, "lazyTerrainSetup", s.lazy_terrain_setup);
        s.limit_distant_glint = b(&map, "limitDistantGlint", s.limit_distant_glint);
        s.fast_item_render = b(&map, "fastItemRender", s.fast_item_render);
        s.fast_baked_item_models = b(&map, "fastBakedItemModels", s.fast_baked_item_models);
        s.skip_void_fog_loop = b(&map, "skipVoidFogLoop", s.skip_void_fog_loop);
        s.fast_fbo_blit = b(&map, "fastFboBlit", s.fast_fbo_blit);
        s.fast_frustum_pvertex = b(&map, "fastFrustumPVertex", s.fast_frustum_pvertex);
        s.async_skin_upload_pacing = b(&map, "asyncSkinUploadPacing", s.async_skin_upload_pacing);
        s.fast_scoreboard = b(&map, "fastScoreboard", s.fast_scoreboard);
        s.fast_nametags = b(&map, "fastNametags", s.fast_nametags);
        s.fast_armor_stands = b(&map, "fastArmorStands", s.fast_armor_stands);
        s.fast_item_frames = b(&map, "fastItemFrames", s.fast_item_frames);
        s.max_item_frame_distance = i(&map, "maxItemFrameDistance", s.max_item_frame_distance);
        s.fast_player_rendering = b(&map, "fastPlayerRendering", s.fast_player_rendering);
        s.fast_sign_text = b(&map, "fastSignText", s.fast_sign_text);
        s.multi_threaded_chunk_build = b(&map, "multiThreadedChunkBuild", s.multi_threaded_chunk_build);
        s.entity_occlusion_culling = b(&map, "entityOcclusionCulling", s.entity_occlusion_culling);
        s.smart_animations = b(&map, "smartAnimations", s.smart_animations);
        s.max_entity_render_distance = i(&map, "maxEntityRenderDistance", s.max_entity_render_distance);
        s.max_tile_entity_render_distance =
            i(&map, "maxTileEntityRenderDistance", s.max_tile_entity_render_distance);
        s.max_particles_per_layer = i(&map, "maxParticlesPerLayer", s.max_particles_per_layer);
        s.skip_client_skylight_updates =
            b(&map, "skipClientSkylightUpdates", s.skip_client_skylight_updates);
        s.unfocused_fps_limiter = b(&map, "unfocusedFpsLimiter", s.unfocused_fps_limiter);
        s.unfocused_fps_limit = i(&map, "unfocusedFpsLimit", s.unfocused_fps_limit);
        s.island_core_culling = b(&map, "islandCoreCulling", s.island_core_culling);
        s.smart_chunk_updates = b(&map, "smartChunkUpdates", s.smart_chunk_updates);
        s.menu_world_unload = b(&map, "menuWorldUnload", s.menu_world_unload);

        s.sanitize_bounds();
        s.extra_props = map;
        s
    }

    pub fn save_to_game_dir(&self, game_dir: &str) -> Result<(), String> {
        let config_dir = Path::new(game_dir).join("config");
        std::fs::create_dir_all(&config_dir).map_err(|e| format!("Création dossier config: {e}"))?;
        let path = config_dir.join("purefps.properties");

        let mut map = self.extra_props.clone();
        map.insert("activeProfile".into(), self.active_profile.id().into());
        map.insert("language".into(), normalize_language(&self.language));
        map.insert("enabled".into(), self.enabled.to_string());
        map.insert("customMainMenu".into(), self.custom_main_menu.to_string());
        map.insert(
            "blackHoleMenuSound".into(),
            self.black_hole_menu_sound.to_string(),
        );
        map.insert("tntTimer".into(), self.tnt_timer.to_string());
        map.insert("borderlessFullscreen".into(), self.borderless_fullscreen.to_string());
        map.insert("borderlessDwmSafe".into(), self.borderless_dwm_safe.to_string());
        map.insert("smoothClientFont".into(), self.smooth_client_font.to_string());
        map.insert("hudEnabled".into(), self.hud_enabled.to_string());
        map.insert("hudFpsCps".into(), self.hud_fps_cps.to_string());
        map.insert("hudPing".into(), self.hud_ping.to_string());
        map.insert("hudSprintStatus".into(), self.hud_sprint_status.to_string());
        map.insert("hudKeystrokes".into(), self.hud_keystrokes.to_string());
        map.insert("hudArmor".into(), self.hud_armor.to_string());
        map.insert("toggleSprint".into(), self.toggle_sprint.to_string());
        map.insert("sprintToggledActive".into(), self.sprint_toggled_active.to_string());
        map.insert("zoomEnabled".into(), self.zoom_enabled.to_string());
        map.insert("zoomSmoothCamera".into(), self.zoom_smooth_camera.to_string());
        map.insert("fullbright".into(), self.fullbright.to_string());
        map.insert("lowFire".into(), self.low_fire.to_string());
        map.insert("noHurtCam".into(), self.no_hurt_cam.to_string());
        map.insert("staticFov".into(), self.static_fov.to_string());
        map.insert("transparentChat".into(), self.transparent_chat.to_string());

        map.insert("disableGlErrorChecks".into(), self.disable_gl_error_checks.to_string());
        map.insert("hardwareRegionVao".into(), self.hardware_region_vao.to_string());
        map.insert("regionMultiDraw".into(), self.region_multi_draw.to_string());
        map.insert("lazyTerrainSetup".into(), self.lazy_terrain_setup.to_string());
        map.insert("limitDistantGlint".into(), self.limit_distant_glint.to_string());
        map.insert("fastItemRender".into(), self.fast_item_render.to_string());
        map.insert("fastBakedItemModels".into(), self.fast_baked_item_models.to_string());
        map.insert("skipVoidFogLoop".into(), self.skip_void_fog_loop.to_string());
        map.insert("fastFboBlit".into(), self.fast_fbo_blit.to_string());
        map.insert("fastFrustumPVertex".into(), self.fast_frustum_pvertex.to_string());
        map.insert("asyncSkinUploadPacing".into(), self.async_skin_upload_pacing.to_string());
        map.insert("fastScoreboard".into(), self.fast_scoreboard.to_string());
        map.insert("fastNametags".into(), self.fast_nametags.to_string());
        map.insert("fastArmorStands".into(), self.fast_armor_stands.to_string());
        map.insert("fastItemFrames".into(), self.fast_item_frames.to_string());
        map.insert("maxItemFrameDistance".into(), self.max_item_frame_distance.to_string());
        map.insert("fastPlayerRendering".into(), self.fast_player_rendering.to_string());
        map.insert("fastSignText".into(), self.fast_sign_text.to_string());
        map.insert("multiThreadedChunkBuild".into(), self.multi_threaded_chunk_build.to_string());
        map.insert("entityOcclusionCulling".into(), self.entity_occlusion_culling.to_string());
        map.insert("smartAnimations".into(), self.smart_animations.to_string());
        map.insert("maxEntityRenderDistance".into(), self.max_entity_render_distance.to_string());
        map.insert(
            "maxTileEntityRenderDistance".into(),
            self.max_tile_entity_render_distance.to_string(),
        );
        map.insert("maxParticlesPerLayer".into(), self.max_particles_per_layer.to_string());
        map.insert(
            "skipClientSkylightUpdates".into(),
            self.skip_client_skylight_updates.to_string(),
        );
        map.insert("unfocusedFpsLimiter".into(), self.unfocused_fps_limiter.to_string());
        map.insert("unfocusedFpsLimit".into(), self.unfocused_fps_limit.to_string());
        map.insert("islandCoreCulling".into(), self.island_core_culling.to_string());
        map.insert("smartChunkUpdates".into(), self.smart_chunk_updates.to_string());
        map.insert("menuWorldUnload".into(), self.menu_world_unload.to_string());

        let mut out = String::from("# MashClient 1.0.0 Configuration\n");
        for (k, v) in &map {
            let clean_k: String = k
                .chars()
                .filter(|c| !c.is_control() && !matches!(c, '=' | ':' | '#' | '!' | '\r' | '\n'))
                .collect();
            if clean_k.is_empty() {
                continue;
            }
            let clean_v: String = v
                .chars()
                .filter(|c| !matches!(c, '\r' | '\n' | '\0'))
                .collect();
            out.push_str(&clean_k);
            out.push('=');
            out.push_str(&clean_v);
            out.push('\n');
        }
        write_file_atomic(&path, &out, false)
            .map_err(|e| format!("Écriture purefps.properties: {e}"))?;

        if self.enabled && matches!(self.active_profile, PureProfile::Fps | PureProfile::Balanced) {
            self.sync_vanilla_options_txt(game_dir);
        }
        Ok(())
    }

    /// Débride automatiquement les réglages bloquants de Minecraft Vanilla (`options.txt`) :
    /// `useVbo:true`, `enableVsync:false`, `maxFps:260` (FPS illimités)
    /// et désactive le plein écran exclusif lorsque `borderless_fullscreen` est actif.
    pub fn sync_vanilla_options_txt(&self, game_dir: &str) {
        let options_path = Path::new(game_dir).join("options.txt");
        let Ok(existing) = std::fs::read_to_string(&options_path) else {
            return;
        };

        let mut updated_lines: Vec<String> = Vec::new();
        let mut saw_vbo = false;
        let mut saw_vsync = false;
        let mut saw_max_fps = false;
        let mut saw_fullscreen = false;
        let mut changed = false;

        for line in existing.lines() {
            if line.starts_with("useVbo:") {
                saw_vbo = true;
                if line.trim() != "useVbo:true" {
                    updated_lines.push("useVbo:true".to_owned());
                    changed = true;
                } else {
                    updated_lines.push(line.to_owned());
                }
            } else if line.starts_with("enableVsync:") {
                saw_vsync = true;
                if line.trim() != "enableVsync:false" {
                    updated_lines.push("enableVsync:false".to_owned());
                    changed = true;
                } else {
                    updated_lines.push(line.to_owned());
                }
            } else if let Some(raw_fps) = line.strip_prefix("maxFps:") {
                saw_max_fps = true;
                let parsed = raw_fps.trim().parse::<i32>().unwrap_or(120);
                if parsed <= 240 {
                    updated_lines.push("maxFps:260".to_owned());
                    changed = true;
                } else {
                    updated_lines.push(line.to_owned());
                }
            } else if self.borderless_fullscreen && line.starts_with("fullscreen:") {
                saw_fullscreen = true;
                if line.trim() != "fullscreen:false" {
                    updated_lines.push("fullscreen:false".to_owned());
                    changed = true;
                } else {
                    updated_lines.push(line.to_owned());
                }
            } else {
                updated_lines.push(line.to_owned());
            }
        }

        if !saw_vbo {
            updated_lines.push("useVbo:true".to_owned());
            changed = true;
        }
        if !saw_vsync {
            updated_lines.push("enableVsync:false".to_owned());
            changed = true;
        }
        if !saw_max_fps {
            updated_lines.push("maxFps:260".to_owned());
            changed = true;
        }
        if self.borderless_fullscreen && !saw_fullscreen {
            updated_lines.push("fullscreen:false".to_owned());
            changed = true;
        }

        if changed {
            let content = updated_lines.join("\n") + "\n";
            let _ = write_file_atomic(&options_path, &content, false);
        }
    }
}

pub fn empty_modules_json() -> serde_json::Value {
    serde_json::json!({
        "client": "MashClient",
        "version": "1.0.0",
        "modules": {}
    })
}

pub fn load_modules_json(game_dir: &str) -> serde_json::Value {
    let path = Path::new(game_dir).join("config").join("mashclient_modules.json");
    let mut root = std::fs::read_to_string(&path)
        .ok()
        .and_then(|s| serde_json::from_str::<serde_json::Value>(&s).ok())
        .filter(|v| v.is_object())
        .unwrap_or_else(empty_modules_json);

    if let Some(obj) = root.as_object_mut() {
        obj.insert("client".to_owned(), serde_json::Value::String("MashClient".to_owned()));
        obj.insert("version".to_owned(), serde_json::Value::String("1.0.0".to_owned()));
        if !obj.get("modules").is_some_and(serde_json::Value::is_object) {
            obj.insert("modules".to_owned(), serde_json::json!({}));
        }
    }
    root
}

pub fn save_modules_json(game_dir: &str, data: &serde_json::Value) -> Result<(), String> {
    let config_dir = Path::new(game_dir).join("config");
    std::fs::create_dir_all(&config_dir).map_err(|e| format!("Création dossier config: {e}"))?;
    let mut normalized = if data.is_object() {
        data.clone()
    } else {
        empty_modules_json()
    };
    if let Some(obj) = normalized.as_object_mut() {
        obj.insert("client".to_owned(), serde_json::Value::String("MashClient".to_owned()));
        obj.insert("version".to_owned(), serde_json::Value::String("1.0.0".to_owned()));
        if !obj.get("modules").is_some_and(serde_json::Value::is_object) {
            obj.insert("modules".to_owned(), serde_json::json!({}));
        }
    }
    let json = serde_json::to_string_pretty(&normalized)
        .map_err(|e| format!("Sérialisation mashclient_modules.json: {e}"))?;
    write_file_atomic(&config_dir.join("mashclient_modules.json"), &json, false)
        .map_err(|e| format!("Écriture mashclient_modules.json: {e}"))
}

fn ensure_mod_obj<'a>(
    mods_map: &'a mut serde_json::Map<String, serde_json::Value>,
    mod_id: &str,
) -> &'a mut serde_json::Map<String, serde_json::Value> {
    let entry = mods_map
        .entry(mod_id.to_owned())
        .or_insert_with(|| serde_json::Value::Object(serde_json::Map::new()));
    if !entry.is_object() {
        *entry = serde_json::Value::Object(serde_json::Map::new());
    }
    match entry {
        serde_json::Value::Object(map) => map,
        _ => unreachable!(),
    }
}

fn set_mod_enabled_in_map(
    mods_map: &mut serde_json::Map<String, serde_json::Value>,
    mod_id: &str,
    enabled: bool,
) {
    let m = ensure_mod_obj(mods_map, mod_id);
    m.insert("enabled".to_owned(), serde_json::Value::Bool(enabled));
}

fn set_mod_setting_in_map(
    mods_map: &mut serde_json::Map<String, serde_json::Value>,
    mod_id: &str,
    setting_key: &str,
    val: serde_json::Value,
) {
    let m = ensure_mod_obj(mods_map, mod_id);
    if !m.get("settings").is_some_and(serde_json::Value::is_object) {
        m.insert("settings".to_owned(), serde_json::json!({}));
    }
    if let Some(s_obj) = m.get_mut("settings").and_then(serde_json::Value::as_object_mut) {
        s_obj.insert(setting_key.to_owned(), val);
    }
}

/// Synchronise les réglages `PureClientSettings` (`purefps.properties`) vers l'arbre JSON des modules (`mashclient_modules.json`).
pub fn sync_pure_settings_to_modules_json(
    settings: &PureClientSettings,
    root: &mut serde_json::Value,
) {
    if !root.is_object() {
        *root = empty_modules_json();
    }
    let Some(root_obj) = root.as_object_mut() else {
        return;
    };
    root_obj.insert("client".to_owned(), serde_json::Value::String("MashClient".to_owned()));
    root_obj.insert("version".to_owned(), serde_json::Value::String("1.0.0".to_owned()));
    if !root_obj.get("modules").is_some_and(serde_json::Value::is_object) {
        root_obj.insert("modules".to_owned(), serde_json::json!({}));
    }
    let Some(mods) = root_obj.get_mut("modules").and_then(serde_json::Value::as_object_mut) else {
        return;
    };

    set_mod_enabled_in_map(mods, "eng_region_multidraw", settings.region_multi_draw);
    set_mod_enabled_in_map(mods, "eng_island_core_cull", settings.island_core_culling);
    set_mod_enabled_in_map(mods, "eng_smart_chunk_updates", settings.smart_chunk_updates);
    set_mod_enabled_in_map(mods, "eng_menu_world_unload", settings.menu_world_unload);
    set_mod_enabled_in_map(mods, "eng_lazy_terrain_bfs", settings.lazy_terrain_setup);
    set_mod_enabled_in_map(mods, "eng_frustum_pvertex", settings.fast_frustum_pvertex);
    set_mod_enabled_in_map(mods, "eng_fbo_blit_gl30", settings.fast_fbo_blit);
    set_mod_enabled_in_map(mods, "eng_no_gl_error", settings.disable_gl_error_checks);
    set_mod_enabled_in_map(mods, "eng_smart_animations", settings.smart_animations);
    set_mod_enabled_in_map(mods, "eng_entity_culling", settings.entity_occlusion_culling);
    set_mod_enabled_in_map(mods, "eng_item_frame_opt", settings.fast_item_frames);
    set_mod_enabled_in_map(mods, "eng_player_opt", settings.fast_player_rendering);
    set_mod_enabled_in_map(mods, "eng_baked_items", settings.fast_baked_item_models);
    set_mod_enabled_in_map(mods, "eng_fast_scoreboard_gpu", settings.fast_scoreboard);
    set_mod_enabled_in_map(mods, "eng_armor_stand_opt", settings.fast_armor_stands);
    set_mod_enabled_in_map(mods, "eng_chunk_threads", settings.multi_threaded_chunk_build);
    set_mod_enabled_in_map(mods, "eng_skin_pacing", settings.async_skin_upload_pacing);
    set_mod_enabled_in_map(mods, "eng_distant_glint", settings.limit_distant_glint);
    set_mod_enabled_in_map(mods, "eng_void_fog_skip", settings.skip_void_fog_loop);
    set_mod_enabled_in_map(mods, "eng_unfocused_saver", settings.unfocused_fps_limiter);

    set_mod_enabled_in_map(mods, "pvp_toggle_sprint", settings.toggle_sprint);
    set_mod_enabled_in_map(mods, "pvp_zoom", settings.zoom_enabled);
    set_mod_enabled_in_map(mods, "pvp_low_fire", settings.low_fire);
    set_mod_enabled_in_map(mods, "pvp_no_hurtcam", settings.no_hurt_cam);
    set_mod_enabled_in_map(mods, "vis_fullbright", settings.fullbright);
    set_mod_enabled_in_map(mods, "vis_tnt_timer", settings.tnt_timer);
    set_mod_enabled_in_map(mods, "vis_gui_font_hd", settings.smooth_client_font);
    set_mod_enabled_in_map(mods, "wld_borderless", settings.borderless_fullscreen);
    set_mod_enabled_in_map(mods, "wld_custom_main_menu", settings.custom_main_menu);
    set_mod_enabled_in_map(mods, "hud_fps", settings.hud_fps_cps);
    set_mod_enabled_in_map(mods, "hud_ping", settings.hud_ping);
    set_mod_enabled_in_map(mods, "hud_keystrokes", settings.hud_keystrokes);
    set_mod_enabled_in_map(mods, "hud_armor", settings.hud_armor);

    set_mod_setting_in_map(
        mods,
        "eng_entity_culling",
        "max_dist",
        serde_json::json!(settings.max_entity_render_distance),
    );
    set_mod_setting_in_map(
        mods,
        "eng_entity_culling",
        "occlusion",
        serde_json::json!(settings.entity_occlusion_culling),
    );
    set_mod_setting_in_map(
        mods,
        "eng_item_frame_opt",
        "max_dist",
        serde_json::json!(settings.max_item_frame_distance),
    );
    set_mod_setting_in_map(
        mods,
        "eng_tile_culling",
        "max_dist",
        serde_json::json!(settings.max_tile_entity_render_distance),
    );
    set_mod_setting_in_map(
        mods,
        "eng_particle_engine",
        "max_particles",
        serde_json::json!(settings.max_particles_per_layer),
    );
    set_mod_setting_in_map(
        mods,
        "eng_unfocused_saver",
        "fps_cap",
        serde_json::json!(settings.unfocused_fps_limit),
    );
    set_mod_setting_in_map(
        mods,
        "wld_borderless",
        "dwm_safe_plus1",
        serde_json::json!(settings.borderless_dwm_safe),
    );
    set_mod_setting_in_map(
        mods,
        "wld_custom_main_menu",
        "black_hole_sound",
        serde_json::json!(settings.black_hole_menu_sound),
    );
    set_mod_setting_in_map(
        mods,
        "pvp_zoom",
        "cinematic_cam",
        serde_json::json!(settings.zoom_smooth_camera),
    );
}

/// Répercute la modification d'un module (`mashclient_modules.json`) vers `PureClientSettings` (`purefps.properties`).
pub fn apply_module_entry_to_pure_settings(
    mod_id: &str,
    entry: &serde_json::Value,
    settings: &mut PureClientSettings,
) {
    let mut engine_edited = false;
    if let Some(en) = entry.get("enabled").and_then(serde_json::Value::as_bool) {
        match mod_id {
            "hud_fps" => settings.hud_fps_cps = en,
            "hud_ping" => settings.hud_ping = en,
            "hud_keystrokes" => settings.hud_keystrokes = en,
            "hud_armor" => settings.hud_armor = en,
            "pvp_toggle_sprint" => settings.toggle_sprint = en,
            "pvp_zoom" => settings.zoom_enabled = en,
            "pvp_low_fire" => settings.low_fire = en,
            "pvp_no_hurtcam" => settings.no_hurt_cam = en,
            "vis_fullbright" => settings.fullbright = en,
            "vis_tnt_timer" => settings.tnt_timer = en,
            "vis_gui_font_hd" => settings.smooth_client_font = en,
            "wld_borderless" => settings.borderless_fullscreen = en,
            "wld_custom_main_menu" => settings.custom_main_menu = en,
            "eng_region_multidraw" => {
                settings.region_multi_draw = en;
                settings.hardware_region_vao = en;
                engine_edited = true;
            }
            "eng_island_core_cull" => {
                settings.island_core_culling = en;
                engine_edited = true;
            }
            "eng_smart_chunk_updates" => {
                settings.smart_chunk_updates = en;
                engine_edited = true;
            }
            "eng_menu_world_unload" => {
                settings.menu_world_unload = en;
                engine_edited = true;
            }
            "eng_lazy_terrain_bfs" => {
                settings.lazy_terrain_setup = en;
                engine_edited = true;
            }
            "eng_frustum_pvertex" => {
                settings.fast_frustum_pvertex = en;
                engine_edited = true;
            }
            "eng_fbo_blit_gl30" => {
                settings.fast_fbo_blit = en;
                engine_edited = true;
            }
            "eng_no_gl_error" => {
                settings.disable_gl_error_checks = en;
                engine_edited = true;
            }
            "eng_smart_animations" => {
                settings.smart_animations = en;
                engine_edited = true;
            }
            "eng_entity_culling" => {
                settings.entity_occlusion_culling = en;
                engine_edited = true;
            }
            "eng_item_frame_opt" => {
                settings.fast_item_frames = en;
                engine_edited = true;
            }
            "eng_player_opt" => {
                settings.fast_player_rendering = en;
                engine_edited = true;
            }
            "eng_baked_items" => {
                settings.fast_baked_item_models = en;
                settings.fast_item_render = en;
                engine_edited = true;
            }
            "eng_fast_scoreboard_gpu" => {
                settings.fast_scoreboard = en;
                engine_edited = true;
            }
            "eng_armor_stand_opt" => {
                settings.fast_armor_stands = en;
                engine_edited = true;
            }
            "eng_chunk_threads" => {
                settings.multi_threaded_chunk_build = en;
                engine_edited = true;
            }
            "eng_skin_pacing" => {
                settings.async_skin_upload_pacing = en;
                engine_edited = true;
            }
            "eng_distant_glint" => {
                settings.limit_distant_glint = en;
                engine_edited = true;
            }
            "eng_void_fog_skip" => {
                settings.skip_void_fog_loop = en;
                engine_edited = true;
            }
            "eng_unfocused_saver" => {
                settings.unfocused_fps_limiter = en;
                engine_edited = true;
            }
            _ => {}
        }
    }

    if let Some(cfg) = entry.get("settings").and_then(serde_json::Value::as_object) {
        let num_i32 = |k: &str| -> Option<i32> {
            cfg.get(k)
                .and_then(serde_json::Value::as_f64)
                .map(|v| v.round() as i32)
        };
        match mod_id {
            "eng_entity_culling" => {
                if let Some(d) = num_i32("max_dist") {
                    settings.max_entity_render_distance = d.clamp(16, 160);
                    engine_edited = true;
                }
                if let Some(occ) = cfg.get("occlusion").and_then(serde_json::Value::as_bool) {
                    settings.entity_occlusion_culling = occ;
                    engine_edited = true;
                }
            }
            "eng_item_frame_opt" => {
                if let Some(d) = num_i32("max_dist") {
                    settings.max_item_frame_distance = d.clamp(16, 160);
                    engine_edited = true;
                }
            }
            "eng_tile_culling" => {
                if let Some(d) = num_i32("max_dist") {
                    settings.max_tile_entity_render_distance = d.clamp(16, 160);
                    engine_edited = true;
                }
            }
            "eng_particle_engine" => {
                if let Some(p) = num_i32("max_particles") {
                    settings.max_particles_per_layer = p.clamp(100, 4000);
                    engine_edited = true;
                }
            }
            "eng_unfocused_saver" => {
                if let Some(fps) = num_i32("fps_cap") {
                    settings.unfocused_fps_limit = fps.clamp(5, 60);
                    engine_edited = true;
                }
            }
            "wld_borderless" => {
                if let Some(dwm_safe) = cfg
                    .get("dwm_safe_plus1")
                    .and_then(serde_json::Value::as_bool)
                {
                    settings.borderless_dwm_safe = dwm_safe;
                }
            }
            "wld_custom_main_menu" => {
                if let Some(bh) = cfg.get("black_hole_sound").and_then(serde_json::Value::as_bool) {
                    settings.black_hole_menu_sound = bh;
                }
            }
            "pvp_zoom" => {
                if let Some(cam) = cfg.get("cinematic_cam").and_then(serde_json::Value::as_bool) {
                    settings.zoom_smooth_camera = cam;
                }
            }
            _ => {}
        }
    }

    if engine_edited {
        settings.active_profile = PureProfile::Custom;
    }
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
            if legacy_dir.is_dir() {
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
                    let src_is_regular = std::fs::symlink_metadata(&src)
                        .map(|m| m.file_type().is_file())
                        .unwrap_or(false);
                    if src_is_regular && !dst.exists() {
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
        }
    });
    purefps_dir
}

const MAX_MIGRATION_COPY_DEPTH: usize = 16;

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
    let _ = std::fs::create_dir_all(dst_game_dir.join("config"));
    let _ = std::fs::create_dir_all(dst_game_dir.join("mods"));
    let _ = std::fs::create_dir_all(dst_game_dir.join("resourcepacks"));

    for rel in [
        "config/purefps.properties",
        "config/mashclient_modules.json",
        "options.txt",
        "servers.dat",
    ] {
        let s = src_game_dir.join(rel);
        let d = dst_game_dir.join(rel);
        let src_is_regular = std::fs::symlink_metadata(&s)
            .map(|m| m.file_type().is_file())
            .unwrap_or(false);
        if src_is_regular && !d.exists() {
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
                let Ok(ft) = entry.file_type() else {
                    continue;
                };
                if !ft.is_file() {
                    continue;
                }
                let p = entry.path();
                let dst_p = dst_mods.join(entry.file_name());
                if !dst_p.exists() {
                    let _ = std::fs::copy(&p, &dst_p);
                }
            }
        }
    }
}

pub fn load_launcher_prefs() -> LauncherPrefs {
    let path = app_storage_dir().join("launcher.json");
    let mut prefs = std::fs::read_to_string(path)
        .ok()
        .and_then(|s| serde_json::from_str::<LauncherPrefs>(&s).ok())
        .unwrap_or_default();
    prefs.ram_mb = prefs.ram_mb.clamp(2048, 65536);
    prefs.language = normalize_language(&prefs.language);
    if crate::updater::sanitize_repo(&prefs.github_repo).is_err() {
        prefs.github_repo = default_github_repo();
    }

    if prefs.quick_join_hypixel && prefs.selected_server.is_none() {
        prefs.selected_server = builtin_quick_servers().into_iter().next();
        prefs.quick_join_hypixel = false;
    }

    let appdata = resolve_user_appdata();
    let local_appdata = resolve_user_local_appdata();

    let (std_game, std_libs, std_assets) = detect_minecraft_189_dirs(&appdata, &local_appdata);
    let low_game = prefs.game_dir.to_ascii_lowercase();
    let needs_purefps_migration = prefs.game_dir.trim().is_empty()
        || !low_game.contains(".purefps");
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
    let _ = std::fs::create_dir_all(game_path.join("config"));
    let _ = std::fs::create_dir_all(game_path.join("mods"));
    let _ = std::fs::create_dir_all(game_path.join("resourcepacks"));

    // Seed options.txt, servers.dat, and resourcepacks from %APPDATA%\.minecraft if not yet present in .PureFPS
    // (never copy vanilla .minecraft/mods to avoid pulling incompatible modern Minecraft mods into 1.8.9)
    let vanilla_mc = Path::new(&appdata).join(".minecraft");
    if vanilla_mc.is_dir() && vanilla_mc != game_path {
        migrate_legacy_game_dir_contents(&vanilla_mc, game_path, false);
    }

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

pub fn save_launcher_prefs(prefs: &LauncherPrefs) -> Result<(), String> {
    let dir = app_storage_dir();
    std::fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
    let json = serde_json::to_string_pretty(prefs).map_err(|e| e.to_string())?;
    write_file_atomic(&dir.join("launcher.json"), &json, false)
}

// ---------------------------------------------------------------------------
// Chiffrement au repos des jetons OAuth2 (Windows DPAPI / permissions 0600 Unix)
// ---------------------------------------------------------------------------

#[cfg(windows)]
mod token_crypto {
    use core::ffi::c_void;
    use std::fmt::Write as _;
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

    fn hex_encode(bytes: &[u8]) -> String {
        let mut out = String::with_capacity(bytes.len() * 2);
        for &b in bytes {
            let _ = write!(&mut out, "{b:02x}");
        }
        out
    }

    fn hex_decode(s: &str) -> Option<Vec<u8>> {
        let bytes = s.as_bytes();
        if bytes.len() % 2 != 0 {
            return None;
        }
        let mut out = Vec::with_capacity(bytes.len() / 2);
        for chunk in bytes.chunks_exact(2) {
            let hi = (chunk[0] as char).to_digit(16)?;
            let lo = (chunk[1] as char).to_digit(16)?;
            out.push(((hi << 4) | lo) as u8);
        }
        Some(out)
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
        let cipher = unsafe {
            let slice = core::slice::from_raw_parts(out_blob.pbData, out_blob.cbData as usize);
            let vec = slice.to_vec();
            let _ = LocalFree(out_blob.pbData as *mut c_void);
            vec
        };
        Ok(format!("{DPAPI_PREFIX}{}", hex_encode(&cipher)))
    }

    pub fn unprotect(stored: &str) -> Option<String> {
        let Some(hex_body) = stored.strip_prefix(DPAPI_PREFIX) else {
            return Some(stored.to_owned());
        };
        let mut cipher = hex_decode(hex_body)?;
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
        let plain = unsafe {
            let slice = core::slice::from_raw_parts_mut(out_blob.pbData, out_blob.cbData as usize);
            let res = String::from_utf8(slice.to_vec()).ok();
            zeroize_slice(slice);
            let _ = LocalFree(out_blob.pbData as *mut c_void);
            res
        };
        plain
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
    use std::io::Write;
    let _ = restricted;
    let parent = path.parent().filter(|p| !p.as_os_str().is_empty()).unwrap_or_else(|| Path::new("."));
    let base_name = path
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("file");
    let pid = std::process::id();
    let mut last_err = String::new();
    let mut created_tmp: Option<(PathBuf, std::fs::File)> = None;

    for _ in 0..16 {
        let seq = ATOMIC_TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
        let tmp = parent.join(format!(".{base_name}.{pid}.{seq}.tmp"));
        let mut opts = std::fs::OpenOptions::new();
        opts.write(true).create_new(true);
        #[cfg(unix)]
        if restricted {
            use std::os::unix::fs::OpenOptionsExt;
            opts.mode(0o600);
        }
        match opts.open(&tmp) {
            Ok(f) => {
                created_tmp = Some((tmp, f));
                break;
            }
            Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(e) => {
                last_err = e.to_string();
                break;
            }
        }
    }

    let (tmp, mut f) = created_tmp.ok_or_else(|| {
        if last_err.is_empty() {
            "Impossible de créer un fichier temporaire unique.".to_owned()
        } else {
            last_err
        }
    })?;

    #[cfg(unix)]
    if restricted {
        use std::os::unix::fs::PermissionsExt;
        if let Err(e) = f.set_permissions(std::fs::Permissions::from_mode(0o600)) {
            drop(f);
            let _ = std::fs::remove_file(&tmp);
            return Err(e.to_string());
        }
    }

    if let Err(e) = f.write_all(content.as_bytes()).and_then(|_| f.sync_all()) {
        drop(f);
        let _ = std::fs::remove_file(&tmp);
        return Err(e.to_string());
    }
    drop(f);

    #[cfg(not(windows))]
    let rename_res = std::fs::rename(&tmp, path);
    #[cfg(windows)]
    let rename_res = {
        let mut res = std::fs::rename(&tmp, path);
        if res.is_err() {
            for delay_ms in [15u64, 40, 80] {
                std::thread::sleep(std::time::Duration::from_millis(delay_ms));
                res = std::fs::rename(&tmp, path);
                if res.is_ok() {
                    break;
                }
            }
        }
        res
    };
    rename_res.map_err(|e| {
        let _ = std::fs::remove_file(&tmp);
        e.to_string()
    })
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
    let mut store: AccountStore = std::fs::read_to_string(dir.join("accounts.json"))
        .ok()
        .and_then(|s| serde_json::from_str::<AccountStore>(&s).ok())
        .unwrap_or_default();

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
        if !token_crypto::is_protected(&acc.access_token)
            || !token_crypto::is_protected(&acc.refresh_token)
        {
            needs_resave = true;
        }
        match token_crypto::unprotect(&acc.access_token) {
            Some(plain) => acc.access_token = plain,
            None => {
                had_unprotect_failure = true;
                acc.access_token.clear();
            }
        }
        match token_crypto::unprotect(&acc.refresh_token) {
            Some(plain) => acc.refresh_token = plain,
            None => {
                had_unprotect_failure = true;
                acc.refresh_token.clear();
            }
        }
    }

    if !store.accounts.is_empty() {
        let valid_active = store.active_uuid.as_ref().is_some_and(|act| {
            store
                .accounts
                .iter()
                .any(|a| uuids_equal(&a.uuid, act))
        });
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
    let _guard = ACCOUNT_STORE_LOCK
        .lock()
        .unwrap_or_else(|e| e.into_inner());
    load_account_store_in_dir_unlocked(dir)
}

#[allow(dead_code)]
pub fn save_account_store_in_dir(dir: &Path, store: &AccountStore) -> Result<(), String> {
    let _guard = ACCOUNT_STORE_LOCK
        .lock()
        .unwrap_or_else(|e| e.into_inner());
    save_account_store_in_dir_unlocked(dir, store)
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
        })
        .collect()
}

pub fn load_microsoft_account() -> Option<MicrosoftAccount> {
    let store = load_account_store();
    if let Some(ref act) = store.active_uuid {
        if let Some(found) = store
            .accounts
            .iter()
            .find(|a| uuids_equal(&a.uuid, act))
        {
            return Some(found.clone());
        }
    }
    store.accounts.into_iter().next()
}

pub fn upsert_microsoft_account_in_dir(dir: &Path, acc: &MicrosoftAccount) -> Result<(), String> {
    let _guard = ACCOUNT_STORE_LOCK
        .lock()
        .unwrap_or_else(|e| e.into_inner());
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

pub fn save_microsoft_account(acc: &MicrosoftAccount) -> Result<(), String> {
    upsert_microsoft_account_in_dir(&app_storage_dir(), acc)
}

pub fn switch_microsoft_account_in_dir(dir: &Path, uuid: &str) -> Result<MicrosoftAccount, String> {
    let _guard = ACCOUNT_STORE_LOCK
        .lock()
        .unwrap_or_else(|e| e.into_inner());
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
    let _guard = ACCOUNT_STORE_LOCK
        .lock()
        .unwrap_or_else(|e| e.into_inner());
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
    let next_active = store
        .active_uuid
        .as_ref()
        .and_then(|act| store.accounts.iter().find(|a| uuids_equal(&a.uuid, act)))
        .cloned();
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
    let mut out = String::new();
    for ch in name.trim().chars() {
        if ch.is_ascii_alphanumeric() {
            out.push(ch.to_ascii_lowercase());
        } else if (ch == ' ' || ch == '-' || ch == '_') && !out.ends_with('_') && !out.is_empty() {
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
    std::fs::read_to_string(dir.join("custom_profiles.json"))
        .ok()
        .and_then(|s| serde_json::from_str::<Vec<CustomProfile>>(&s).ok())
        .unwrap_or_default()
}

fn save_custom_profiles_in_dir_unlocked(dir: &Path, list: &[CustomProfile]) -> Result<(), String> {
    std::fs::create_dir_all(dir).map_err(|e| e.to_string())?;
    let json = serde_json::to_string_pretty(list).map_err(|e| e.to_string())?;
    write_file_atomic(&dir.join("custom_profiles.json"), &json, false)
}

pub fn load_custom_profiles_in_dir(dir: &Path) -> Vec<CustomProfile> {
    let _guard = CUSTOM_PROFILES_LOCK
        .lock()
        .unwrap_or_else(|e| e.into_inner());
    load_custom_profiles_in_dir_unlocked(dir)
}

#[allow(dead_code)]
pub fn save_custom_profiles_in_dir(dir: &Path, list: &[CustomProfile]) -> Result<(), String> {
    let _guard = CUSTOM_PROFILES_LOCK
        .lock()
        .unwrap_or_else(|e| e.into_inner());
    save_custom_profiles_in_dir_unlocked(dir, list)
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
    let clean_name = name.trim();
    if clean_name.is_empty() {
        return Err("Veuillez saisir un nom de profil.".to_owned());
    }
    let _guard = CUSTOM_PROFILES_LOCK
        .lock()
        .unwrap_or_else(|e| e.into_inner());
    let mut list = load_custom_profiles_in_dir_unlocked(dir);
    let mut saved_settings = settings.clone();
    saved_settings.sanitize_bounds();
    saved_settings.active_profile = PureProfile::Custom;

    let normalized_mods = if modules.is_object() {
        modules.clone()
    } else {
        empty_modules_json()
    };

    if let Some(existing) = list
        .iter_mut()
        .find(|p| p.name.eq_ignore_ascii_case(clean_name))
    {
        existing.name = clean_name.to_owned();
        existing.settings = saved_settings;
        existing.modules = normalized_mods;
        let updated = existing.clone();
        save_custom_profiles_in_dir_unlocked(dir, &list)?;
        return Ok(updated);
    }

    let base_id = slugify_profile_id(clean_name);
    let mut candidate_id = base_id.clone();
    let mut suffix = 2u32;
    while list.iter().any(|p| p.id == candidate_id) {
        candidate_id = format!("{base_id}_{suffix}");
        suffix = suffix.saturating_add(1);
    }

    let created = CustomProfile {
        id: candidate_id,
        name: clean_name.to_owned(),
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
    let _guard = CUSTOM_PROFILES_LOCK
        .lock()
        .unwrap_or_else(|e| e.into_inner());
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
    let bundle = ExportedProfileBundle {
        client: "MashClient".to_owned(),
        version: "1.0.0".to_owned(),
        name: if name.trim().is_empty() {
            "Profil MashClient".to_owned()
        } else {
            name.trim().to_owned()
        },
        settings: settings.clone(),
        modules: if modules.is_object() {
            modules.clone()
        } else {
            empty_modules_json()
        },
    };
    let json = serde_json::to_string_pretty(&bundle)
        .map_err(|e| format!("Sérialisation du profil impossible: {e}"))?;
    if let Some(parent) = path.parent().filter(|p| !p.as_os_str().is_empty()) {
        let _ = std::fs::create_dir_all(parent);
    }
    write_file_atomic(path, &json, false)
        .map_err(|e| format!("Écriture du profil impossible: {e}"))
}

const MAX_IMPORT_PROFILE_BYTES: u64 = 1024 * 1024;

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
    let mut buf = Vec::new();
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
    let fallback_name = path
        .file_stem()
        .map(|s| s.to_string_lossy().to_string())
        .unwrap_or_else(|| "Profil importé".to_owned());
    let name = if bundle.name.trim().is_empty() {
        fallback_name
    } else {
        bundle.name
    };
    save_custom_profile_entry_in_dir(storage_dir, &name, &bundle.settings, &bundle.modules)
}

pub fn import_profile_bundle_from_path(path: &Path) -> Result<CustomProfile, String> {
    import_profile_bundle_from_path_in_dir(&app_storage_dir(), path)
}

/// Résout le Client ID Microsoft OAuth2 (Device Code Flow) sans clé en dur dans le dépôt public :
/// 1. Fichier local optionnel `%APPDATA%\MashClient\ms_client_id.txt`
/// 2. Variable d'environnement `MASHCLIENT_MS_CLIENT_ID`
/// 3. Secret injecté à la compilation (`MASHCLIENT_MS_CLIENT_ID` via GitHub Actions ou `launcher/.ms_client_id` ignoré par Git)
pub fn effective_ms_client_id() -> Option<String> {
    if let Ok(custom) = std::fs::read_to_string(app_storage_dir().join("ms_client_id.txt")) {
        let t = custom.trim();
        if !t.is_empty() {
            return Some(t.to_owned());
        }
    }
    if let Ok(env_id) = std::env::var("MASHCLIENT_MS_CLIENT_ID") {
        let t = env_id.trim();
        if !t.is_empty() {
            return Some(t.to_owned());
        }
    }
    if let Some(embedded) = option_env!("MASHCLIENT_EMBEDDED_MS_CLIENT_ID") {
        let t = embedded.trim();
        if !t.is_empty() {
            return Some(t.to_owned());
        }
    }
    None
}

/// Écrit ou nettoie le fichier pont `config/.purefps_quick_server` consommé par `GuiPureMainMenu`.
pub fn write_or_clear_quick_server_file(game_dir: &str, server: Option<&QuickServerEntry>) {
    let cfg_dir = Path::new(game_dir).join("config");
    let _ = std::fs::create_dir_all(&cfg_dir);
    let qs_path = cfg_dir.join(".purefps_quick_server");
    if let Some((addr, name)) = server.and_then(|s| {
        sanitize_server_address(&s.address)
            .map(|clean_addr| (clean_addr.clone(), sanitize_server_name(&s.name, &clean_addr)))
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

    let handoff_file = cfg_dir.join(".purefps_handoff");
    let _ = write_file_atomic(&handoff_file, "SINGULARITY_HANDOFF\n", false);

    let splash_path = cfg_dir.join("splash.properties");
    let splash_black = "\
# MashClient 4.5.1 — NVIDIA Threaded GL (No SharedDrawable)\n\
enabled=false\n\
background=0x000000\n\
font=0x000000\n\
barBackground=0x000000\n\
barBorder=0x000000\n\
bar=0x000000\n\
rotate=false\n";
    let _ = write_file_atomic(&splash_path, splash_black, false);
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

        let patched_opts = std::fs::read_to_string(&opts_path).unwrap();
        assert!(patched_opts.contains("useVbo:true"));
        assert!(patched_opts.contains("enableVsync:false"));
        assert!(patched_opts.contains("maxFps:260"));
        assert!(patched_opts.contains("fullscreen:false"));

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
        let qs = std::fs::read_to_string(tmp.join("config").join(".purefps_quick_server")).unwrap();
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
        assert_eq!(reloaded_mods["version"], "1.0.0");
        assert_eq!(reloaded_mods["modules"]["eng_item_frame_opt"]["enabled"], false);
        assert_eq!(reloaded_mods["modules"]["eng_item_frame_opt"]["settings"]["max_dist"], 72);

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
        export_profile_bundle_to_path(&exported_file, "Tournoi PvP", &saved.settings, &saved.modules).unwrap();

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
        assert!(cfg.set_field("max_particles_per_layer", &serde_json::json!(4_294_967_296i64)));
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
        assert!(switch_microsoft_account_in_dir(&tmp, "550e8400-e29b-41d4-a716-446655440000").is_ok());
        assert!(remove_microsoft_account_in_dir(&tmp, "550e8400-e29b-41d4-a716-446655440000")
            .unwrap()
            .is_none());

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
}


