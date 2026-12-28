//! Gestionnaire des runtimes MashClient 1.0.0 :
//! 1. Détection, classement et installation automatique d'Eclipse Temurin Java 8 x64 récent (`8u400+`)
//! 2. Déploiement du traducteur OpenGL -> Vulkan **Mesa3D Zink** (`opengl32.dll` + `javaw.exe.local`)
//!    tout en conservant le même dossier `.minecraft` unifié (resourcepacks, mondes, serveurs, configs).

use crate::config::{app_storage_dir, LauncherPrefs};
use crate::fs_utils::{
    copy_file_atomic, extract_zip_to_dir as extract_zip_bounded, is_hex_of_len, is_regular_file,
    read_regular_file_head_lossy, replace_file_atomic, unique_part_path, write_bytes_atomic,
    write_text_atomic,
};
use crate::net::{
    build_no_redirect_agent, fetch_trusted_github_api_get, fetch_trusted_text_asset,
    open_trusted_github_asset_stream, GhApiError,
};
use crate::platform::is_unc_or_control_path;
use crate::updater::{parse_sha256sums, sanitize_repo, sha256_file_hex};
use crate::AppEvent;
use serde::Deserialize;
use std::fs::File;
use std::io::{Read, Write};
use std::path::{Component, Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};
use tao::event_loop::EventLoopProxy;

pub const VULKAN_ZINK_ASSET_NAME: &str = "mashclient-vulkan-zink-win64.zip";
pub const PINNED_ZINK_ZIP_SHA256: &str =
    "d3f71e2ef11c032a6d7b507ee2f6bab6ca3fb20543944af70982fc24b92604cb";
pub const VULKAN_CORE_DLL: &str = "opengl32.dll";
pub const VULKAN_OPTIONAL_COMPANION_DLLS: &[&str] = &[
    "libgallium_wgl.dll",
    "libglapi.dll",
    "zink_dri.dll",
];

const USER_AGENT: &str = concat!("MashClient-Runtimes/", env!("CARGO_PKG_VERSION"));
const MAX_RUNTIME_DOWNLOAD_BYTES: u64 = 256 * 1024 * 1024;
const MAX_ZIP_ENTRY_BYTES: u64 = 128 * 1024 * 1024;
const MAX_ZIP_TOTAL_BYTES: u64 = 512 * 1024 * 1024;
const MAX_ZIP_ENTRIES: usize = 8_192;
const MAX_CHECKSUM_TEXT_BYTES: u64 = 64 * 1024;
const MAX_RUNTIME_DIR_DEPTH: usize = 24;
const MAX_LWJGL_DLL_BYTES: u64 = 32 * 1024 * 1024;
const JAVA_VERSION_PROBE_TIMEOUT: Duration = Duration::from_millis(1500);

fn read_regular_file_bounded_bytes(path: &Path, max_bytes: u64) -> Result<Vec<u8>, String> {
    let meta = std::fs::symlink_metadata(path)
        .map_err(|e| format!("Lecture '{}' impossible : {e}", path.display()))?;
    if !meta.file_type().is_file() {
        return Err(format!(
            "Lecture '{}' refusée : fichier régulier requis.",
            path.display()
        ));
    }
    if meta.len() > max_bytes {
        return Err(format!(
            "Fichier '{}' trop volumineux (limite {} octets).",
            path.display(),
            max_bytes
        ));
    }
    let f = File::open(path).map_err(|e| format!("Ouverture '{}' : {e}", path.display()))?;
    let mut buf = Vec::with_capacity(meta.len().min(max_bytes) as usize);
    f.take(max_bytes.saturating_add(1))
        .read_to_end(&mut buf)
        .map_err(|e| format!("Lecture '{}' : {e}", path.display()))?;
    if buf.len() as u64 > max_bytes {
        return Err(format!(
            "Fichier '{}' a dépassé la limite autorisée pendant la lecture.",
            path.display()
        ));
    }
    Ok(buf)
}

fn remove_path_no_follow(path: &Path) {
    let Ok(meta) = std::fs::symlink_metadata(path) else {
        return;
    };
    if meta.file_type().is_dir() {
        let _ = std::fs::remove_dir_all(path);
    } else {
        let _ = std::fs::remove_file(path);
    }
}

fn has_parent_dir_or_unsafe(path: &Path) -> bool {
    let raw = path.to_string_lossy();
    raw.trim().is_empty()
        || is_unc_or_control_path(&raw)
        || path.components().any(|c| matches!(c, Component::ParentDir))
}

fn is_confined_regular_file(root: &Path, candidate: &Path) -> bool {
    if !is_regular_file(candidate) {
        return false;
    }
    match (std::fs::canonicalize(root), std::fs::canonicalize(candidate)) {
        (Ok(canon_root), Ok(canon_cand)) => canon_cand.starts_with(&canon_root),
        _ => false,
    }
}

fn parse_java_version_output(output: &str) -> Option<(bool, bool, u32)> {
    let low = output.to_ascii_lowercase();
    let mut saw_version_line = false;
    let mut is_j8 = false;
    let mut update: u32 = 0;

    for line in low.lines() {
        if let Some((_, after)) = line.split_once("version \"") {
            let ver = after.split('"').next().unwrap_or("").trim();
            if !ver.is_empty() {
                saw_version_line = true;
                if ver.starts_with("1.8") {
                    is_j8 = true;
                    update = parse_java8_update_number(ver).unwrap_or(0);
                }
                break;
            }
        }
    }
    if !saw_version_line {
        return None;
    }
    let is_64 = low.contains("64-bit") || low.contains("amd64") || low.contains("x86_64");
    Some((is_j8, is_64, update))
}

fn run_command_capture_with_timeout(
    exe: &Path,
    args: &[&str],
    timeout: Duration,
    max_output_bytes: u64,
) -> Option<String> {
    let mut cmd = Command::new(exe);
    cmd.args(args)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(crate::platform::CREATE_NO_WINDOW);
    }
    let mut child = cmd.spawn().ok()?;
    let out_handle = child.stdout.take().map(|mut stdout| {
        std::thread::spawn(move || {
            let mut buf = Vec::new();
            let _ = stdout.by_ref().take(max_output_bytes).read_to_end(&mut buf);
            let _ = std::io::copy(&mut stdout, &mut std::io::sink());
            buf
        })
    });
    let err_handle = child.stderr.take().map(|mut stderr| {
        std::thread::spawn(move || {
            let mut buf = Vec::new();
            let _ = stderr.by_ref().take(max_output_bytes).read_to_end(&mut buf);
            let _ = std::io::copy(&mut stderr, &mut std::io::sink());
            buf
        })
    });

    let start = Instant::now();
    let finished = loop {
        match child.try_wait() {
            Ok(Some(_)) => break true,
            Ok(None) if start.elapsed() < timeout => {
                std::thread::sleep(Duration::from_millis(25));
            }
            _ => {
                let _ = child.kill();
                let _ = child.wait();
                break false;
            }
        }
    };
    let out_bytes = out_handle.and_then(|h| h.join().ok()).unwrap_or_default();
    let err_bytes = err_handle.and_then(|h| h.join().ok()).unwrap_or_default();
    if !finished {
        return None;
    }
    let mut combined = String::with_capacity(err_bytes.len() + out_bytes.len() + 1);
    combined.push_str(&String::from_utf8_lossy(&err_bytes));
    if !combined.is_empty() && !out_bytes.is_empty() {
        combined.push('\n');
    }
    combined.push_str(&String::from_utf8_lossy(&out_bytes));
    (!combined.trim().is_empty()).then_some(combined)
}

fn probe_java_version_subprocess(java_path: &Path) -> Option<(bool, bool, u32)> {
    let fname = java_path.file_name()?.to_string_lossy().to_ascii_lowercase();
    if !matches!(fname.as_str(), "javaw.exe" | "java.exe" | "javaw" | "java") {
        return None;
    }
    // `javaw.exe` n'émet rien sur stderr sous Windows : utiliser le binaire frère `java.exe` s'il existe.
    let cli_exe = match fname.as_str() {
        "javaw.exe" => java_path.with_file_name("java.exe"),
        "javaw" => java_path.with_file_name("java"),
        _ => java_path.to_path_buf(),
    };
    if !cli_exe.is_file() || is_unc_or_control_path(&cli_exe.to_string_lossy()) {
        return None;
    }
    let raw = run_command_capture_with_timeout(&cli_exe, &["-version"], JAVA_VERSION_PROBE_TIMEOUT, 8 * 1024)?;
    parse_java_version_output(&raw)
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Java8Probe {
    pub is_java8: bool,
    pub is_64bit: bool,
    pub update_version: u32,
    pub label: String,
}

#[inline]
fn parse_leading_u32(s: &str) -> Option<u32> {
    let end = s.bytes().take_while(u8::is_ascii_digit).count();
    (end > 0).then(|| s[..end].parse::<u32>().ok()).flatten()
}

/// Extrait le numéro d'update Java 8 à partir d'une chaîne de version ou de dossier
/// (ex: `"1.8.0_442"` -> `442`, `"jre-8.0.432.6-hotspot"` -> `432`, `"jdk8u412-b08-jre"` -> `412`, `"jre-legacy"` -> `51`).
pub fn parse_java8_update_number(raw: &str) -> Option<u32> {
    let low = raw.trim().trim_matches('"').to_ascii_lowercase();
    for marker in ["1.8.0_", "8.0."] {
        if let Some(u) = low
            .rfind(marker)
            .and_then(|idx| parse_leading_u32(&low[idx + marker.len()..]))
        {
            return Some(u);
        }
    }
    if let Some(u) = low
        .rmatch_indices("8u")
        .find_map(|(idx, _)| parse_leading_u32(&low[idx + 2..]))
    {
        return Some(u);
    }
    low.contains("jre-legacy").then_some(51)
}

/// Inspecte une installation Java à partir du chemin `.../bin/javaw.exe` (lecture `release` bornée +
/// repli `java -version` avec timeout strict si nécessaire).
pub fn probe_java8_executable(java_path: &Path) -> Java8Probe {
    let path_str = java_path.to_string_lossy();
    if path_str.trim().is_empty() || is_unc_or_control_path(&path_str) || !java_path.is_file() {
        return Java8Probe {
            is_java8: false,
            is_64bit: false,
            update_version: 0,
            label: "Java 8 non détecté".to_owned(),
        };
    }

    let path_low = path_str.to_ascii_lowercase();
    let jre_root = java_path.parent().and_then(|b| b.parent());

    let mut is_64 = !path_low.contains("program files (x86)") || path_low.contains("windows-x64");
    let mut update: Option<u32> = None;
    let mut is_j8 = false;
    let mut saw_release_java_version = false;

    if let Some(root) = jre_root {
        let release_file = root.join("release");
        if let Some(rel_text) = read_regular_file_head_lossy(&release_file, 16 * 1024) {
            for line in rel_text.lines() {
                if let Some(v) = line.strip_prefix("JAVA_VERSION=") {
                    saw_release_java_version = true;
                    let clean = v.trim().trim_matches('"');
                    if clean.starts_with("1.8") {
                        is_j8 = true;
                        update = parse_java8_update_number(clean).or(Some(0));
                    }
                } else if let Some(arch) = line.strip_prefix("OS_ARCH=") {
                    let clean = arch.trim().trim_matches('"').to_ascii_lowercase();
                    is_64 = clean.contains("64");
                }
            }
        }
    }

    if !saw_release_java_version && update.is_none() {
        if let Some(u) = parse_java8_update_number(&path_str) {
            is_j8 = true;
            update = Some(u);
        } else if path_low.contains("temurin-jre8") {
            is_j8 = true;
            update = Some(440);
            is_64 = true;
        } else if let Some((sub_j8, sub_64, sub_upd)) = probe_java_version_subprocess(java_path) {
            is_j8 = sub_j8;
            is_64 = sub_64;
            if sub_j8 {
                update = Some(sub_upd);
            }
        }
    }

    let upd = update.unwrap_or(0);
    let arch_tag = if is_64 { "64-bit" } else { "32-bit" };
    let label = if is_j8 && !is_64 {
        if upd > 0 {
            format!("Java 8u{upd} ({arch_tag} — 64-bit requis)")
        } else {
            format!("Java 8 ({arch_tag} — 64-bit requis)")
        }
    } else if is_j8 && upd >= 250 {
        format!("Java 8u{upd} récent ({arch_tag})")
    } else if is_j8 && upd > 0 {
        format!("Java 8u{upd} ancien (mise à jour conseillée)")
    } else if is_j8 {
        format!("Java 8 ({arch_tag})")
    } else {
        "Java personnalisé".to_owned()
    };

    Java8Probe {
        is_java8: is_j8,
        is_64bit: is_64,
        update_version: upd,
        label,
    }
}

pub fn managed_temurin_jre8_dir() -> PathBuf {
    app_storage_dir().join("runtimes").join("temurin-jre8")
}

pub fn find_javaw_inside_dir(root: &Path) -> Option<PathBuf> {
    if !std::fs::symlink_metadata(root).is_ok_and(|m| m.file_type().is_dir()) {
        return None;
    }
    let direct = root.join("bin").join("javaw.exe");
    if is_confined_regular_file(root, &direct) {
        return Some(direct);
    }
    let entries = std::fs::read_dir(root).ok()?;
    for entry in entries.flatten() {
        if !entry.file_type().is_ok_and(|t| t.is_dir()) {
            continue;
        }
        let p = entry.path();
        let nested = p.join("bin").join("javaw.exe");
        if is_confined_regular_file(root, &nested) {
            return Some(nested);
        }
        let nested_jre = p.join("jre").join("bin").join("javaw.exe");
        if is_confined_regular_file(root, &nested_jre) {
            return Some(nested_jre);
        }
    }
    None
}

#[derive(Deserialize)]
struct GhReleaseSimple {
    #[serde(default)]
    tag_name: String,
    #[serde(default)]
    assets: Vec<GhAssetSimple>,
}

#[derive(Deserialize)]
struct GhAssetSimple {
    name: String,
    url: String,
    browser_download_url: String,
    #[serde(default)]
    size: u64,
}

fn verify_file_sha256_or_remove(
    path: &Path,
    expected_sha256: &str,
    on_mismatch: impl FnOnce(&str) -> String,
) -> Result<(), String> {
    let got_sha = sha256_file_hex(path).inspect_err(|_| {
        let _ = std::fs::remove_file(path);
    })?;
    if !got_sha.eq_ignore_ascii_case(expected_sha256) {
        let _ = std::fs::remove_file(path);
        return Err(on_mismatch(&got_sha));
    }
    Ok(())
}

fn needs_file_sync(src: &Path, dst: &Path) -> bool {
    match (std::fs::symlink_metadata(src), std::fs::symlink_metadata(dst)) {
        (Ok(sm), Ok(dm)) => !dm.file_type().is_file() || sm.len() != dm.len(),
        (Ok(sm), Err(_)) => sm.file_type().is_file(),
        _ => false,
    }
}

fn stream_download_to_file(
    no_redirect_agent: &ureq::Agent,
    api_url: Option<&str>,
    browser_url: &str,
    dest: &Path,
    mut on_progress: impl FnMut(u8),
) -> Result<(), String> {
    let resp = open_trusted_github_asset_stream(no_redirect_agent, api_url, browser_url, USER_AGENT)?;

    let total = resp
        .header("Content-Length")
        .and_then(|s| s.parse::<u64>().ok())
        .unwrap_or(0);
    if total > MAX_RUNTIME_DOWNLOAD_BYTES {
        return Err("Archive distante refusée : taille supérieure à la limite autorisée.".to_owned());
    }

    if let Some(parent) = dest.parent() {
        std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    }
    let tmp = unique_part_path(dest);
    let mut out = std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&tmp)
        .map_err(|e| format!("Création fichier temporaire: {e}"))?;
    let mut reader = resp.into_reader();
    let mut buf = [0u8; 65_536];
    let mut downloaded = 0u64;
    let mut last_pct = 0u8;

    let stream_res: Result<(), String> = (|| {
        loop {
            let n = reader
                .read(&mut buf)
                .map_err(|e| format!("Interruption téléchargement: {e}"))?;
            if n == 0 {
                break;
            }
            downloaded = downloaded.saturating_add(n as u64);
            if downloaded > MAX_RUNTIME_DOWNLOAD_BYTES {
                return Err("Téléchargement interrompu : taille maximale autorisée dépassée.".to_owned());
            }
            out.write_all(&buf[..n])
                .map_err(|e| format!("Écriture disque: {e}"))?;
            if let Some(pct) = downloaded
                .saturating_mul(100)
                .checked_div(total)
                .map(|p| p.min(99) as u8)
            {
                if pct >= last_pct.saturating_add(10) {
                    last_pct = pct;
                    on_progress(pct);
                }
            }
        }
        out.flush().map_err(|e| e.to_string())?;
        Ok(())
    })();

    drop(out);
    if let Err(e) = stream_res {
        let _ = std::fs::remove_file(&tmp);
        return Err(e);
    }

    if downloaded == 0 || (total > 0 && downloaded != total) {
        let _ = std::fs::remove_file(&tmp);
        return Err(format!(
            "Téléchargement incomplet ({downloaded} octets reçus sur {total} attendus)."
        ));
    }

    replace_file_atomic(&tmp, dest).map_err(|e| format!("Validation archive téléchargée: {e}"))
}

fn extract_zip_to_dir(zip_path: &Path, target_dir: &Path) -> Result<(), String> {
    extract_zip_bounded(
        zip_path,
        target_dir,
        MAX_ZIP_ENTRIES,
        MAX_ZIP_ENTRY_BYTES,
        MAX_ZIP_TOTAL_BYTES,
    )
}

/// Télécharge et installe automatiquement la dernière version d'Eclipse Temurin JRE 8 x64 Windows (`8u400+`)
/// dans `%APPDATA%\.PureFPS\runtimes\temurin-jre8\`.
pub fn install_temurin_jre8(proxy: &EventLoopProxy<AppEvent>) -> Result<(String, String), String> {
    let install_root = managed_temurin_jre8_dir();
    if let Some(existing_javaw) = find_javaw_inside_dir(&install_root) {
        let probe = probe_java8_executable(&existing_javaw);
        if probe.is_java8 && probe.is_64bit && probe.update_version >= 300 {
            return Ok((existing_javaw.to_string_lossy().to_string(), probe.label));
        }
    }

    let no_redirect = build_no_redirect_agent(12, 120, 12)?;
    let _ = proxy.send_event(AppEvent::LogLine(
        "[Java 8] Recherche de la dernière version Eclipse Temurin JRE 8 x64...".to_owned(),
    ));

    let api_url = "https://api.github.com/repos/adoptium/temurin8-binaries/releases/latest";
    let rel: GhReleaseSimple = fetch_trusted_github_api_get(
        &no_redirect,
        api_url,
        "application/vnd.github+json",
        USER_AGENT,
    )
    .map_err(|e| match e {
        GhApiError::Status(code) => format!("Impossible de joindre Adoptium GitHub Releases (HTTP {code})."),
        GhApiError::Other(msg) => format!("Impossible de joindre Adoptium GitHub Releases: {msg}"),
    })?
    .into_json()
    .map_err(|e| format!("Réponse Adoptium illisible: {e}"))?;

    let asset = rel
        .assets
        .iter()
        .find(|a| {
            let low = a.name.to_ascii_lowercase();
            low.starts_with("openjdk8u-jre_x64_windows_hotspot_") && low.ends_with(".zip")
        })
        .ok_or_else(|| "Archive Windows x64 JRE 8 introuvable dans la release Adoptium.".to_owned())?;

    let expected_sha256_name = format!("{}.sha256.txt", asset.name);
    let sha_asset = rel
        .assets
        .iter()
        .find(|a| a.name.eq_ignore_ascii_case(&expected_sha256_name))
        .ok_or_else(|| {
            format!(
                "Installation Eclipse Temurin JRE 8 refusée : fichier '{expected_sha256_name}' absent de la release Adoptium."
            )
        })?;
    let raw_sha = fetch_trusted_text_asset(
        &no_redirect,
        Some(sha_asset.url.as_str()),
        &sha_asset.browser_download_url,
        USER_AGENT,
        MAX_CHECKSUM_TEXT_BYTES,
        "des empreintes SHA-256",
    )
    .map_err(|e| format!("Impossible de récupérer l'empreinte SHA-256 Adoptium : {e}"))?;
    let parsed_sha = parse_sha256sums(&raw_sha);
    let expected_sha256 = parsed_sha
        .get(&asset.name.to_ascii_lowercase())
        .cloned()
        .or_else(|| {
            if parsed_sha.len() == 1 {
                parsed_sha.values().next().cloned()
            } else {
                None
            }
        })
        .filter(|h| is_hex_of_len(h, 64))
        .ok_or_else(|| {
            "Installation Eclipse Temurin JRE 8 refusée : empreinte SHA-256 Adoptium invalide."
                .to_owned()
        })?;

    let runtimes_dir = app_storage_dir().join("runtimes");
    let zip_dest = runtimes_dir.join("temurin8-win-x64.zip");

    let _ = proxy.send_event(AppEvent::LogLine(format!(
        "[Java 8] Téléchargement de {} ({} Mo)...",
        asset.name,
        asset.size / (1024 * 1024)
    )));

    stream_download_to_file(
        &no_redirect,
        None,
        &asset.browser_download_url,
        &zip_dest,
        |pct| {
            let _ = proxy.send_event(AppEvent::LogLine(format!(
                "[Java 8] Téléchargement Temurin JRE 8 : {pct}%..."
            )));
        },
    )?;

    verify_file_sha256_or_remove(&zip_dest, &expected_sha256, |_| {
        "Intégrité SHA-256 invalide pour l'archive Eclipse Temurin JRE 8.".to_owned()
    })?;

    let _ = proxy.send_event(AppEvent::LogLine(
        "[Java 8] Extraction du runtime Temurin Java 8 64-bit...".to_owned(),
    ));
    let staging_root = runtimes_dir.join("temurin-jre8-staging");
    remove_path_no_follow(&staging_root);
    let extract_res = extract_zip_to_dir(&zip_dest, &staging_root);
    let _ = std::fs::remove_file(&zip_dest);
    if let Err(e) = extract_res {
        remove_path_no_follow(&staging_root);
        return Err(e);
    }

    let Some(staged_javaw) = find_javaw_inside_dir(&staging_root) else {
        remove_path_no_follow(&staging_root);
        return Err("javaw.exe introuvable après extraction de Temurin JRE 8.".to_owned());
    };
    let staged_probe = probe_java8_executable(&staged_javaw);
    if !staged_probe.is_java8 || !staged_probe.is_64bit {
        remove_path_no_follow(&staging_root);
        return Err(format!(
            "Archive Temurin JRE 8 rejetée : runtime inattendu ({}).",
            staged_probe.label
        ));
    }

    let backup_root = runtimes_dir.join("temurin-jre8-backup");
    remove_path_no_follow(&backup_root);
    let had_existing = std::fs::symlink_metadata(&install_root).is_ok();
    if had_existing {
        if let Err(e) = std::fs::rename(&install_root, &backup_root) {
            remove_path_no_follow(&staging_root);
            return Err(format!(
                "Impossible de remplacer le dossier Temurin JRE 8 existant : {e}"
            ));
        }
    }
    if let Err(e) = std::fs::rename(&staging_root, &install_root) {
        if had_existing {
            let _ = std::fs::rename(&backup_root, &install_root);
        }
        remove_path_no_follow(&staging_root);
        return Err(format!(
            "Finalisation de l'installation Temurin JRE 8 impossible : {e}"
        ));
    }
    if had_existing {
        remove_path_no_follow(&backup_root);
    }

    let javaw = find_javaw_inside_dir(&install_root)
        .ok_or_else(|| "javaw.exe introuvable après installation de Temurin JRE 8.".to_owned())?;
    let probe = probe_java8_executable(&javaw);
    let _ = proxy.send_event(AppEvent::LogLine(format!(
        "[Java 8] {} installé avec succès ({}).",
        probe.label, rel.tag_name
    )));
    Ok((javaw.to_string_lossy().to_string(), probe.label))
}

/// Résout le dossier `.minecraft` actif (partagé entre les moteurs OpenGL et Vulkan Bêta
/// afin que les Resource Packs, mondes, serveurs et réglages restent toujours présents).
pub fn resolve_active_game_dir(prefs: &LauncherPrefs) -> String {
    if prefs.game_dir.trim().is_empty() {
        app_storage_dir().to_string_lossy().into_owned()
    } else {
        prefs.game_dir.clone()
    }
}

fn copy_dir_recursive(src: &Path, dst: &Path) -> std::io::Result<()> {
    copy_dir_recursive_depth(src, dst, 0)
}

fn copy_dir_recursive_depth(src: &Path, dst: &Path, depth: usize) -> std::io::Result<()> {
    if depth >= MAX_RUNTIME_DIR_DEPTH {
        return Err(std::io::Error::other(
            "Profondeur maximale de copie de dossier runtime dépassée",
        ));
    }
    if std::fs::symlink_metadata(dst).is_ok_and(|m| m.file_type().is_symlink()) {
        return Err(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "Destination de copie runtime est un lien symbolique",
        ));
    }
    std::fs::create_dir_all(dst)?;
    for entry in std::fs::read_dir(src)? {
        let entry = entry?;
        let ty = entry.file_type()?;
        if ty.is_symlink() {
            continue;
        }
        let dst_path = dst.join(entry.file_name());
        if ty.is_dir() {
            copy_dir_recursive_depth(&entry.path(), &dst_path, depth + 1)?;
        } else if ty.is_file() {
            copy_file_atomic(&entry.path(), &dst_path)?;
        }
    }
    Ok(())
}

/// Vérifie et prépare les sous-dossiers requis (`config`, `mods`, `resourcepacks`, `shaderpacks`)
/// dans le répertoire `.minecraft` actif.
pub fn ensure_vulkan_instance_initialized(prefs: &LauncherPrefs) -> Result<String, String> {
    let game_dir_str = resolve_active_game_dir(prefs);
    let game_dir = Path::new(&game_dir_str);
    if has_parent_dir_or_unsafe(game_dir) {
        return Err("Chemin du dossier de jeu Minecraft invalide ou non sécurisé.".to_owned());
    }
    if let Ok(meta) = std::fs::symlink_metadata(game_dir) {
        if !meta.file_type().is_dir() {
            return Err(
                "Le dossier de jeu Minecraft doit être un répertoire réel (lien symbolique refusé)."
                    .to_owned(),
            );
        }
    }

    for sub in ["config", "mods", "resourcepacks", "shaderpacks"] {
        let sub_path = game_dir.join(sub);
        if let Ok(meta) = std::fs::symlink_metadata(&sub_path) {
            if !meta.file_type().is_dir() {
                return Err(format!(
                    "Sous-dossier Minecraft '{sub}' invalide (lien symbolique ou fichier non-dossier refusé)."
                ));
            }
        }
        std::fs::create_dir_all(&sub_path)
            .map_err(|e| format!("Création dossier Minecraft ({sub}) : {e}"))?;
    }

    Ok(game_dir_str)
}

fn vulkan_zink_cache_dir() -> PathBuf {
    app_storage_dir().join("runtimes").join("vulkan-zink")
}

fn has_valid_vulkan_zink_bundle(dir: &Path) -> bool {
    std::fs::symlink_metadata(dir.join(VULKAN_CORE_DLL))
        .map(|m| m.file_type().is_file() && m.len() > 65_536 && m.len() <= MAX_ZIP_ENTRY_BYTES)
        .unwrap_or(false)
}

fn find_dll_recursively(root: &Path, dll_name: &str) -> Option<PathBuf> {
    find_dll_recursively_depth(root, dll_name, 0)
}

fn find_dll_recursively_depth(root: &Path, dll_name: &str, depth: usize) -> Option<PathBuf> {
    if depth >= MAX_RUNTIME_DIR_DEPTH {
        return None;
    }
    let direct = root.join(dll_name);
    if is_regular_file(&direct) {
        return Some(direct);
    }
    let x64_dir = root.join("x64");
    if std::fs::symlink_metadata(&x64_dir).is_ok_and(|m| m.file_type().is_dir()) {
        let x64_sub = x64_dir.join(dll_name);
        if is_regular_file(&x64_sub) {
            return Some(x64_sub);
        }
    }
    let entries = std::fs::read_dir(root).ok()?;
    for entry in entries.flatten() {
        let Ok(ty) = entry.file_type() else {
            continue;
        };
        if ty.is_symlink() {
            continue;
        }
        let p = entry.path();
        if ty.is_file()
            && entry
                .file_name()
                .to_string_lossy()
                .eq_ignore_ascii_case(dll_name)
        {
            return Some(p);
        }
        if ty.is_dir() {
            if let Some(hit) = find_dll_recursively_depth(&p, dll_name, depth + 1) {
                return Some(hit);
            }
        }
    }
    None
}

fn copy_zink_dlls_from_staging(staging: &Path, cache_dir: &Path) -> Result<(), String> {
    let core_found = find_dll_recursively(staging, VULKAN_CORE_DLL).ok_or_else(|| {
        format!(
            "Bibliothèque Vulkan '{VULKAN_CORE_DLL}' absente de {VULKAN_ZINK_ASSET_NAME}."
        )
    })?;
    copy_file_atomic(&core_found, &cache_dir.join(VULKAN_CORE_DLL))
        .map_err(|e| format!("Installation '{VULKAN_CORE_DLL}' impossible : {e}"))?;

    for opt_dll in VULKAN_OPTIONAL_COMPANION_DLLS {
        if let Some(found) = find_dll_recursively(staging, opt_dll) {
            let _ = copy_file_atomic(&found, &cache_dir.join(opt_dll));
        }
    }
    Ok(())
}

fn ensure_vulkan_zink_dlls_downloaded(
    prefs: &LauncherPrefs,
    proxy: &EventLoopProxy<AppEvent>,
) -> Result<PathBuf, String> {
    let cache_dir = vulkan_zink_cache_dir();
    if has_valid_vulkan_zink_bundle(&cache_dir) {
        return Ok(cache_dir);
    }
    std::fs::create_dir_all(&cache_dir).map_err(|e| e.to_string())?;

    // 1. Recherche locale sécurisée (dossier updates/ uniquement en Release ; exe_dir autorisé uniquement en Debug)
    //    Chaque archive locale doit passer le contrôle d'empreinte SHA-256 épinglée avant extraction.
    #[cfg_attr(not(debug_assertions), allow(unused_mut))]
    let mut local_candidates = vec![app_storage_dir().join("updates").join(VULKAN_ZINK_ASSET_NAME)];
    #[cfg(debug_assertions)]
    if let Ok(exe) = std::env::current_exe() {
        if let Some(dir) = exe.parent() {
            local_candidates.push(dir.join(VULKAN_ZINK_ASSET_NAME));
        }
    }
    for cand in local_candidates {
        if is_regular_file(&cand) {
            let valid_local_sha = sha256_file_hex(&cand)
                .is_ok_and(|got| got.eq_ignore_ascii_case(PINNED_ZINK_ZIP_SHA256));
            if !valid_local_sha {
                continue;
            }
            let staging = cache_dir.join("staging");
            remove_path_no_follow(&staging);
            if extract_zip_to_dir(&cand, &staging).is_ok() {
                let _ = copy_zink_dlls_from_staging(&staging, &cache_dir);
            }
            remove_path_no_follow(&staging);
            if has_valid_vulkan_zink_bundle(&cache_dir) {
                return Ok(cache_dir);
            }
        }
    }

    // 2. Téléchargement depuis la GitHub Release officielle publique du dépôt MashClient (sans aucun jeton)
    let repo = sanitize_repo(&prefs.github_repo)?;
    let no_redirect = build_no_redirect_agent(12, 120, 12)?;

    let _ = proxy.send_event(AppEvent::LogLine(
        "[Vulkan Bêta] Téléchargement de la couche Vulkan Zink (Mesa3D x64)...".to_owned(),
    ));

    let latest_api = format!("https://api.github.com/repos/{repo}/releases/latest");
    let mut api_asset_url: Option<String> = None;
    let mut browser_url = format!(
        "https://github.com/{repo}/releases/latest/download/{VULKAN_ZINK_ASSET_NAME}"
    );
    let mut expected_sha256: Option<String> = None;

    if let Ok(resp) = fetch_trusted_github_api_get(
        &no_redirect,
        &latest_api,
        "application/vnd.github+json",
        USER_AGENT,
    ) {
        if let Ok(rel) = resp.into_json::<GhReleaseSimple>() {
            if let Some(a) = rel
                .assets
                .iter()
                .find(|a| a.name.eq_ignore_ascii_case(VULKAN_ZINK_ASSET_NAME))
            {
                api_asset_url = Some(a.url.clone());
                browser_url = a.browser_download_url.clone();
            }
            if let Some(sum_asset) = rel
                .assets
                .iter()
                .find(|a| a.name.eq_ignore_ascii_case("SHA256SUMS.txt"))
            {
                if let Ok(raw_sums) = fetch_trusted_text_asset(
                    &no_redirect,
                    Some(sum_asset.url.as_str()),
                    &sum_asset.browser_download_url,
                    USER_AGENT,
                    MAX_CHECKSUM_TEXT_BYTES,
                    "des empreintes SHA-256",
                ) {
                    let parsed = parse_sha256sums(&raw_sums);
                    expected_sha256 = parsed
                        .get(&VULKAN_ZINK_ASSET_NAME.to_ascii_lowercase())
                        .filter(|h| is_hex_of_len(h, 64))
                        .cloned();
                }
            }
        }
    }

    // Repli fail-closed sur l'empreinte SHA-256 épinglée à la compilation si l'API GitHub est limitée (60 req/h)
    let want_sha = expected_sha256.unwrap_or_else(|| PINNED_ZINK_ZIP_SHA256.to_owned());

    let zip_dest = cache_dir.join(VULKAN_ZINK_ASSET_NAME);
    stream_download_to_file(
        &no_redirect,
        api_asset_url.as_deref(),
        &browser_url,
        &zip_dest,
        |pct| {
            let _ = proxy.send_event(AppEvent::LogLine(format!(
                "[Vulkan Bêta] Téléchargement du traducteur Vulkan Zink : {pct}%..."
            )));
        },
    )
    .map_err(|e| {
        format!(
            "Impossible de télécharger le module Vulkan Bêta ({VULKAN_ZINK_ASSET_NAME}) depuis {repo} : {e}"
        )
    })?;

    verify_file_sha256_or_remove(&zip_dest, &want_sha, |got_sha| {
        format!(
            "Intégrité SHA-256 invalide pour {VULKAN_ZINK_ASSET_NAME} (attendu {want_sha}, reçu {got_sha})."
        )
    })?;

    let staging = cache_dir.join("staging");
    remove_path_no_follow(&staging);
    let extract_res = extract_zip_to_dir(&zip_dest, &staging);
    let _ = std::fs::remove_file(&zip_dest);
    if let Err(e) = extract_res {
        remove_path_no_follow(&staging);
        return Err(e);
    }

    let copy_res = copy_zink_dlls_from_staging(&staging, &cache_dir);
    remove_path_no_follow(&staging);
    copy_res?;

    let _ = proxy.send_event(AppEvent::LogLine(
        "[Vulkan Bêta] Pilote Mesa3D Zink (OpenGL -> Vulkan) prêt.".to_owned(),
    ));
    Ok(cache_dir)
}

fn mirror_directory_fast(src: &Path, dst: &Path) -> Result<(), String> {
    if std::fs::symlink_metadata(dst).is_ok_and(|m| m.file_type().is_dir()) {
        return Ok(());
    }
    // Copie native directe sans invoquer cmd.exe /C mklink (élimine tout risque d'injection de commande shell)
    copy_dir_recursive(src, dst)
        .map_err(|e| format!("Copie du dossier runtime '{}' impossible : {e}", src.display()))
}

/// Prépare un JRE Java 8 dédié et isolé (`%APPDATA%\.PureFPS\runtimes\vulkan-jre8\bin\javaw.exe`)
/// équipé de la redirection DotLocal Windows (`javaw.exe.local`) et des DLL Mesa3D Zink afin que
/// **seule** l'instance `1.8.9 PureFPS Vulkan` utilise Vulkan sans jamais toucher à l'instance OpenGL normale.
pub fn prepare_isolated_vulkan_jre(
    base_java_path: &Path,
    prefs: &LauncherPrefs,
    proxy: &EventLoopProxy<AppEvent>,
) -> Result<PathBuf, String> {
    if has_parent_dir_or_unsafe(base_java_path) {
        return Err("Chemin Java 8 invalide ou non sécurisé.".to_owned());
    }
    let java_fname = base_java_path
        .file_name()
        .map(|n| n.to_string_lossy().to_ascii_lowercase())
        .unwrap_or_default();
    if !matches!(java_fname.as_str(), "javaw.exe" | "java.exe" | "javaw" | "java") {
        return Err("Exécutable Java 8 invalide.".to_owned());
    }
    if !base_java_path.is_file() {
        return Err(format!(
            "Exécutable Java 8 introuvable ({}) — installez Java 8 récent dans Paramètres.",
            base_java_path.display()
        ));
    }
    let bin_dir = base_java_path
        .parent()
        .ok_or_else(|| "Dossier bin/ Java 8 invalide.".to_owned())?;
    let base_root = bin_dir
        .parent()
        .ok_or_else(|| "Racine JRE Java 8 invalide.".to_owned())?;

    // Si base_root est un JDK contenant un sous-dossier `jre/`, on cible directement la racine JRE
    let effective_jre_root = if base_root.join("lib").join("rt.jar").is_file() {
        base_root.to_path_buf()
    } else if base_root.join("jre").join("lib").join("rt.jar").is_file() {
        base_root.join("jre")
    } else {
        base_root.to_path_buf()
    };

    let zink_dir = ensure_vulkan_zink_dlls_downloaded(prefs, proxy)?;
    let vk_jre_root = app_storage_dir().join("runtimes").join("vulkan-jre8");
    let stamp_path = vk_jre_root.join(".source_jre.txt");
    let expected_stamp = effective_jre_root.to_string_lossy().to_string();
    let current_stamp = read_regular_file_head_lossy(&stamp_path, 4 * 1024).unwrap_or_default();

    let vk_bin = vk_jre_root.join("bin");
    let vk_javaw = vk_bin.join("javaw.exe");
    let vk_rt_jar = vk_jre_root.join("lib").join("rt.jar");
    let vk_cacerts = vk_jre_root.join("lib").join("security").join("cacerts");

    if current_stamp.trim() != expected_stamp.trim()
        || !is_regular_file(&vk_javaw)
        || !is_regular_file(&vk_rt_jar)
        || !is_regular_file(&vk_cacerts)
    {
        let _ = proxy.send_event(AppEvent::LogLine(
            "[Vulkan Bêta] Préparation de l'environnement Java 8 isolé Vulkan...".to_owned(),
        ));
        if let Ok(meta) = std::fs::symlink_metadata(&vk_jre_root) {
            if meta.file_type().is_symlink() {
                let _ = std::fs::remove_file(&vk_jre_root);
            } else {
                // Retire proprement toute jonction `lib` avant nettoyage pour ne jamais toucher au JRE source
                let vk_lib = vk_jre_root.join("lib");
                if std::fs::symlink_metadata(&vk_lib).is_ok() {
                    let _ = std::fs::remove_dir(&vk_lib);
                }
                if let Err(e) = std::fs::remove_dir_all(&vk_jre_root) {
                    return Err(format!(
                        "Impossible de réinitialiser le JRE Vulkan isolé (fermez toute instance Minecraft ouverte) : {e}"
                    ));
                }
            }
        }
        std::fs::create_dir_all(&vk_bin).map_err(|e| e.to_string())?;

        copy_dir_recursive(&effective_jre_root.join("bin"), &vk_bin)
            .map_err(|e| format!("Copie bin/ JRE Vulkan : {e}"))?;
        mirror_directory_fast(&effective_jre_root.join("lib"), &vk_jre_root.join("lib"))?;

        let rel_src = effective_jre_root.join("release");
        if is_regular_file(&rel_src) {
            let _ = copy_file_atomic(&rel_src, &vk_jre_root.join("release"));
        }
        let _ = write_text_atomic(&stamp_path, &expected_stamp, false);
    }

    // Active la redirection DotLocal Windows (`javaw.exe.local`) pour contourner KnownDLLs\opengl32.dll
    for dotlocal in ["javaw.exe.local", "java.exe.local"] {
        let dl_path = vk_bin.join(dotlocal);
        if !is_regular_file(&dl_path) {
            write_bytes_atomic(&dl_path, b"", false)
                .map_err(|e| format!("Création {dotlocal} : {e}"))?;
        }
    }

    deploy_vulkan_zink_to_target_dir(&zink_dir, &vk_bin)?;

    Ok(vk_javaw)
}

pub fn patch_opengl32_dll_references_in_place(buf: &mut [u8]) -> usize {
    const TARGET: &[u8; 13] = b"opengl32.dll\0";
    const REPL: &[u8; 13] = b"zinkgl32.dll\0";
    if buf.len() < REPL.len() {
        return 0;
    }
    let mut count = 0usize;
    let mut i = 0usize;
    let limit = buf.len() - REPL.len();
    while i <= limit {
        if buf[i + 12] == 0
            && (buf[i] | 0x20) == b'o'
            && buf[i..i + 12].eq_ignore_ascii_case(&TARGET[..12])
        {
            buf[i..i + REPL.len()].copy_from_slice(REPL);
            count += 1;
            i += REPL.len();
        } else {
            i += 1;
        }
    }
    count
}

fn deploy_vulkan_zink_to_target_dir(zink_dir: &Path, target_dir: &Path) -> Result<PathBuf, String> {
    if has_parent_dir_or_unsafe(target_dir) {
        return Err("Dossier cible Vulkan invalide ou non sécurisé.".to_owned());
    }
    if let Ok(meta) = std::fs::symlink_metadata(target_dir) {
        if !meta.file_type().is_dir() {
            return Err("Dossier cible Vulkan invalide (lien symbolique refusé).".to_owned());
        }
    }
    std::fs::create_dir_all(target_dir).map_err(|e| e.to_string())?;
    for dll in std::iter::once(&VULKAN_CORE_DLL).chain(VULKAN_OPTIONAL_COMPANION_DLLS.iter()) {
        let src_dll = zink_dir.join(dll);
        if !is_regular_file(&src_dll) {
            if *dll == VULKAN_CORE_DLL {
                return Err(format!(
                    "Bibliothèque principale Vulkan '{VULKAN_CORE_DLL}' introuvable dans le cache Zink."
                ));
            }
            continue;
        }
        let dst_dll = target_dir.join(dll);
        if needs_file_sync(&src_dll, &dst_dll) {
            copy_file_atomic(&src_dll, &dst_dll)
                .map_err(|e| format!("Déploiement Vulkan '{dll}' : {e}"))?;
        }
    }

    // Génère zinkgl32.dll (hors Windows KnownDLLs) et patche lwjgl64.dll dans natives-1.8.9-vulkan
    let core_dst = target_dir.join(VULKAN_CORE_DLL);
    let alias_dst = target_dir.join("zinkgl32.dll");
    if needs_file_sync(&core_dst, &alias_dst) {
        let mut bytes = read_regular_file_bounded_bytes(&core_dst, MAX_ZIP_ENTRY_BYTES)
            .map_err(|e| format!("Lecture '{VULKAN_CORE_DLL}' pour zinkgl32.dll : {e}"))?;
        patch_opengl32_dll_references_in_place(&mut bytes);
        write_bytes_atomic(&alias_dst, &bytes, false)
            .map_err(|e| format!("Remplacement '{}': {e}", alias_dst.display()))?;
    }

    let lwjgl_dst = target_dir.join("lwjgl64.dll");
    if is_regular_file(&lwjgl_dst) && is_regular_file(&alias_dst) {
        if let Ok(mut lwjgl_bytes) =
            read_regular_file_bounded_bytes(&lwjgl_dst, MAX_LWJGL_DLL_BYTES)
        {
            if patch_opengl32_dll_references_in_place(&mut lwjgl_bytes) > 0 {
                write_bytes_atomic(&lwjgl_dst, &lwjgl_bytes, false)
                    .map_err(|e| format!("Remplacement '{}': {e}", lwjgl_dst.display()))?;
            }
        }
    }

    Ok(core_dst)
}

/// Copie `opengl32.dll` (Mesa3D Zink) et ses DLL compagnes directement dans le dossier `natives-1.8.9-vulkan`
/// à côté de `lwjgl64.dll` afin que `LoadLibraryExW(..., LOAD_WITH_ALTERED_SEARCH_PATH)` charge Zink
/// en priorité absolue au lieu de `C:\Windows\System32\opengl32.dll`.
pub fn deploy_vulkan_zink_dlls_to_dir(
    target_dir: &Path,
    prefs: &LauncherPrefs,
    proxy: &EventLoopProxy<AppEvent>,
) -> Result<PathBuf, String> {
    if has_parent_dir_or_unsafe(target_dir) {
        return Err("Dossier cible Vulkan invalide ou non sécurisé.".to_owned());
    }
    let zink_dir = ensure_vulkan_zink_dlls_downloaded(prefs, proxy)?;
    deploy_vulkan_zink_to_target_dir(&zink_dir, target_dir)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_java8_update_numbers() {
        assert_eq!(parse_java8_update_number("1.8.0_442"), Some(442));
        assert_eq!(
            parse_java8_update_number(r"C:\Program Files\Eclipse Adoptium\jre-8.0.432.6-hotspot\bin\javaw.exe"),
            Some(432)
        );
        assert_eq!(parse_java8_update_number("OpenJDK8U-jdk8u412-b08"), Some(412));
        assert_eq!(
            parse_java8_update_number(r"C:\Users\user8u1\runtimes\jdk8u442-b08-jre\bin\javaw.exe"),
            Some(442)
        );
        assert_eq!(
            parse_java8_update_number(r"C:\Minecraft\runtime\jre-legacy\bin\javaw.exe"),
            Some(51)
        );
    }

    #[test]
    fn test_probe_java8_distinguishes_32bit_and_java17() {
        let tmp = std::env::temp_dir().join("mashclient_java_probe_test");
        let _ = std::fs::remove_dir_all(&tmp);

        let j32_root = tmp.join("jre8u312_32");
        let j32_bin = j32_root.join("bin");
        std::fs::create_dir_all(&j32_bin).unwrap();
        let j32_exe = j32_bin.join("javaw.exe");
        std::fs::write(&j32_exe, b"MZ").unwrap();
        std::fs::write(
            j32_root.join("release"),
            "JAVA_VERSION=\"1.8.0_312\"\nOS_ARCH=\"x86\"\n",
        )
        .unwrap();
        let probe32 = probe_java8_executable(&j32_exe);
        assert!(probe32.is_java8);
        assert!(!probe32.is_64bit);
        assert!(probe32.label.contains("32-bit"));

        let j17_root = tmp.join("temurin-jre8-but-actually-17");
        let j17_bin = j17_root.join("bin");
        std::fs::create_dir_all(&j17_bin).unwrap();
        let j17_exe = j17_bin.join("javaw.exe");
        std::fs::write(&j17_exe, b"MZ").unwrap();
        std::fs::write(
            j17_root.join("release"),
            "JAVA_VERSION=\"17.0.10\"\nOS_ARCH=\"amd64\"\n",
        )
        .unwrap();
        let probe17 = probe_java8_executable(&j17_exe);
        assert!(!probe17.is_java8);

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_extract_zip_rejects_zip_slip() {
        let tmp = std::env::temp_dir().join("mashclient_zip_slip_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();

        let zip_path = tmp.join("evil.zip");
        {
            let f = File::create(&zip_path).unwrap();
            let mut z = zip::ZipWriter::new(f);
            let opts = zip::write::SimpleFileOptions::default();
            z.start_file("../escape.txt", opts).unwrap();
            z.write_all(b"pwned").unwrap();
            z.finish().unwrap();
        }
        let target = tmp.join("out");
        assert!(extract_zip_to_dir(&zip_path, &target).is_err());
        assert!(!tmp.join("escape.txt").exists());

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_vulkan_unified_standalone_game_dir() {
        let tmp = std::env::temp_dir().join("mashclient_vk_standalone_test");
        let _ = std::fs::remove_dir_all(&tmp);
        let base_mc = tmp.join(".minecraft");
        std::fs::create_dir_all(base_mc.join("config")).unwrap();
        std::fs::write(base_mc.join("options.txt"), "fov:0.5\n").unwrap();

        let mut prefs = LauncherPrefs {
            game_dir: base_mc.to_string_lossy().to_string(),
            instance_flavor: crate::config::InstanceFlavor::Standard,
            ..Default::default()
        };
        assert_eq!(resolve_active_game_dir(&prefs), prefs.game_dir);

        prefs.instance_flavor = crate::config::InstanceFlavor::VulkanBeta;
        let vk_dir = ensure_vulkan_instance_initialized(&prefs).unwrap();
        assert_eq!(vk_dir, prefs.game_dir);
        assert!(Path::new(&vk_dir).join("resourcepacks").is_dir());
        assert!(Path::new(&vk_dir).join("mods").is_dir());
        assert!(Path::new(&vk_dir).join("options.txt").is_file());

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_vulkan_zink_bundle_staging_and_validation() {
        let tmp = std::env::temp_dir().join("mashclient_vk_zink_bundle_test");
        let _ = std::fs::remove_dir_all(&tmp);
        let staging = tmp.join("staging");
        let cache = tmp.join("cache");
        std::fs::create_dir_all(&staging).unwrap();
        std::fs::create_dir_all(&cache).unwrap();

        assert!(!has_valid_vulkan_zink_bundle(&cache));
        let dummy_dll = vec![0x90u8; 80_000];
        std::fs::write(staging.join("opengl32.dll"), &dummy_dll).unwrap();

        copy_zink_dlls_from_staging(&staging, &cache).unwrap();
        assert!(has_valid_vulkan_zink_bundle(&cache));
        assert_eq!(std::fs::metadata(cache.join("opengl32.dll")).unwrap().len(), 80_000);

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_patch_opengl32_dll_references_in_place() {
        let mut sample = b"prefix\0OPENGL32.dll\0middle\0opengl32.dll\0suffix".to_vec();
        let patched = patch_opengl32_dll_references_in_place(&mut sample);
        assert_eq!(patched, 2);
        assert_eq!(
            &sample[..],
            b"prefix\0zinkgl32.dll\0middle\0zinkgl32.dll\0suffix"
        );
    }

    #[test]
    fn test_parse_java_version_output_and_traversal_guards() {
        assert_eq!(
            parse_java_version_output(
                "openjdk version \"1.8.0_442\"\nOpenJDK 64-Bit Server VM (build 25.442-b06, mixed mode)\n"
            ),
            Some((true, true, 442))
        );
        assert_eq!(
            parse_java_version_output(
                "java version \"1.8.0_202\"\nJava HotSpot(TM) Client VM (build 25.202-b08, mixed mode)\n"
            ),
            Some((true, false, 202))
        );
        assert_eq!(
            parse_java_version_output(
                "openjdk version \"17.0.10\"\nOpenJDK 64-Bit Server VM\n"
            ),
            Some((false, true, 0))
        );

        let bad_prefs = LauncherPrefs {
            game_dir: "/tmp/safe/../escape".to_owned(),
            ..Default::default()
        };
        assert!(ensure_vulkan_instance_initialized(&bad_prefs).is_err());

        let unc_prefs = LauncherPrefs {
            game_dir: r"\\evil-host\share\mc".to_owned(),
            ..Default::default()
        };
        assert!(ensure_vulkan_instance_initialized(&unc_prefs).is_err());
    }

    #[cfg(unix)]
    #[test]
    fn test_find_javaw_rejects_symlink_escape_and_command_timeout() {
        let tmp = std::env::temp_dir().join("mashclient_runtimes_sec_test");
        let _ = std::fs::remove_dir_all(&tmp);
        let root = tmp.join("jre_root");
        let outside = tmp.join("outside");
        std::fs::create_dir_all(root.join("bin")).unwrap();
        std::fs::create_dir_all(&outside).unwrap();
        let target = outside.join("javaw.exe");
        std::fs::write(&target, b"MZ").unwrap();
        std::os::unix::fs::symlink(&target, root.join("bin").join("javaw.exe")).unwrap();

        assert_eq!(find_javaw_inside_dir(&root), None);

        // Verify hung subprocess is killed cleanly on timeout without hanging
        if let Some(sleep_bin) = [Path::new("/bin/sleep"), Path::new("/usr/bin/sleep")]
            .into_iter()
            .find(|p| p.is_file())
        {
            let start = Instant::now();
            let res = run_command_capture_with_timeout(
                sleep_bin,
                &["5"],
                Duration::from_millis(120),
                1024,
            );
            assert!(res.is_none());
            assert!(start.elapsed() < Duration::from_secs(2));
        }

        let _ = std::fs::remove_dir_all(&tmp);
    }
}

