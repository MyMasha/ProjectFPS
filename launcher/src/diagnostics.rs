//! Système complet de progression de lancement, chronologie de diagnostic et surveillance
//! anti-blocage ("Not Responding") pour MashClient (Launcher + Minecraft 1.8.9 JVM).
//!
//! Fonctionnalités :
//! - Progression structurée en 7 étapes (0 % -> 100 %) transmise à la barre de chargement UI
//! - Journal chronologique horodaté de chaque opération (téléchargements, natives, JVM, Forge, LWJGL, audio, GPU)
//! - Capture de localisation exacte en cas de crash ou de gel "Not Responding" :
//!   1. Lecture du dump `config/.purefps_hang_dump.txt` produit en direct par `ClientHangWatchdog.java`
//!   2. Repli `jstack.exe` / `jcmd.exe` (avec délai strict de 3,5 s) si un JDK est installé
//!   3. Analyse des logs `fml-client-latest.log` / `latest.log` + sortie stdout/stderr + mods suspects
//! - Watchdog dédié du thread UI de `MashClient.exe` : détecte tout gel > 6 s de la fenêtre Launcher,
//!   enregistre un rapport sur disque et l'affiche à la reprise ou au démarrage suivant.

use crate::config::app_storage_dir;
use crate::fs_utils::{
    epoch_secs_now, find_ascii_ignore_case, is_regular_file, read_regular_file_head_lossy,
    write_text_atomic,
};
use crate::platform::{collect_system_hardware_info, is_unc_or_control_path, SystemHardwareInfo};
use crate::AppEvent;
use serde::{Deserialize, Serialize};
use std::borrow::Cow;
use std::collections::VecDeque;
use std::fmt::Write as _;
use std::fs::File;
use std::io::{Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tao::event_loop::EventLoopProxy;

const MAX_TIMELINE_ITEMS: usize = 240;
const MAX_RECENT_STEPS: usize = 5;
const MAX_CONSOLE_RING: usize = 160;
const UI_HANG_THRESHOLD_MS: u64 = 6_000;
const MAX_HANG_DUMP_BYTES: u64 = 256 * 1024;
const MAX_PENDING_HANG_JSON_BYTES: u64 = 512 * 1024;
const MAX_DIAG_SCAN_LINES: usize = 20_000;

#[derive(Debug, Clone, Serialize)]
pub struct LaunchProgressInfo {
    pub active: bool,
    pub percent: u8,
    pub stage_index: u8,
    pub total_steps: u8,
    pub stage_title: String,
    pub detail: String,
    pub elapsed_secs: u64,
    pub is_stalled: bool,
    pub stall_reason: Option<String>,
    pub recent_steps: Vec<String>,
}

impl LaunchProgressInfo {
    pub fn inactive() -> Self {
        Self {
            active: false,
            percent: 0,
            stage_index: 0,
            total_steps: 7,
            stage_title: String::new(),
            detail: String::new(),
            elapsed_secs: 0,
            is_stalled: false,
            stall_reason: None,
            recent_steps: Vec::new(),
        }
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct DiagnosticItem {
    pub time: String,
    pub level: String,
    pub stage: String,
    pub message: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct CrashReportInfo {
    pub title: String,
    pub summary: String,
    pub details: String,
    pub exit_code: Option<i32>,
    pub report_path: Option<String>,
    pub suspected_mod_file: Option<String>,
    #[serde(default)]
    pub is_not_responding: bool,
    #[serde(default)]
    pub crash_location: Option<String>,
    #[serde(default)]
    pub environment_lines: Vec<String>,
    #[serde(default)]
    pub diagnostic_steps: Vec<DiagnosticItem>,
    #[serde(default)]
    pub thread_stack_lines: Vec<String>,
    #[serde(default)]
    pub can_force_kill: bool,
}

#[derive(Debug, Default)]
pub struct ParsedHangDump {
    pub phase: Option<String>,
    pub frozen_secs: Option<String>,
    pub thread_state: Option<String>,
    pub pinpoint_location: Option<String>,
    pub memory_info: Option<String>,
    pub stack_lines: Vec<String>,
}

struct TimelineInner {
    started_at: Instant,
    last_activity_at: Instant,
    last_progress_emit: Instant,
    stage_index: u8,
    percent: u8,
    stage_title: String,
    detail: String,
    last_forge_phase: Option<String>,
    last_log_line: Option<String>,
    entries: VecDeque<DiagnosticItem>,
    recent_steps: VecDeque<String>,
    console_ring: VecDeque<String>,
}

pub struct DiagnosticTimeline {
    game_dir: PathBuf,
    java_path: PathBuf,
    ram_mb: u32,
    is_vulkan: bool,
    hw: SystemHardwareInfo,
    inner: Mutex<TimelineInner>,
    cancel: Arc<AtomicBool>,
}

/// Message interne renvoyé quand le joueur annule le lancement : ce n'est pas une erreur à afficher.
pub const LAUNCH_CANCELLED: &str = "__launch_cancelled__";

fn push_bounded<T>(buf: &mut VecDeque<T>, max_len: usize, item: T) {
    if buf.len() >= max_len {
        buf.pop_front();
    }
    buf.push_back(item);
}

fn format_elapsed_tag(elapsed: Duration) -> String {
    let total_ms = elapsed.as_millis();
    let secs = total_ms / 1000;
    let tenths = (total_ms % 1000) / 100;
    let mins = secs / 60;
    let rem_secs = secs % 60;
    format!("+{mins:02}:{rem_secs:02}.{tenths}")
}

fn monotonic_elapsed_ms(origin: Instant) -> u64 {
    u64::try_from(origin.elapsed().as_millis()).unwrap_or(u64::MAX)
}

fn format_stage_fallback(stage_title: String, detail: &str, forge_phase: Option<String>) -> String {
    match forge_phase {
        Some(fp) => format!("{stage_title} → {fp}"),
        None if !detail.is_empty() => format!("{stage_title} → {detail}"),
        None => stage_title,
    }
}

impl DiagnosticTimeline {
    pub fn new(game_dir: PathBuf, java_path: PathBuf, ram_mb: u32, is_vulkan: bool) -> Self {
        let now = Instant::now();
        let hw = collect_system_hardware_info();
        let tl = Self {
            game_dir,
            java_path,
            ram_mb,
            is_vulkan,
            hw,
            inner: Mutex::new(TimelineInner {
                started_at: now,
                last_activity_at: now,
                last_progress_emit: now.checked_sub(Duration::from_secs(1)).unwrap_or(now),
                stage_index: 1,
                percent: 2,
                stage_title: "Préparation du lancement".to_owned(),
                detail: "Initialisation de la session MashClient...".to_owned(),
                last_forge_phase: None,
                last_log_line: None,
                entries: VecDeque::with_capacity(MAX_TIMELINE_ITEMS),
                recent_steps: VecDeque::with_capacity(MAX_RECENT_STEPS),
                console_ring: VecDeque::with_capacity(MAX_CONSOLE_RING),
            }),
            cancel: Arc::new(AtomicBool::new(false)),
        };
        tl.record(
            "info",
            "SYSTEM",
            format!(
                "{} | GPU: {} | RAM: {} Mo libre / {} Mo total | DPI: {}%",
                tl.hw.os_label,
                tl.hw.gpu_name,
                tl.hw.avail_ram_mb,
                tl.hw.total_ram_mb,
                tl.hw.dpi_scale_pct
            ),
        );
        tl.record(
            "info",
            "CONFIG",
            format!(
                "Backend: {} | Allocation JVM: {} Mo | Dossier: {}",
                if is_vulkan {
                    "Vulkan Bêta (Mesa3D Zink)"
                } else {
                    "OpenGL natif"
                },
                ram_mb,
                tl.game_dir.display()
            ),
        );
        tl
    }

    pub fn record(&self, level: &str, stage: &str, message: impl Into<String>) {
        let msg = message.into();
        if let Ok(mut g) = self.inner.lock() {
            let now = Instant::now();
            g.last_activity_at = now;
            let time = format_elapsed_tag(now.saturating_duration_since(g.started_at));
            if level != "debug" {
                let short = format!("[{stage}] {msg}");
                if g.recent_steps.back().map(String::as_str) != Some(short.as_str()) {
                    push_bounded(&mut g.recent_steps, MAX_RECENT_STEPS, short);
                }
            }
            push_bounded(
                &mut g.entries,
                MAX_TIMELINE_ITEMS,
                DiagnosticItem {
                    time,
                    level: level.to_owned(),
                    stage: stage.to_owned(),
                    message: msg,
                },
            );
        }
    }

    pub fn with_cancel(mut self, cancel: Arc<AtomicBool>) -> Self {
        self.cancel = cancel;
        self
    }

    pub fn is_cancelled(&self) -> bool {
        self.cancel.load(Ordering::Acquire)
    }

    pub fn check_cancelled(&self) -> Result<(), String> {
        if self.is_cancelled() {
            return Err(LAUNCH_CANCELLED.to_owned());
        }
        Ok(())
    }

    pub fn hardware(&self) -> &SystemHardwareInfo {
        &self.hw
    }

    pub fn emit_progress(
        &self,
        proxy: &EventLoopProxy<AppEvent>,
        stage_index: u8,
        percent: u8,
        stage_title: impl Into<String>,
        detail: impl Into<String>,
        force: bool,
    ) {
        let stage_title = stage_title.into();
        let detail = detail.into();
        let payload = {
            let Ok(mut g) = self.inner.lock() else {
                return;
            };
            let now = Instant::now();
            g.last_activity_at = now;
            let stage_changed = g.stage_index != stage_index || g.stage_title != stage_title;
            let clamped_pct = percent.min(100);
            g.stage_index = stage_index;
            g.percent = clamped_pct;
            g.stage_title = stage_title.clone();
            g.detail = detail.clone();

            if !force
                && !stage_changed
                && clamped_pct < 100
                && now.saturating_duration_since(g.last_progress_emit) < Duration::from_millis(75)
            {
                return;
            }
            g.last_progress_emit = now;

            LaunchProgressInfo {
                active: true,
                percent: clamped_pct,
                stage_index,
                total_steps: 7,
                stage_title,
                detail,
                elapsed_secs: now.saturating_duration_since(g.started_at).as_secs(),
                is_stalled: false,
                stall_reason: None,
                recent_steps: g.recent_steps.iter().cloned().collect(),
            }
        };
        let _ = proxy.send_event(AppEvent::LaunchProgress(payload));
    }

    pub fn emit_stall_warning(&self, proxy: &EventLoopProxy<AppEvent>, reason: String) {
        let payload = {
            let Ok(g) = self.inner.lock() else {
                return;
            };
            LaunchProgressInfo {
                active: true,
                percent: g.percent,
                stage_index: g.stage_index,
                total_steps: 7,
                stage_title: g.stage_title.clone(),
                detail: g.detail.clone(),
                elapsed_secs: g.started_at.elapsed().as_secs(),
                is_stalled: true,
                stall_reason: Some(reason),
                recent_steps: g.recent_steps.iter().cloned().collect(),
            }
        };
        let _ = proxy.send_event(AppEvent::LaunchProgress(payload));
    }

    pub fn seconds_since_last_activity(&self) -> u64 {
        self.inner
            .lock()
            .map(|g| g.last_activity_at.elapsed().as_secs())
            .unwrap_or(0)
    }

    pub fn current_stage_summary(&self) -> (String, String, Option<String>) {
        self.inner
            .lock()
            .map(|g| {
                (
                    g.stage_title.clone(),
                    g.detail.clone(),
                    g.last_forge_phase.clone(),
                )
            })
            .unwrap_or_else(|_| ("Inconnu".to_owned(), String::new(), None))
    }

    /// Analyse une ligne de log stdout/stderr de la JVM Minecraft/Forge en temps réel,
    /// met à jour la chronologie de diagnostic et renvoie une éventuelle mise à jour `(percent, étape)`.
    pub fn observe_game_log_line(&self, line: &str) -> Option<(u8, String, String)> {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            return None;
        }

        let milestone = classify_forge_log_milestone(trimmed);
        if let Ok(mut g) = self.inner.lock() {
            g.last_activity_at = Instant::now();
            g.last_log_line = Some(trimmed.chars().take(220).collect());
            push_bounded(
                &mut g.console_ring,
                MAX_CONSOLE_RING,
                trimmed.chars().take(2048).collect(),
            );
            if let Some((_, _, ref label)) = milestone {
                g.last_forge_phase = Some(label.clone());
            }
        }

        if let Some((pct, stage, label)) = milestone {
            let level = match stage {
                "ERROR" => "error",
                "WATCHDOG" => "hang",
                _ if pct == 100 => "ok",
                _ => "info",
            };
            if pct > 0 {
                self.record(level, stage, label.clone());
                return Some((pct, stage.to_owned(), label));
            }
            self.record(level, stage, label);
        }
        None
    }

    pub fn environment_lines(&self) -> Vec<String> {
        let mods_list = crate::mods_manager::list_installed_mods(&self.game_dir.to_string_lossy());
        let active_mods: Vec<&str> = mods_list
            .iter()
            .filter(|m| m.enabled)
            .map(|m| m.file_name.as_str())
            .collect();
        let probe = crate::runtimes::probe_java8_executable(&self.java_path);

        vec![
            format!("Système : {}", self.hw.os_label),
            format!("Carte graphique : {}", self.hw.gpu_name),
            format!(
                "Mémoire RAM : {} Mo alloués JVM (système : {} Mo libres / {} Mo total)",
                self.ram_mb, self.hw.avail_ram_mb, self.hw.total_ram_mb
            ),
            format!(
                "Processeur & Affichage : {} threads logiques · Mise à l'échelle DPI {}%",
                self.hw.cpu_threads, self.hw.dpi_scale_pct
            ),
            format!(
                "Runtime Java : {} ({})",
                probe.label,
                sanitize_diagnostic_text(&self.java_path.display().to_string())
            ),
            format!(
                "Backend graphique : {}",
                if self.is_vulkan {
                    "Vulkan Bêta (Mesa3D Zink)"
                } else {
                    "OpenGL 1.8.9 natif"
                }
            ),
            format!(
                "Mods actifs ({}) : {}",
                active_mods.len(),
                if active_mods.is_empty() {
                    "aucun".to_owned()
                } else {
                    active_mods.join(", ")
                }
            ),
        ]
    }

    pub fn build_not_responding_report(
        &self,
        child_pid: Option<u32>,
        reason: &str,
        hung_secs: u64,
        can_force_kill: bool,
    ) -> CrashReportInfo {
        self.record(
            "hang",
            "WATCHDOG",
            format!("Blocage « Not Responding » confirmé ({hung_secs}s) — {reason}"),
        );

        let mut stack_lines: Vec<String> = Vec::new();
        let mut pinpoint: Option<String> = None;

        // 1. Lecture prioritaire du dump interne généré par ClientHangWatchdog.java dans la JVM
        let hang_dump_path = self.game_dir.join("config").join(".purefps_hang_dump.txt");
        if let Some(raw_dump) = read_regular_file_head_lossy(&hang_dump_path, MAX_HANG_DUMP_BYTES)
        {
            let parsed = parse_in_mod_hang_dump(&raw_dump);
            if let Some(loc) = parsed.pinpoint_location {
                let phase_suffix = parsed
                    .phase
                    .as_deref()
                    .map(|p| format!(" (phase : {p})"))
                    .unwrap_or_default();
                pinpoint = Some(format!("{loc}{phase_suffix}"));
            } else if let Some(phase) = parsed.phase {
                pinpoint = Some(format!("Phase interne Minecraft : {phase}"));
            }
            if let Some(st) = parsed.thread_state {
                self.record("hang", "JVM_THREAD", format!("État du Client thread : {st}"));
            }
            if let Some(mem) = parsed.memory_info {
                self.record("info", "JVM_MEM", mem);
            }
            stack_lines = parsed.stack_lines;
        }

        // 2. Repli jstack/jcmd si le mod n'a pas encore pu écrire de dump (ex: blocage avant preInit / pilote OpenGL)
        if stack_lines.is_empty() {
            if let Some(pid) = child_pid {
                if let Some(ext_stack) = try_capture_external_jstack(&self.java_path, pid) {
                    if pinpoint.is_none() {
                        pinpoint = extract_pinpoint_from_stack(&ext_stack);
                    }
                    stack_lines = ext_stack;
                }
            }
        }

        // 3. Repli logs FML / console + snapshot unique de la chronologie
        let fml_tail = read_fml_log_tail(&self.game_dir, 45);
        let (console_lines, mut steps, elapsed, fallback_stage) = self
            .inner
            .lock()
            .map(|g| {
                let stage = format_stage_fallback(
                    g.stage_title.clone(),
                    &g.detail,
                    g.last_forge_phase.clone(),
                );
                (
                    g.console_ring.iter().cloned().collect::<Vec<_>>(),
                    g.entries.iter().cloned().collect::<Vec<_>>(),
                    g.started_at.elapsed(),
                    stage,
                )
            })
            .unwrap_or_else(|_| (Vec::new(), Vec::new(), Duration::ZERO, "Inconnu".to_owned()));

        let loc_display = pinpoint.unwrap_or(fallback_stage);
        let env_lines = self.environment_lines();

        steps.push(DiagnosticItem {
            time: format_elapsed_tag(elapsed),
            level: "hang".to_owned(),
            stage: "DIAGNOSTIC".to_owned(),
            message: format!("Emplacement précis du blocage : {loc_display}"),
        });

        let corpus_cap = stack_lines.iter().map(|s| s.len() + 1).sum::<usize>()
            + console_lines.iter().map(|s| s.len() + 1).sum::<usize>()
            + fml_tail.len()
            + 2;
        let mut search_corpus = String::with_capacity(corpus_cap);
        for line in stack_lines.iter().chain(console_lines.iter()) {
            search_corpus.push_str(line);
            search_corpus.push('\n');
        }
        search_corpus.push_str(&fml_tail);

        let suspected_mod_file = crate::mods_manager::identify_suspected_crash_mod(
            &self.game_dir.to_string_lossy(),
            &search_corpus,
        );
        if let Some(ref smod) = suspected_mod_file {
            steps.push(DiagnosticItem {
                time: "+FINAL".to_owned(),
                level: "warn".to_owned(),
                stage: "MOD_SUSPECT".to_owned(),
                message: format!("Mod tiers détecté dans la pile d'appels : {smod}"),
            });
        }

        let full_text = format_diagnostic_report_text(
            "Minecraft / MashClient — Blocage « Not Responding »",
            reason,
            Some(&loc_display),
            &env_lines,
            &steps,
            &stack_lines,
            &console_lines,
            &fml_tail,
        );

        let report_path = save_diagnostic_report_file(
            &self.game_dir.join("crash-reports"),
            "mashclient-not-responding",
            &full_text,
        );

        let mut report = CrashReportInfo {
            title: "Blocage détecté (Not Responding)".to_owned(),
            summary: format!(
                "Le client ne répond plus depuis {hung_secs}s ({reason}). Localisation : {loc_display}"
            ),
            details: full_text,
            exit_code: None,
            report_path,
            suspected_mod_file,
            is_not_responding: true,
            crash_location: Some(loc_display),
            environment_lines: env_lines,
            diagnostic_steps: steps,
            thread_stack_lines: stack_lines,
            can_force_kill,
        };
        sanitize_crash_report(&mut report);
        report
    }

    /// Enrichit un rapport de crash classique (`CrashReportInfo`) avec la chronologie complète,
    /// l'environnement Windows 10/11 et la localisation exacte (classe/méthode/ligne).
    pub fn enrich_crash_report(&self, mut report: CrashReportInfo) -> CrashReportInfo {
        self.record("error", "CRASH", report.summary.clone());

        if report.environment_lines.is_empty() {
            report.environment_lines = self.environment_lines();
        }
        if report.thread_stack_lines.is_empty() {
            report.thread_stack_lines = extract_stack_lines_from_text(&report.details);
        }
        if report.crash_location.is_none() {
            report.crash_location = extract_crash_location_from_text(&report.details).or_else(|| {
                let (st, det, fp) = self.current_stage_summary();
                Some(format_stage_fallback(st, &det, fp))
            });
        }
        let mut steps: Vec<DiagnosticItem> = self
            .inner
            .lock()
            .map(|g| g.entries.iter().cloned().collect())
            .unwrap_or_default();
        if let Some(ref loc) = report.crash_location {
            steps.push(DiagnosticItem {
                time: "+CRASH".to_owned(),
                level: "error".to_owned(),
                stage: "LOCALISATION".to_owned(),
                message: loc.clone(),
            });
        }
        report.diagnostic_steps = steps;
        sanitize_crash_report(&mut report);
        report
    }
}

/// Détecte les jalons importants de Forge 1.8.9 / LWJGL / OpenGL / Audio / Watchdog.
pub fn classify_forge_log_milestone(line: &str) -> Option<(u8, &'static str, String)> {
    const EXACT_MILESTONES: &[(&str, u8, &str, &str)] = &[
        ("[PureClient-Ready] MENU_ACTIVE", 100, "READY", "Menu principal MashClient prêt"),
        ("[PureClient-Ready] DISPLAY_CREATED", 88, "LWJGL", "Fenêtre OpenGL/LWJGL créée — chargement des textures et mods"),
        ("Loading tweak class name", 83, "FORGE", "Chargement de FMLTweaker (Forge 1.8.9)"),
        ("Forge Mod Loader version", 84, "FORGE", "Initialisation de Forge Mod Loader 1.8.9"),
        ("Reloading ResourceManager:", 90, "ASSETS", "Chargement des packs de ressources et textures..."),
        ("Starting up SoundSystem", 92, "AUDIO", "Initialisation du moteur audio OpenAL..."),
        ("OpenAL initialized", 93, "AUDIO", "OpenAL initialisé avec succès"),
        ("Applying holder lookups", 94, "FORGE", "Initialisation des mods Forge (PreInit/Init)"),
        ("Forge Mod Loader has successfully loaded", 98, "FORGE", "Tous les mods Forge 1.8.9 sont chargés"),
    ];

    if let Some(idx) = line.find("[MashClient-Watchdog]") {
        return Some((0, "WATCHDOG", line[idx..].chars().take(200).collect()));
    }
    for &(needle, pct, stage, label) in EXACT_MILESTONES {
        if line.contains(needle) {
            return Some((pct, stage, label.to_owned()));
        }
    }
    if line.contains("Searching ") && line.contains("mods") {
        return Some((85, "FORGE", "Analyse du dossier mods/".to_owned()));
    }
    if let Some((_, ver)) = line.split_once("LWJGL Version:") {
        let clean = ver.trim();
        let ver_str = if clean.is_empty() { "2.9.4" } else { clean };
        return Some((87, "LWJGL", format!("LWJGL initialisé (version {ver_str})")));
    }
    if line.contains("Created:") && line.contains("textures-atlas") {
        return Some((96, "GPU", "Atlas de textures GPU compilé".to_owned()));
    }
    const ERROR_MARKERS: &[&str] = &[
        "Exception",
        "MixinApplyError",
        "InvalidInjectionException",
        "Pixel format not accelerated",
        "OutOfMemoryError",
        "A fatal error has been detected",
    ];
    if ERROR_MARKERS.iter().any(|m| line.contains(m)) {
        return Some((0, "ERROR", line.chars().take(200).collect()));
    }
    None
}

pub fn parse_in_mod_hang_dump(text: &str) -> ParsedHangDump {
    let mut out = ParsedHangDump::default();
    let mut in_stack = false;
    for line in text.lines().take(4_000) {
        let t = line.trim();
        if let Some(v) = t.strip_prefix("Phase:") {
            out.phase = Some(v.trim().chars().take(200).collect());
        } else if let Some(v) = t.strip_prefix("FrozenSeconds:") {
            out.frozen_secs = Some(v.trim().chars().take(32).collect());
        } else if let Some(v) = t.strip_prefix("ThreadState:") {
            out.thread_state = Some(v.trim().chars().take(64).collect());
        } else if let Some(v) = t.strip_prefix("PinpointLocation:") {
            let clean = v.trim();
            if !clean.is_empty() {
                out.pinpoint_location = Some(clean.chars().take(260).collect());
            }
        } else if let Some(v) = t.strip_prefix("Memory:") {
            out.memory_info = Some(v.trim().chars().take(160).collect());
        } else if t.starts_with("--- ") {
            in_stack = true;
            if out.stack_lines.len() < 120 {
                out.stack_lines.push(t.chars().take(512).collect());
            }
        } else if in_stack && !t.is_empty() && out.stack_lines.len() < 120 {
            out.stack_lines.push(line.chars().take(512).collect());
        }
    }
    out
}

pub fn extract_stack_lines_from_text(text: &str) -> Vec<String> {
    let mut out = Vec::with_capacity(32);
    let mut take_next_native_frame = false;
    for line in text.lines().take(MAX_DIAG_SCAN_LINES) {
        let trimmed = line.trim();
        let t = trimmed.strip_prefix("[STDERR] ").unwrap_or(trimmed).trim();
        if take_next_native_frame {
            take_next_native_frame = false;
            if !t.is_empty() {
                out.push(line.chars().take(512).collect());
                if out.len() >= 80 {
                    break;
                }
                continue;
            }
        }
        if let Some(rest) = t.strip_prefix("# Problematic frame:") {
            out.push(line.chars().take(512).collect());
            if rest.trim().is_empty() {
                take_next_native_frame = true;
            }
            if out.len() >= 80 {
                break;
            }
            continue;
        }
        if t.starts_with("at ")
            || t.starts_with("Caused by:")
            || t.starts_with("Description:")
            || ((t.contains("Exception") || t.contains("Error")) && t.len() < 260)
        {
            out.push(line.chars().take(512).collect());
            if out.len() >= 80 {
                break;
            }
        }
    }
    out
}

pub fn extract_crash_location_from_text(text: &str) -> Option<String> {
    let mut first_exc: Option<String> = None;
    let mut first_frame: Option<String> = None;
    let mut expect_next_problematic_frame = false;
    for line in text.lines().take(MAX_DIAG_SCAN_LINES) {
        let trimmed = line.trim();
        let t = trimmed.strip_prefix("[STDERR] ").unwrap_or(trimmed).trim();
        if expect_next_problematic_frame {
            expect_next_problematic_frame = false;
            let cleaned = t.trim_start_matches('#').trim();
            if !cleaned.is_empty() {
                return Some(format!(
                    "Crash natif JVM/Pilote : {}",
                    cleaned.chars().take(180).collect::<String>()
                ));
            }
        }
        if let Some(frame) = t.strip_prefix("# Problematic frame:") {
            let f = frame.trim();
            if !f.is_empty() {
                return Some(format!(
                    "Crash natif JVM/Pilote : {}",
                    f.chars().take(180).collect::<String>()
                ));
            }
            expect_next_problematic_frame = true;
            continue;
        }
        if first_exc.is_none()
            && !t.starts_with("at ")
            && (t.contains("Exception") || t.contains("Error"))
        {
            first_exc = Some(t.chars().take(140).collect());
        }
        if first_frame.is_none() {
            if let Some(frame) = t.strip_prefix("at ") {
                let f = frame.trim();
                if !f.starts_with("java.") && !f.starts_with("sun.") {
                    first_frame = Some(f.chars().take(140).collect());
                }
            }
        }
    }
    match (first_exc, first_frame) {
        (Some(e), Some(f)) => Some(format!("{f} — {e}")),
        (None, Some(f)) => Some(f),
        (Some(e), None) => Some(e),
        (None, None) => None,
    }
}

fn extract_pinpoint_from_stack(lines: &[String]) -> Option<String> {
    let mut in_client = false;
    for line in lines {
        let t = line.trim();
        if t.starts_with("\"Client thread\"") {
            in_client = true;
            continue;
        }
        if in_client && t.starts_with('"') {
            break;
        }
        if in_client {
            if let Some(frame) = t.strip_prefix("at ") {
                let f = frame.trim();
                if !f.starts_with("java.lang.Object.wait") && !f.starts_with("sun.misc.Unsafe.park")
                {
                    return Some(format!("Client thread → {f}"));
                }
            }
        }
    }
    lines
        .iter()
        .find_map(|l| l.trim().strip_prefix("at "))
        .map(ToOwned::to_owned)
}

fn try_capture_external_jstack(java_path: &Path, pid: u32) -> Option<Vec<String>> {
    let bin_dir = java_path.parent()?;
    let pid_str = pid.to_string();
    let candidates: [(&str, [&str; 2]); 4] = [
        ("jstack.exe", ["-l", &pid_str]),
        ("jcmd.exe", [&pid_str, "Thread.print"]),
        ("jstack", ["-l", &pid_str]),
        ("jcmd", [&pid_str, "Thread.print"]),
    ];

    for (tool_name, args) in candidates {
        let tool = bin_dir.join(tool_name);
        if !tool.is_file() || is_unc_or_control_path(&tool.to_string_lossy()) {
            continue;
        }
        let mut cmd = Command::new(&tool);
        cmd.args(args).stdout(Stdio::piped()).stderr(Stdio::null());
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            cmd.creation_flags(crate::platform::CREATE_NO_WINDOW);
        }
        let Ok(mut child) = cmd.spawn() else {
            continue;
        };
        // Draine stdout en parallèle dès le démarrage pour éviter tout deadlock sur le tampon de pipe OS (4 Ko sous Windows)
        let reader_handle = child.stdout.take().map(|mut stdout| {
            std::thread::spawn(move || {
                let mut buf = Vec::new();
                let _ = stdout.by_ref().take(64 * 1024).read_to_end(&mut buf);
                let _ = std::io::copy(&mut stdout, &mut std::io::sink());
                buf
            })
        });
        let start = Instant::now();
        let finished = loop {
            match child.try_wait() {
                Ok(Some(_)) => break true,
                Ok(None) if start.elapsed() < Duration::from_millis(3500) => {
                    std::thread::sleep(Duration::from_millis(80));
                }
                _ => {
                    let _ = child.kill();
                    let _ = child.wait();
                    break false;
                }
            }
        };
        let captured = reader_handle.and_then(|h| h.join().ok()).unwrap_or_default();
        if !finished || captured.is_empty() {
            continue;
        }
        let raw = String::from_utf8_lossy(&captured);
        let lines: Vec<String> = raw.lines().take(120).map(ToOwned::to_owned).collect();
        if !lines.is_empty() {
            return Some(lines);
        }
    }
    None
}

fn read_fml_log_tail(game_dir: &Path, max_lines: usize) -> String {
    const MAX_BYTES: u64 = 20_480;
    let max_lines = max_lines.min(500);
    for rel in ["fml-client-latest.log", "latest.log"] {
        let p = game_dir.join("logs").join(rel);
        if !is_regular_file(&p) {
            continue;
        }
        let Ok(mut f) = File::open(&p) else {
            continue;
        };
        let Ok(len) = f.metadata().map(|m| m.len()) else {
            continue;
        };
        let seeked = len > MAX_BYTES;
        if seeked {
            let _ = f.seek(SeekFrom::Start(len - MAX_BYTES));
        }
        let mut buf = Vec::with_capacity(len.min(MAX_BYTES + 4096) as usize);
        if f.take(MAX_BYTES + 4096).read_to_end(&mut buf).is_ok() {
            let text_cow = String::from_utf8_lossy(&buf);
            let text = if seeked {
                match text_cow.find('\n') {
                    Some(nl) => &text_cow[nl + 1..],
                    None => text_cow.as_ref(),
                }
            } else {
                text_cow.as_ref()
            };
            let lines: Vec<&str> = text.lines().collect();
            if !lines.is_empty() {
                let start = lines.len().saturating_sub(max_lines);
                return lines[start..].join("\n");
            }
        }
    }
    String::new()
}

/// Anonymise automatiquement un rapport de diagnostic avant affichage, sauvegarde ou copie :
/// - Masque le nom d'utilisateur dans les chemins (`C:\Users\<USER>\`, `/home/<USER>/`, `/Users/<USER>/`)
/// - Supprime les jetons d'accès (`--accessToken`, `Bearer`, `github_pat_`, `ghp_`, `gho_`, `ghu_`, `ghs_`, `ghr_`)
/// - Retire la section `Environment Variables:` des journaux `hs_err_pid*.log`
pub fn sanitize_diagnostic_text(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut skip_env_section = false;
    for (idx, line) in raw.lines().enumerate() {
        let trimmed = line.trim();
        if trimmed.eq_ignore_ascii_case("Environment Variables:") {
            skip_env_section = true;
            if idx > 0 {
                out.push('\n');
            }
            out.push_str("Environment Variables: [REDACTED FOR PRIVACY]");
            continue;
        }
        if skip_env_section {
            if trimmed.is_empty()
                || trimmed.starts_with("---")
                || trimmed.starts_with("===")
                || (trimmed.ends_with(':') && !trimmed.contains('='))
            {
                skip_env_section = false;
            } else {
                continue;
            }
        }
        if idx > 0 {
            out.push('\n');
        }
        out.push_str(&sanitize_diagnostic_line(line));
    }
    if raw.ends_with('\n') {
        out.push('\n');
    }
    out
}

fn sanitize_crash_report(report: &mut CrashReportInfo) {
    report.summary = sanitize_diagnostic_text(&report.summary);
    report.details = sanitize_diagnostic_text(&report.details);
    if let Some(ref mut loc) = report.crash_location {
        *loc = sanitize_diagnostic_text(loc);
    }
    for line in &mut report.environment_lines {
        *line = sanitize_diagnostic_text(line);
    }
    for step in &mut report.diagnostic_steps {
        step.message = sanitize_diagnostic_text(&step.message);
    }
    for line in &mut report.thread_stack_lines {
        *line = sanitize_diagnostic_text(line);
    }
}

fn sanitize_diagnostic_line(line: &str) -> Cow<'_, str> {
    let mut s = Cow::Borrowed(line);
    redact_user_paths(&mut s);
    for prefix in [
        "--accesstoken ",
        "--accesstoken=",
        "--uuid ",
        "--uuid=",
        "bearer ",
        "authorization: basic ",
        "access_token=",
        "accesstoken=",
        "refresh_token=",
        "refreshtoken=",
        "session_token=",
        "sessiontoken=",
        "mashclient_session_token_file=",
        "user.name=",
        "\"access_token\":",
        "\"accesstoken\":",
        "\"refresh_token\":",
        "\"refreshtoken\":",
        "\"session_token\":",
        "\"sessiontoken\":",
        "\"id_token\":",
        "\"client_secret\":",
    ] {
        redact_prefixed_secret(&mut s, prefix);
    }
    redact_xbl_tokens(&mut s);
    redact_mc_session_tokens(&mut s);
    redact_jwt_tokens(&mut s);
    for pat in ["github_pat_", "ghp_", "gho_", "ghu_", "ghs_", "ghr_"] {
        redact_token_prefix(&mut s, pat);
    }
    redact_network_ipv4(&mut s);
    s
}

fn detect_path_quote_delim(s: &str, marker_pos: usize) -> Option<char> {
    let mut chars = s[..marker_pos].chars().rev();
    for _ in 0..6 {
        let c = chars.next()?;
        if c == '"' || c == '\'' {
            return Some(c);
        }
        if !(c.is_ascii_alphabetic() || matches!(c, '\\' | '?' | '.')) {
            return None;
        }
    }
    None
}

fn find_user_segment_end(rest: &str, quote_delim: Option<char>) -> usize {
    if let Some(q) = quote_delim {
        return rest.find(['\\', '/', '\t', '\r', '\n', q]).unwrap_or(rest.len());
    }
    let basic_end = rest
        .find(['\\', '/', ' ', '"', '\'', ')', ']', ',', ';', '\t'])
        .unwrap_or(rest.len());
    if rest.as_bytes().get(basic_end) == Some(&b' ') {
        if let Some(sep_pos) = rest.find(['\\', '/']) {
            let candidate = &rest[..sep_pos];
            let has_bad = candidate.bytes().any(|b| {
                matches!(b, b':' | b'"' | b'\'' | b'(' | b')' | b'[' | b']' | b',' | b';' | b'=' | b'\t' | b'\r' | b'\n')
            });
            if !candidate.is_empty() && candidate.len() <= 64 && !has_bad {
                let after_sep = rest[sep_pos + 1..].trim_start_matches('\\');
                const PROFILE_SUBDIRS: &[&str] = &[
                    "appdata", ".purefps", ".minecraft", "desktop", "documents",
                    "downloads", "onedrive", "temp", ".local", ".config", ".cache",
                ];
                let next_comp = after_sep
                    .split(['\\', '/', ' ', '"', '\'', ')', ']', ',', ';'])
                    .next()
                    .unwrap_or("");
                if PROFILE_SUBDIRS.iter().any(|d| next_comp.eq_ignore_ascii_case(d)) {
                    return sep_pos;
                }
            }
        }
    }
    basic_end
}

fn redact_user_paths(s: &mut Cow<'_, str>) {
    for marker in [r":\\users\\", r":\users\", ":/users/", "/home/", "/users/"] {
        let mut cursor = 0usize;
        while cursor < s.len() {
            let Some(rel) = find_ascii_ignore_case(&s[cursor..], marker) else {
                break;
            };
            let marker_pos = cursor + rel;
            let start_user = marker_pos + marker.len();
            if start_user >= s.len() {
                break;
            }
            let quote_delim = detect_path_quote_delim(s, marker_pos);
            let end_user = start_user + find_user_segment_end(&s[start_user..], quote_delim);
            if end_user > start_user && &s[start_user..end_user] != "<USER>" {
                s.to_mut().replace_range(start_user..end_user, "<USER>");
                cursor = start_user + "<USER>".len();
            } else if end_user > start_user {
                cursor = end_user;
            } else {
                cursor = start_user + s[start_user..].chars().next().map_or(1, char::len_utf8);
            }
        }
    }
}

fn redact_prefixed_secret(s: &mut Cow<'_, str>, prefix_lower: &str) {
    let mut cursor = 0usize;
    while cursor < s.len() {
        let Some(rel) = find_ascii_ignore_case(&s[cursor..], prefix_lower) else {
            break;
        };
        let mut start_tok = cursor + rel + prefix_lower.len();
        while matches!(s.as_bytes().get(start_tok), Some(b' ' | b'\t')) {
            start_tok += 1;
        }
        if start_tok >= s.len() {
            break;
        }
        let quote_char = match s.as_bytes().get(start_tok) {
            Some(b'"') => {
                start_tok += 1;
                Some('"')
            }
            Some(b'\'') => {
                start_tok += 1;
                Some('\'')
            }
            _ => None,
        };
        if start_tok >= s.len() {
            break;
        }
        if s[start_tok..].starts_with("[REDACTED]") {
            cursor = start_tok + "[REDACTED]".len();
            continue;
        }
        let end_tok = if let Some(q) = quote_char {
            s[start_tok..]
                .find(|c: char| c == q || c.is_control())
                .map_or(s.len(), |off| start_tok + off)
        } else {
            s[start_tok..]
                .find(|c: char| c.is_whitespace() || matches!(c, '"' | '\'' | ')' | ']' | ',' | ';'))
                .map_or(s.len(), |off| start_tok + off)
        };
        if end_tok > start_tok {
            s.to_mut().replace_range(start_tok..end_tok, "[REDACTED]");
            cursor = start_tok + "[REDACTED]".len();
        } else {
            cursor = start_tok + s[start_tok..].chars().next().map_or(1, char::len_utf8);
        }
    }
}

fn redact_token_prefix(s: &mut Cow<'_, str>, prefix: &str) {
    let mut cursor = 0usize;
    while cursor < s.len() {
        let Some(rel) = s[cursor..].find(prefix) else {
            break;
        };
        let start = cursor + rel;
        let end = s[start..]
            .find(|c: char| !(c.is_ascii_alphanumeric() || c == '_'))
            .map_or(s.len(), |off| start + off);
        if end > start + prefix.len() {
            s.to_mut().replace_range(start..end, "[REDACTED_TOKEN]");
            cursor = start + "[REDACTED_TOKEN]".len();
        } else {
            cursor = start + prefix.len();
        }
    }
}

fn redact_xbl_tokens(s: &mut Cow<'_, str>) {
    const MARKER: &str = "xbl3.0 x=";
    let mut cursor = 0usize;
    while cursor < s.len() {
        let Some(rel) = find_ascii_ignore_case(&s[cursor..], MARKER) else {
            break;
        };
        let start_tok = cursor + rel + MARKER.len();
        if start_tok >= s.len() {
            break;
        }
        if s[start_tok..].starts_with("[REDACTED]") {
            cursor = start_tok + "[REDACTED]".len();
            continue;
        }
        let end_tok = s[start_tok..]
            .find(|c: char| {
                c.is_whitespace() || c.is_control() || matches!(c, '"' | '\'' | ')' | ']' | ',')
            })
            .map_or(s.len(), |off| start_tok + off);
        if end_tok > start_tok {
            s.to_mut().replace_range(start_tok..end_tok, "[REDACTED]");
            cursor = start_tok + "[REDACTED]".len();
        } else {
            cursor = start_tok + s[start_tok..].chars().next().map_or(1, char::len_utf8);
        }
    }
}

fn redact_mc_session_tokens(s: &mut Cow<'_, str>) {
    const MARKER: &str = "token:";
    let mut cursor = 0usize;
    while cursor < s.len() {
        let Some(rel) = find_ascii_ignore_case(&s[cursor..], MARKER) else {
            break;
        };
        let pos = cursor + rel;
        let left_word = pos > 0
            && s.as_bytes()
                .get(pos - 1)
                .is_some_and(|b| b.is_ascii_alphanumeric() || *b == b'_');
        let start_tok = pos + MARKER.len();
        if left_word || start_tok >= s.len() {
            cursor = start_tok;
            continue;
        }
        if s[start_tok..].starts_with("[REDACTED]") {
            cursor = start_tok + "[REDACTED]".len();
            continue;
        }
        let end_tok = s[start_tok..]
            .find(|c: char| {
                c.is_whitespace()
                    || c.is_control()
                    || matches!(c, '"' | '\'' | ')' | ']' | ',' | ';')
            })
            .map_or(s.len(), |off| start_tok + off);
        let val = &s[start_tok..end_tok];
        if val.contains(':') || val.len() >= 20 {
            s.to_mut().replace_range(start_tok..end_tok, "[REDACTED]");
            cursor = start_tok + "[REDACTED]".len();
        } else {
            cursor = end_tok.max(start_tok + s[start_tok..].chars().next().map_or(1, char::len_utf8));
        }
    }
}

fn is_jwt_b64_byte(b: u8) -> bool {
    b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-')
}

fn is_valid_three_part_jwt(cand: &str) -> bool {
    let mut parts = cand.split('.');
    let (Some(p0), Some(p1), Some(p2), None) =
        (parts.next(), parts.next(), parts.next(), parts.next())
    else {
        return false;
    };
    p0.len() >= 8
        && p1.len() >= 8
        && p2.len() >= 8
        && p0.bytes().all(is_jwt_b64_byte)
        && p1.bytes().all(is_jwt_b64_byte)
        && p2.bytes().all(is_jwt_b64_byte)
}

fn redact_jwt_tokens(s: &mut Cow<'_, str>) {
    let mut cursor = 0usize;
    while cursor < s.len() {
        let Some(rel) = s[cursor..].find("eyJ") else {
            break;
        };
        let pos = cursor + rel;
        let left_ok = pos == 0
            || !s
                .as_bytes()
                .get(pos - 1)
                .is_some_and(|&b| is_jwt_b64_byte(b));
        if !left_ok {
            cursor = pos + 3;
            continue;
        }
        let end = s[pos..]
            .find(|c: char| !(c.is_ascii_alphanumeric() || matches!(c, '_' | '-' | '.')))
            .map_or(s.len(), |off| pos + off);
        if is_valid_three_part_jwt(&s[pos..end]) {
            s.to_mut().replace_range(pos..end, "[REDACTED_JWT]");
            cursor = pos + "[REDACTED_JWT]".len();
        } else {
            cursor = pos + 3;
        }
    }
}

fn parse_ipv4_at(bytes: &[u8], start: usize) -> Option<(usize, [u8; 4])> {
    let mut i = start;
    let mut octets = [0u8; 4];
    for (idx, slot) in octets.iter_mut().enumerate() {
        let seg_start = i;
        while i < bytes.len() && bytes[i].is_ascii_digit() && i - seg_start < 3 {
            i += 1;
        }
        if i == seg_start {
            return None;
        }
        // Reject 4+ digit segment (e.g. build numbers)
        if i < bytes.len() && bytes[i].is_ascii_digit() {
            return None;
        }
        let val = std::str::from_utf8(&bytes[seg_start..i])
            .ok()?
            .parse::<u16>()
            .ok()?;
        if val > 255 {
            return None;
        }
        *slot = val as u8;
        if idx < 3 {
            if bytes.get(i) != Some(&b'.') {
                return None;
            }
            i += 1;
        }
    }
    if bytes
        .get(i)
        .is_some_and(|&b| b.is_ascii_digit() || b == b'.')
    {
        return None;
    }
    Some((i, octets))
}

fn has_valid_port_suffix(bytes: &[u8], pos: usize) -> bool {
    if bytes.get(pos) != Some(&b':') {
        return false;
    }
    let start = pos + 1;
    let mut end = start;
    while end < bytes.len() && bytes[end].is_ascii_digit() && end - start < 5 {
        end += 1;
    }
    if end == start || bytes.get(end).is_some_and(u8::is_ascii_digit) {
        return false;
    }
    std::str::from_utf8(&bytes[start..end])
        .ok()
        .and_then(|p| p.parse::<u16>().ok())
        .is_some_and(|p| p >= 1)
}

fn has_network_ip_prefix(s: &str, start: usize) -> bool {
    let bytes = s.as_bytes();
    if start > 0 && matches!(bytes[start - 1], b'/' | b'@') {
        return true;
    }
    let before = &bytes[..start];
    [
        b"ip=".as_slice(),
        b"host=".as_slice(),
        b"address=".as_slice(),
        b"server=".as_slice(),
    ]
    .iter()
    .any(|p| before.len() >= p.len() && before[before.len() - p.len()..].eq_ignore_ascii_case(p))
}

fn redact_network_ipv4(s: &mut Cow<'_, str>) {
    let mut cursor = 0usize;
    while cursor < s.len() {
        let next_digit_off = {
            let bytes = s.as_bytes();
            bytes[cursor..].iter().position(u8::is_ascii_digit)
        };
        let Some(rel) = next_digit_off else {
            break;
        };
        let start = cursor + rel;
        let left_is_digit_or_dot = start > 0
            && s.as_bytes()
                .get(start - 1)
                .is_some_and(|&b| b.is_ascii_digit() || b == b'.');
        if left_is_digit_or_dot {
            cursor = start + 1;
            continue;
        }
        let parsed = parse_ipv4_at(s.as_bytes(), start);
        if let Some((end, octets)) = parsed {
            let is_benign = octets == [127, 0, 0, 1] || octets == [0, 0, 0, 0];
            if !is_benign
                && (has_valid_port_suffix(s.as_bytes(), end) || has_network_ip_prefix(s, start))
            {
                s.to_mut().replace_range(start..end, "[REDACTED_IP]");
                cursor = start + "[REDACTED_IP]".len();
                continue;
            }
            cursor = end;
        } else {
            cursor = start + 1;
        }
    }
}

fn append_lines_section(out: &mut String, title: &str, lines: &[String], prefix: &str) {
    let _ = writeln!(out, "{title}");
    for line in lines {
        out.push_str(prefix);
        out.push_str(line);
        out.push('\n');
    }
    out.push('\n');
}

#[allow(clippy::too_many_arguments)]
fn format_diagnostic_report_text(
    header: &str,
    summary: &str,
    location: Option<&str>,
    env_lines: &[String],
    steps: &[DiagnosticItem],
    stack_lines: &[String],
    console_lines: &[String],
    fml_tail: &str,
) -> String {
    let mut out = String::with_capacity(4096);
    out.push_str("=================================================================\n");
    let _ = writeln!(out, "  {header}");
    out.push_str("=================================================================\n");
    let _ = writeln!(out, "Résumé       : {summary}");
    if let Some(loc) = location {
        let _ = writeln!(out, "Emplacement  : {loc}");
    }
    out.push('\n');

    append_lines_section(
        &mut out,
        "--- 1. ENVIRONNEMENT WINDOWS 10/11 & MATÉRIEL ---",
        env_lines,
        "  • ",
    );

    out.push_str("--- 2. CHRONOLOGIE DÉTAILLÉE ÉTAPE PAR ÉTAPE ---\n");
    for (idx, item) in steps.iter().enumerate() {
        let _ = writeln!(
            out,
            "  {:03}. [{}] [{}] [{}] {}",
            idx + 1,
            item.time,
            item.level.to_ascii_uppercase(),
            item.stage,
            item.message
        );
    }
    out.push('\n');

    if !stack_lines.is_empty() {
        append_lines_section(
            &mut out,
            "--- 3. PILE D'APPELS EXACTE (THREAD DUMP JVM) ---",
            stack_lines,
            "",
        );
    }

    if !console_lines.is_empty() {
        let start = console_lines.len().saturating_sub(60);
        append_lines_section(
            &mut out,
            "--- 4. DERNIÈRES LIGNES CONSOLE MINECRAFT ---",
            &console_lines[start..],
            "",
        );
    }

    if !fml_tail.trim().is_empty() {
        out.push_str("--- 5. EXTRAIT LOG FORGE (fml-client-latest.log) ---\n");
        out.push_str(fml_tail);
        out.push('\n');
    }

    sanitize_diagnostic_text(&out)
}

pub fn save_diagnostic_report_file(dir: &Path, prefix: &str, content: &str) -> Option<String> {
    if let Ok(meta) = std::fs::symlink_metadata(dir) {
        if !meta.file_type().is_dir() {
            return None;
        }
    }
    std::fs::create_dir_all(dir).ok()?;
    let safe_prefix: String = prefix
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_'))
        .take(48)
        .collect();
    let safe_prefix = if safe_prefix.is_empty() {
        "diagnostic"
    } else {
        safe_prefix.as_str()
    };
    let ts = epoch_secs_now();
    let clean = sanitize_diagnostic_text(content);
    let mut path = dir.join(format!("{safe_prefix}-{ts}.txt"));
    if std::fs::symlink_metadata(&path).is_ok() {
        for n in 1..=99u32 {
            let candidate = dir.join(format!("{safe_prefix}-{ts}-{n}.txt"));
            if std::fs::symlink_metadata(&candidate).is_err() {
                path = candidate;
                break;
            }
        }
    }
    if std::fs::symlink_metadata(&path).is_ok_and(|m| !m.file_type().is_file()) {
        return None;
    }
    write_text_atomic(&path, &clean, false).ok()?;
    Some(path.to_string_lossy().into_owned())
}

/// Watchdog surveillant en continu la réactivité du thread UI Win32 de `MashClient.exe`.
/// Si le thread UI reste bloqué plus de 6 secondes ("Not Responding"), un rapport détaillé
/// identifiant l'opération exacte en cours est immédiatement écrit sur disque et remonté à l'utilisateur.
pub struct UiHangWatchdog {
    last_heartbeat_ms: Arc<AtomicU64>,
    stopped: Arc<AtomicBool>,
    current_op: Arc<Mutex<String>>,
    breadcrumbs: Arc<Mutex<VecDeque<DiagnosticItem>>>,
    started_at: Instant,
}

impl Drop for UiHangWatchdog {
    fn drop(&mut self) {
        self.stop();
    }
}

impl UiHangWatchdog {
    pub fn start(proxy: EventLoopProxy<AppEvent>) -> Self {
        let started_at = Instant::now();
        let last_heartbeat_ms = Arc::new(AtomicU64::new(0));
        let stopped = Arc::new(AtomicBool::new(false));
        let current_op = Arc::new(Mutex::new("Initialisation du Launcher MashClient".to_owned()));
        let breadcrumbs: Arc<Mutex<VecDeque<DiagnosticItem>>> =
            Arc::new(Mutex::new(VecDeque::with_capacity(80)));

        let hb_watch = Arc::clone(&last_heartbeat_ms);
        let stop_watch = Arc::clone(&stopped);
        let op_watch = Arc::clone(&current_op);
        let bc_watch = Arc::clone(&breadcrumbs);

        std::thread::spawn(move || {
            let mut reported_for_stall = false;
            while !stop_watch.load(Ordering::Acquire) {
                for _ in 0..5 {
                    if stop_watch.load(Ordering::Acquire) {
                        return;
                    }
                    std::thread::sleep(Duration::from_millis(200));
                }
                if stop_watch.load(Ordering::Acquire) {
                    break;
                }
                let last = hb_watch.load(Ordering::Acquire);
                let silent_ms = monotonic_elapsed_ms(started_at).saturating_sub(last);
                if silent_ms >= UI_HANG_THRESHOLD_MS {
                    if !reported_for_stall {
                        reported_for_stall = true;
                        let op_name = op_watch
                            .lock()
                            .map(|g| g.clone())
                            .unwrap_or_else(|_| "Opération UI inconnue".to_owned());
                        let steps: Vec<DiagnosticItem> = bc_watch
                            .lock()
                            .map(|g| g.iter().cloned().collect())
                            .unwrap_or_default();
                        let report =
                            build_launcher_ui_hang_report(&op_name, silent_ms / 1000, steps);
                        if !stop_watch.load(Ordering::Acquire) {
                            persist_pending_ui_hang_report(&report);
                            let _ = proxy.send_event(AppEvent::LauncherHangRecovered(report));
                        }
                    }
                } else {
                    reported_for_stall = false;
                }
            }
        });

        Self {
            last_heartbeat_ms,
            stopped,
            current_op,
            breadcrumbs,
            started_at,
        }
    }

    pub fn heartbeat(&self) {
        self.last_heartbeat_ms
            .store(monotonic_elapsed_ms(self.started_at), Ordering::Release);
    }

    pub fn set_op(&self, op: impl Into<String>) {
        let op_str = op.into();
        self.heartbeat();
        if let Ok(mut g) = self.current_op.lock() {
            *g = op_str.clone();
        }
        if let Ok(mut bc) = self.breadcrumbs.lock() {
            push_bounded(
                &mut bc,
                80,
                DiagnosticItem {
                    time: format_elapsed_tag(self.started_at.elapsed()),
                    level: "info".to_owned(),
                    stage: "LAUNCHER_UI".to_owned(),
                    message: op_str,
                },
            );
        }
    }

    pub fn stop(&self) {
        self.stopped.store(true, Ordering::Release);
    }
}

fn pending_ui_hang_marker_path() -> PathBuf {
    app_storage_dir().join(".pending_ui_hang.json")
}

fn persist_pending_ui_hang_report(report: &CrashReportInfo) {
    let path = pending_ui_hang_marker_path();
    if let Some(parent) = path.parent() {
        let _ = std::fs::create_dir_all(parent);
    }
    if let Ok(json) = serde_json::to_string_pretty(report) {
        let _ = write_text_atomic(&path, &json, false);
    }
}

/// Récupère et consomme un éventuel rapport « Not Responding » enregistré juste avant un arrêt forcé précédent.
pub fn take_previous_session_ui_hang() -> Option<CrashReportInfo> {
    let path = pending_ui_hang_marker_path();
    let raw = read_regular_file_head_lossy(&path, MAX_PENDING_HANG_JSON_BYTES)?;
    let _ = std::fs::remove_file(&path);
    serde_json::from_str::<CrashReportInfo>(&raw).ok()
}

pub fn clear_pending_ui_hang_marker() {
    let _ = std::fs::remove_file(pending_ui_hang_marker_path());
}

fn build_launcher_ui_hang_report(
    op_name: &str,
    silent_secs: u64,
    mut steps: Vec<DiagnosticItem>,
) -> CrashReportInfo {
    let hw = collect_system_hardware_info();
    let env_lines = vec![
        format!("Système : {}", hw.os_label),
        format!("Carte graphique : {}", hw.gpu_name),
        format!(
            "Mémoire RAM : {} Mo libres / {} Mo total",
            hw.avail_ram_mb, hw.total_ram_mb
        ),
        format!(
            "DPI Windows : {}% | Edge WebView2 détecté : {}",
            hw.dpi_scale_pct,
            if hw.webview2_detected { "Oui" } else { "Non" }
        ),
    ];
    let loc = format!("Thread UI MashClient.exe bloqué dans : {op_name}");
    steps.push(DiagnosticItem {
        time: format!("+{silent_secs}s"),
        level: "hang".to_owned(),
        stage: "UI_WATCHDOG".to_owned(),
        message: format!(
            "Fenêtre MashClient figée (Not Responding) pendant {silent_secs}s sur « {op_name} »"
        ),
    });

    let details = format_diagnostic_report_text(
        "MashClient.exe — Blocage de l'interface (Not Responding)",
        &format!("Le thread principal du Launcher n'a pas répondu pendant {silent_secs}s."),
        Some(&loc),
        &env_lines,
        &steps,
        &[],
        &[],
        "",
    );

    let report_path = save_diagnostic_report_file(
        &app_storage_dir().join("crash-reports"),
        "launcher-not-responding",
        &details,
    );

    let mut report = CrashReportInfo {
        title: "MashClient (Not Responding) détecté".to_owned(),
        summary: format!(
            "L'interface MashClient s'est figée pendant {silent_secs}s lors de l'étape : {op_name}."
        ),
        details,
        exit_code: None,
        report_path,
        suspected_mod_file: None,
        is_not_responding: true,
        crash_location: Some(loc),
        environment_lines: env_lines,
        diagnostic_steps: steps,
        thread_stack_lines: Vec::new(),
        can_force_kill: false,
    };
    sanitize_crash_report(&mut report);
    report
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_classify_forge_log_milestones() {
        let m1 = classify_forge_log_milestone(
            "[12:00:01] [Client thread/INFO]: LWJGL Version: 2.9.4",
        )
        .expect("doit reconnaître LWJGL");
        assert_eq!(m1.0, 87);
        assert_eq!(m1.1, "LWJGL");

        let m2 = classify_forge_log_milestone(
            "[12:00:04] [Client thread/INFO]: Reloading ResourceManager: Default, FMLFileResourcePack:Forge Mod Loader",
        )
        .expect("doit reconnaître ResourceManager");
        assert_eq!(m2.0, 90);
        assert_eq!(m2.1, "ASSETS");

        let m3 = classify_forge_log_milestone("[PureClient-Ready] MENU_ACTIVE")
            .expect("doit reconnaître MENU_ACTIVE");
        assert_eq!(m3.0, 100);
    }

    #[test]
    fn test_parse_in_mod_hang_dump_extracts_exact_location() {
        let sample = "\
Phase: Reloading ResourceManager
FrozenSeconds: 11
ThreadState: RUNNABLE
PinpointLocation: net.minecraft.client.renderer.texture.TextureMap.loadTextureAtlas(TextureMap.java:184)
Memory: Used 912 MB / Max 3072 MB
--- Client Thread Stack ---
\tat net.minecraft.client.renderer.texture.TextureMap.loadTextureAtlas(TextureMap.java:184)
\tat net.minecraft.client.Minecraft.startGame(Minecraft.java:512)
";
        let parsed = parse_in_mod_hang_dump(sample);
        assert_eq!(parsed.phase.as_deref(), Some("Reloading ResourceManager"));
        assert_eq!(parsed.frozen_secs.as_deref(), Some("11"));
        assert_eq!(parsed.thread_state.as_deref(), Some("RUNNABLE"));
        assert_eq!(
            parsed.pinpoint_location.as_deref(),
            Some("net.minecraft.client.renderer.texture.TextureMap.loadTextureAtlas(TextureMap.java:184)")
        );
        assert!(parsed.stack_lines.len() >= 3);
    }

    #[test]
    fn test_extract_crash_location_from_java_and_native_reports() {
        let java_rep = "java.lang.NoClassDefFoundError: com/foo/Bar\n\tat java.lang.Class.forName(Class.java:100)\n\tat com.example.mod.MyMod.init(MyMod.java:42)\n";
        let loc = extract_crash_location_from_text(java_rep).expect("doit trouver la ligne exacte");
        assert!(loc.contains("com.example.mod.MyMod.init(MyMod.java:42)"));

        let native_rep = "# A fatal error has been detected\n# Problematic frame:\n# C  [nvoglv64.dll+0x12345]\n";
        let nloc =
            extract_crash_location_from_text(native_rep).expect("doit trouver le frame natif");
        assert!(nloc.contains("nvoglv64.dll"));
    }

    #[test]
    fn test_diagnostic_timeline_builds_detailed_hang_report() {
        let tmp = std::env::temp_dir().join("mashclient_diag_timeline_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(tmp.join("config")).unwrap();
        std::fs::write(
            tmp.join("config").join(".purefps_hang_dump.txt"),
            "Phase: startGame:createDisplay\nFrozenSeconds: 9\nThreadState: RUNNABLE\nPinpointLocation: org.lwjgl.opengl.WindowsDisplay.nCreateWindow(Native Method)\n--- Client Thread Stack ---\n\tat org.lwjgl.opengl.WindowsDisplay.nCreateWindow(Native Method)\n",
        )
        .unwrap();

        let tl = DiagnosticTimeline::new(
            tmp.clone(),
            PathBuf::from("javaw.exe"),
            3072,
            false,
        );
        tl.record("ok", "DOWNLOAD", "53 bibliothèques vérifiées");
        tl.observe_game_log_line("[Client thread/INFO]: LWJGL Version: 2.9.4");

        let report = tl.build_not_responding_report(None, "Fenêtre LWJGL figée", 9, true);
        assert!(report.is_not_responding);
        assert!(report.can_force_kill);
        assert!(report
            .crash_location
            .as_deref()
            .unwrap_or("")
            .contains("WindowsDisplay.nCreateWindow"));
        assert!(!report.diagnostic_steps.is_empty());
        assert!(!report.environment_lines.is_empty());
        assert!(!report.thread_stack_lines.is_empty());
        assert!(report.report_path.is_some());

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_sanitize_diagnostic_text_redacts_paths_tokens_and_env() {
        let raw = "Runtime Java : C:\\Users\\Alice\\AppData\\Roaming\\.PureFPS\\javaw.exe\n\
                   Linux path : /home/bob/minecraft\n\
                   Args : --accessToken eyJhbGciOiJIUzI1NiJ9.secret --userType msa\n\
                   Auth : Bearer super_secret_token github_pat_11ABCDEF123456\n\
                   Environment Variables:\n\
                   USERNAME=Alice\n\
                   SECRET_KEY=topsecret\n\
                   \n\
                   --- NEXT SECTION ---\n\
                   Système : Windows 11\n";
        let clean = sanitize_diagnostic_text(raw);
        assert!(!clean.contains("Alice"));
        assert!(!clean.contains("bob"));
        assert!(!clean.contains("eyJhbGciOiJIUzI1NiJ9"));
        assert!(!clean.contains("super_secret_token"));
        assert!(!clean.contains("github_pat_11ABCDEF123456"));
        assert!(!clean.contains("SECRET_KEY=topsecret"));
        assert!(clean.contains(r"C:\Users\<USER>\AppData"));
        assert!(clean.contains("/home/<USER>/minecraft"));
        assert!(clean.contains("--accessToken [REDACTED]"));
        assert!(clean.contains("Environment Variables: [REDACTED FOR PRIVACY]"));
        assert!(clean.contains("--- NEXT SECTION ---"));
    }

    #[test]
    fn test_sanitize_diagnostic_text_idempotent_quotes_spaces_and_escaped_paths() {
        let raw = "JSON path : \"C:\\\\Users\\\\John Doe\\\\AppData\\\\Roaming\\\\.PureFPS\"\n\
                   Plain space : C:\\Users\\John Doe\\AppData\\Local\\Temp\\x.log\n\
                   Quoted : --accessToken \"eyJ.secret.jwt\" --accessToken   raw_tok_2 Bearer   \"b_tok\" ghr_1234567890\n\
                   Prose : Path C:\\Users\\Alice is missing C:\\Users\\Bob\\AppData\\Roaming\n";
        let once = sanitize_diagnostic_text(raw);
        let twice = sanitize_diagnostic_text(&once);

        // Strictly idempotent (must NOT produce `[REDACTED]]`)
        assert_eq!(once, twice);
        assert!(!once.contains("[REDACTED]]"));
        assert!(!once.contains("John"));
        assert!(!once.contains("Doe"));
        assert!(!once.contains("Alice"));
        assert!(!once.contains("Bob"));
        assert!(!once.contains("eyJ.secret.jwt"));
        assert!(!once.contains("raw_tok_2"));
        assert!(!once.contains("b_tok"));
        assert!(!once.contains("ghr_1234567890"));
        assert!(once.contains(r#"C:\\Users\\<USER>\\AppData"#));
        assert!(once.contains(r"C:\Users\<USER>\AppData"));
        assert!(once.contains("is missing"));
        assert!(once.contains("--accessToken \"[REDACTED]\""));
        assert!(once.contains("--accessToken   [REDACTED]"));
        assert!(once.contains("Bearer   \"[REDACTED]\""));
        assert!(once.contains("[REDACTED_TOKEN]"));
    }

    #[test]
    fn test_crash_report_sanitizes_all_structured_fields() {
        let mut rep = CrashReportInfo {
            title: "Crash".into(),
            summary: r"Error in C:\Users\SecretName\AppData\Roaming\.PureFPS".into(),
            details: "Bearer super_secret_xyz".into(),
            exit_code: Some(1),
            report_path: None,
            suspected_mod_file: None,
            is_not_responding: false,
            crash_location: Some("/home/secretuser/mc/crash".into()),
            environment_lines: vec![r"Dir: C:\Users\SecretName\.PureFPS".into()],
            diagnostic_steps: vec![DiagnosticItem {
                time: "+00:01.0".into(),
                level: "info".into(),
                stage: "CONFIG".into(),
                message: r"Dossier: C:\Users\SecretName\AppData\Roaming\.PureFPS".into(),
            }],
            thread_stack_lines: vec!["--accessToken leak123".into()],
            can_force_kill: false,
        };
        sanitize_crash_report(&mut rep);
        assert!(!rep.summary.contains("SecretName"));
        assert!(!rep.details.contains("super_secret_xyz"));
        assert!(!rep
            .crash_location
            .as_deref()
            .unwrap_or("")
            .contains("secretuser"));
        assert!(!rep.environment_lines[0].contains("SecretName"));
        assert!(!rep.diagnostic_steps[0].message.contains("SecretName"));
        assert!(!rep.thread_stack_lines[0].contains("leak123"));
    }

    #[test]
    fn test_sanitize_oauth_jwt_xbl_uuid_ipv4_and_utf8_usernames_idempotent() {
        let raw = "UTF-8 paths : C:\\Users\\Élodie\\AppData\\Roaming\\.PureFPS /home/日本語/mc\n\
                   JSON : {\"access_token\": \"secret_acc_123\", \"refresh_token\": \"secret_ref_456\", \"sessionToken\": \"sess_789\"}\n\
                   XBL : Authorization: XBL3.0 x=987654321;eyJhbGciOiJSUzI1NiJ9.payload.sig\n\
                   JWT : body eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c done\n\
                   Session : token:secretAccessTokenVal:550e8400e29b41d4a716446655440000 --uuid 550e8400e29b41d4a716446655440000\n\
                   Props : -Duser.name=PrivateUser MASHCLIENT_SESSION_TOKEN_FILE=C:\\Users\\Élodie\\.session_token_1.tmp\n\
                   Net : Connecting to /192.168.1.42:25565 (local 127.0.0.1:25565, Forge 11.15.1.2318, Mod 1.2.3.4, utf8 日本語10.20.30.40:25565)\n";
        let once = sanitize_diagnostic_text(raw);
        let twice = sanitize_diagnostic_text(&once);

        assert_eq!(once, twice);
        assert!(!once.contains("Élodie"));
        assert!(!once.contains("日本語/mc"));
        assert!(!once.contains("secret_acc_123"));
        assert!(!once.contains("secret_ref_456"));
        assert!(!once.contains("sess_789"));
        assert!(!once.contains("987654321"));
        assert!(!once.contains("SflKxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"));
        assert!(!once.contains("secretAccessTokenVal"));
        assert!(!once.contains("550e8400e29b41d4a716446655440000"));
        assert!(!once.contains("PrivateUser"));
        assert!(!once.contains("192.168.1.42"));
        assert!(!once.contains("10.20.30.40"));
        assert!(once.contains(r"C:\Users\<USER>\AppData"));
        assert!(once.contains("/home/<USER>/mc"));
        assert!(once.contains("[REDACTED_JWT]"));
        assert!(once.contains("/[REDACTED_IP]:25565"));
        assert!(once.contains("日本語[REDACTED_IP]:25565"));
        // Loopback and version strings must remain intact
        assert!(once.contains("127.0.0.1:25565"));
        assert!(once.contains("11.15.1.2318"));
        assert!(once.contains("Mod 1.2.3.4"));
    }

    #[test]
    fn test_extractors_handle_stderr_prefix_and_bounded_reads() {
        let trace = "[STDERR] java.lang.IllegalStateException: Boom\n\
                     [STDERR] \tat com.example.broken.Renderer.draw(Renderer.java:77)\n";
        let loc = extract_crash_location_from_text(trace).expect("location");
        assert!(loc.contains("com.example.broken.Renderer.draw(Renderer.java:77)"));
        let stack = extract_stack_lines_from_text(trace);
        assert_eq!(stack.len(), 2);

        let tmp = std::env::temp_dir().join("mashclient_diag_bounded_test.txt");
        std::fs::write(&tmp, "X".repeat(2048)).unwrap();
        let truncated = read_regular_file_head_lossy(&tmp, 128).expect("bounded read");
        assert_eq!(truncated.len(), 128);
        let _ = std::fs::remove_file(&tmp);
    }
}

