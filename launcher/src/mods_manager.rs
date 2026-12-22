//! Gestionnaire des mods tiers (`.jar` / `.jar.disabled`) par instance (`1.8.9 PureFPS` ou `1.8.9 PureFPS Vulkan`) :
//! - Lecture des métadonnées Forge `mcmod.info` dans les archives `.jar`
//! - Importation de `.jar`, activation/désactivation instantanée et suppression sécurisée (protège `purefps-*.jar`)
//! - Diagnostic anti-crash croisant les rapports d'erreur Forge/JVM avec les mods tiers installés.

use crate::fs_utils::{
    cmp_ascii_ignore_case, copy_file_atomic, is_regular_file, starts_with_ci, strip_suffix_ci,
};
use serde::{Deserialize, Serialize};
use std::collections::BTreeSet;
use std::fs::File;
use std::io::Read;
use std::path::{Component, Path, PathBuf};

const MAX_MOD_JAR_BYTES: u64 = 256 * 1024 * 1024;
const MIN_MOD_JAR_BYTES: u64 = 22;
const MAX_MOD_JAR_ENTRIES: usize = 65_536;
const MAX_IMPORT_BATCH_FILES: usize = 512;
const MAX_CRASH_TEXT_LINES: usize = 10_000;
const MAX_COLLECTED_PACKAGES: usize = 256;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct InstalledModEntry {
    pub file_name: String,
    pub display_name: String,
    pub modid: Option<String>,
    pub version: Option<String>,
    pub enabled: bool,
    pub is_core: bool,
    pub size_kb: u64,
}

#[derive(Default)]
struct JarMetadata {
    modid: Option<String>,
    name: Option<String>,
    version: Option<String>,
    class_packages: BTreeSet<String>,
}

struct ModFileEntry {
    path: PathBuf,
    file_name: String,
    enabled: bool,
    size_kb: u64,
}

pub fn is_core_mashclient_jar(file_name: &str) -> bool {
    let trimmed = file_name.trim();
    let base = strip_suffix_ci(trimmed, ".disabled").unwrap_or(trimmed);
    strip_suffix_ci(base, ".jar").is_some()
        && (starts_with_ci(base, "purefps-")
            || starts_with_ci(base, "mashclient-")
            || starts_with_ci(base, "pureclient-")
            || base.eq_ignore_ascii_case("purefps.jar"))
}

fn is_windows_reserved_device_name(file_name: &str) -> bool {
    let first_part = file_name.split('.').next().unwrap_or("");
    matches!(
        first_part.to_ascii_uppercase().as_str(),
        "CON"
            | "PRN"
            | "AUX"
            | "NUL"
            | "COM1"
            | "COM2"
            | "COM3"
            | "COM4"
            | "COM5"
            | "COM6"
            | "COM7"
            | "COM8"
            | "COM9"
            | "LPT1"
            | "LPT2"
            | "LPT3"
            | "LPT4"
            | "LPT5"
            | "LPT6"
            | "LPT7"
            | "LPT8"
            | "LPT9"
    )
}

fn is_safe_single_filename(file_name: &str) -> bool {
    let has_forbidden = file_name.bytes().any(|b| {
        b < 0x20 || b == 0x7F || matches!(b, b'/' | b'\\' | b':' | b'<' | b'>' | b'"' | b'|' | b'?' | b'*')
    }) || file_name.chars().any(char::is_control);
    if file_name.is_empty()
        || file_name.len() > 255
        || file_name != file_name.trim()
        || file_name.contains("..")
        || has_forbidden
        || is_windows_reserved_device_name(file_name)
    {
        return false;
    }
    let mut comps = Path::new(file_name).components();
    if !matches!(comps.next(), Some(Component::Normal(_))) || comps.next().is_some() {
        return false;
    }
    let base = strip_suffix_ci(file_name, ".disabled").unwrap_or(file_name);
    strip_suffix_ci(base, ".jar").is_some_and(|stem| !stem.trim().is_empty())
}

fn validate_mutable_mod(file_name: &str, core_err: &str) -> Result<(), String> {
    if !is_safe_single_filename(file_name) {
        return Err("Nom de fichier mod invalide.".to_owned());
    }
    if is_core_mashclient_jar(file_name) {
        return Err(core_err.to_owned());
    }
    Ok(())
}

fn is_valid_jar_archive(path: &Path) -> bool {
    let Ok(meta) = std::fs::symlink_metadata(path) else {
        return false;
    };
    if !meta.file_type().is_file()
        || meta.len() < MIN_MOD_JAR_BYTES
        || meta.len() > MAX_MOD_JAR_BYTES
    {
        return false;
    }
    let Ok(mut file) = File::open(path) else { return false; };
    let mut magic = [0u8; 4];
    if file.read_exact(&mut magic).is_err() || &magic != b"PK\x03\x04" {
        return false;
    }
    let Ok(archive) = zip::ZipArchive::new(file) else {
        return false;
    };
    (1..=MAX_MOD_JAR_ENTRIES).contains(&archive.len())
}

fn resolve_confined_mod_file(mods_dir: &Path, file_name: &str) -> Result<PathBuf, String> {
    let dir_meta = std::fs::symlink_metadata(mods_dir)
        .map_err(|e| format!("Dossier mods invalide : {e}"))?;
    if !dir_meta.file_type().is_dir() {
        return Err("Dossier mods/ invalide (lien symbolique refusé par sécurité).".to_owned());
    }
    let target = mods_dir.join(file_name);
    let meta = std::fs::symlink_metadata(&target).map_err(|_| format!("Mod introuvable : {file_name}"))?;
    if !meta.file_type().is_file() {
        return Err("Opération refusée : seuls les fichiers réguliers dans mods/ sont autorisés.".to_owned());
    }
    let canon_dir = std::fs::canonicalize(mods_dir).map_err(|e| format!("Dossier mods invalide : {e}"))?;
    let canon_target = std::fs::canonicalize(&target).map_err(|e| format!("Chemin mod invalide : {e}"))?;
    if canon_target.parent() != Some(canon_dir.as_path()) {
        return Err("Chemin mod hors du dossier mods/ refusé par sécurité.".to_owned());
    }
    Ok(canon_target)
}

fn humanize_jar_stem(file_name: &str) -> String {
    let base = strip_suffix_ci(file_name, ".disabled").unwrap_or(file_name);
    strip_suffix_ci(base, ".jar").unwrap_or(base).replace('_', " ")
}

fn sanitize_mcmod_json(raw: &str) -> String {
    // Certains mods 1.8.9 anciens contiennent des retours à la ligne littéraux dans les chaînes JSON de `mcmod.info`
    raw.chars().map(|c| if matches!(c, '\r' | '\n' | '\t') { ' ' } else { c }).collect()
}

fn parse_mcmod_info_value(
    val: &serde_json::Value,
) -> Option<(Option<String>, Option<String>, Option<String>)> {
    let first_obj = if let Some(arr) = val.as_array() {
        arr.first()?.as_object()?
    } else {
        let obj = val.as_object()?;
        match obj.get("modList").and_then(serde_json::Value::as_array) {
            Some(list) => list.first()?.as_object()?,
            None => obj,
        }
    };

    let str_field = |k: &str| -> Option<String> {
        first_obj
            .get(k)
            .and_then(serde_json::Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty() && !s.starts_with("${"))
            .map(ToOwned::to_owned)
    };

    Some((str_field("modid"), str_field("name"), str_field("version")))
}

fn is_valid_java_pkg_segment(seg: &str) -> bool {
    !seg.is_empty()
        && seg.len() <= 64
        && seg
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_')
}

fn inspect_jar_archive(path: &Path, collect_packages: bool) -> JarMetadata {
    let mut meta = JarMetadata::default();
    let Ok(fmeta) = std::fs::symlink_metadata(path) else {
        return meta;
    };
    if !fmeta.file_type().is_file() || fmeta.len() > MAX_MOD_JAR_BYTES {
        return meta;
    }
    let Ok(file) = File::open(path) else { return meta; };
    let Ok(mut archive) = zip::ZipArchive::new(file) else { return meta; };

    if let Ok(mcmod) = archive.by_name("mcmod.info") {
        let mut raw_bytes = Vec::new();
        let _ = mcmod.take(131_072).read_to_end(&mut raw_bytes);
        let raw_cow = String::from_utf8_lossy(&raw_bytes);
        let raw = raw_cow.trim_start_matches('\u{FEFF}');
        let parsed = serde_json::from_str::<serde_json::Value>(raw)
            .or_else(|_| serde_json::from_str::<serde_json::Value>(&sanitize_mcmod_json(raw)));
        if let Ok(val) = parsed {
            if let Some((modid, name, version)) = parse_mcmod_info_value(&val) {
                meta.modid = modid;
                meta.name = name;
                meta.version = version;
            }
        }
    }

    if collect_packages {
        for i in 0..archive.len().min(4000) {
            if meta.class_packages.len() >= MAX_COLLECTED_PACKAGES {
                break;
            }
            let Ok(entry) = archive.by_index_raw(i) else { continue; };
            let name = entry.name();
            if !name.ends_with(".class") || name.contains('$') || name.starts_with("META-INF/") {
                continue;
            }
            let mut parts = name.split('/');
            let (Some(p0), Some(p1), Some(p2)) = (parts.next(), parts.next(), parts.next()) else {
                continue;
            };
            if !is_valid_java_pkg_segment(p0) || !is_valid_java_pkg_segment(p1) {
                continue;
            }
            let ignored = matches!(
                (p0, p1),
                ("java" | "sun" | "jdk" | "scala" | "kotlin", _)
                    | ("net", "minecraft" | "minecraftforge")
                    | ("cpw", "mods")
                    | ("org", "spongepowered" | "apache" | "lwjgl" | "objectweb" | "slf4j" | "json")
                    | ("com", "google" | "mojang" | "fasterxml" | "sun")
                    | ("io", "netty")
                    | ("dev", "purefps")
                    | ("javax", "annotation")
            );
            if !ignored {
                let has_p3 = parts.next().is_some();
                if has_p3 && !is_valid_java_pkg_segment(p2) {
                    continue;
                }
                let cap = p0.len() + p1.len() + 1 + if has_p3 { p2.len() + 1 } else { 0 };
                let mut pkg = String::with_capacity(cap);
                pkg.push_str(p0);
                pkg.push('.');
                pkg.push_str(p1);
                if has_p3 {
                    pkg.push('.');
                    pkg.push_str(p2);
                }
                meta.class_packages.insert(pkg);
            }
        }
    }

    meta
}

fn collect_mod_files(game_dir: &str, include_disabled: bool) -> Vec<ModFileEntry> {
    let mods_dir = Path::new(game_dir).join("mods");
    if !std::fs::symlink_metadata(&mods_dir).is_ok_and(|m| m.file_type().is_dir()) {
        return Vec::new();
    }
    let Ok(entries) = std::fs::read_dir(&mods_dir) else {
        return Vec::new();
    };

    let mut out = Vec::new();
    for entry in entries.flatten() {
        let Ok(ft) = entry.file_type() else {
            continue;
        };
        if !ft.is_file() {
            continue;
        }
        let file_name = entry.file_name().to_string_lossy().into_owned();
        if !is_safe_single_filename(&file_name) {
            continue;
        }
        let enabled = if strip_suffix_ci(&file_name, ".jar").is_some() {
            true
        } else if include_disabled && strip_suffix_ci(&file_name, ".jar.disabled").is_some() {
            false
        } else {
            continue;
        };
        let size_kb = if include_disabled {
            entry.metadata().map(|m| m.len().div_ceil(1024)).unwrap_or(0)
        } else {
            0
        };
        out.push(ModFileEntry {
            path: entry.path(),
            file_name,
            enabled,
            size_kb,
        });
    }
    out
}

pub fn list_installed_mods(game_dir: &str) -> Vec<InstalledModEntry> {
    let files = collect_mod_files(game_dir, true);
    let mut list = Vec::with_capacity(files.len());

    for mf in files {
        let is_core = is_core_mashclient_jar(&mf.file_name);
        let meta = inspect_jar_archive(&mf.path, false);

        let display_name = if is_core {
            "MashClient Core (PureFPS)".to_owned()
        } else {
            meta.name.unwrap_or_else(|| humanize_jar_stem(&mf.file_name))
        };

        let version = meta.version.or_else(|| {
            if is_core {
                crate::updater::extract_purefps_jar_semver(&mf.file_name)
                    .map(crate::updater::format_semver)
            } else {
                None
            }
        });

        list.push(InstalledModEntry {
            file_name: mf.file_name,
            display_name,
            modid: meta.modid,
            version,
            enabled: mf.enabled,
            is_core,
            size_kb: mf.size_kb,
        });
    }

    list.sort_by(|a, b| {
        b.is_core
            .cmp(&a.is_core)
            .then_with(|| cmp_ascii_ignore_case(&a.display_name, &b.display_name))
    });
    list
}

pub fn import_mod_jars(game_dir: &str, source_paths: &[PathBuf]) -> Result<usize, String> {
    if source_paths.len() > MAX_IMPORT_BATCH_FILES {
        return Err(format!(
            "Trop de fichiers sélectionnés à la fois (maximum {MAX_IMPORT_BATCH_FILES})."
        ));
    }
    let mods_dir = Path::new(game_dir).join("mods");
    if let Ok(meta) = std::fs::symlink_metadata(&mods_dir) {
        if !meta.file_type().is_dir() {
            return Err("Dossier mods/ invalide (lien symbolique refusé par sécurité).".to_owned());
        }
    }
    std::fs::create_dir_all(&mods_dir)
        .map_err(|e| format!("Création du dossier mods impossible: {e}"))?;
    let canon_mods_dir = std::fs::canonicalize(&mods_dir)
        .map_err(|e| format!("Dossier mods invalide : {e}"))?;

    let mut imported = 0usize;
    for src in source_paths {
        if !is_regular_file(src) {
            continue;
        }
        let Some(fname_os) = src.file_name() else {
            continue;
        };
        let fname = fname_os.to_string_lossy();
        if !is_safe_single_filename(&fname) || strip_suffix_ci(&fname, ".jar").is_none() {
            continue;
        }
        if is_core_mashclient_jar(&fname) {
            return Err(
                "Le moteur principal PureFPS est déjà géré automatiquement par MashClient."
                    .to_owned(),
            );
        }
        let Ok(src_meta) = std::fs::symlink_metadata(src) else {
            continue;
        };
        if src_meta.len() > MAX_MOD_JAR_BYTES {
            return Err(format!(
                "Le fichier '{fname}' dépasse la taille maximale autorisée ({} Mo).",
                MAX_MOD_JAR_BYTES / (1024 * 1024)
            ));
        }
        if !is_valid_jar_archive(src) {
            return Err(format!(
                "Le fichier '{fname}' n'est pas une archive JAR/ZIP valide."
            ));
        }
        let dst = canon_mods_dir.join(fname.as_ref());
        if dst.parent() != Some(canon_mods_dir.as_path()) {
            return Err("Chemin de destination hors du dossier mods/ refusé par sécurité.".to_owned());
        }
        if let Ok(dst_meta) = std::fs::symlink_metadata(&dst) {
            if !dst_meta.file_type().is_file() {
                return Err(format!(
                    "Impossible d'écraser '{fname}' dans mods/ : la cible n'est pas un fichier régulier."
                ));
            }
        }
        let same_file = match (std::fs::canonicalize(src), std::fs::canonicalize(&dst)) {
            (Ok(a), Ok(b)) => a == b,
            _ => src.as_path() == dst.as_path(),
        };
        if !same_file {
            copy_file_atomic(src, &dst)
                .map_err(|e| format!("Impossible de copier '{fname}' dans mods/ : {e}"))?;
        }
        imported += 1;
    }
    Ok(imported)
}

pub fn toggle_mod_file(game_dir: &str, file_name: &str) -> Result<(String, bool), String> {
    validate_mutable_mod(
        file_name,
        "Le moteur principal MashClient ne peut pas être désactivé ici.",
    )?;

    let mods_dir = Path::new(game_dir).join("mods");
    let src = resolve_confined_mod_file(&mods_dir, file_name)?;

    let (new_name, now_enabled) = if let Some(stripped) = strip_suffix_ci(file_name, ".disabled") {
        (stripped.to_owned(), true)
    } else {
        (format!("{file_name}.disabled"), false)
    };

    if !is_safe_single_filename(&new_name) {
        return Err("Nom de fichier cible invalide.".to_owned());
    }

    let dst = src.with_file_name(&new_name);
    if std::fs::symlink_metadata(&dst).is_ok() {
        return Err(format!(
            "Un fichier nommé '{new_name}' existe déjà dans mods/ (opération annulée par sécurité)."
        ));
    }
    std::fs::rename(&src, &dst)
        .map_err(|e| format!("Impossible de renommer '{file_name}' : {e}"))?;
    Ok((new_name, now_enabled))
}

pub fn delete_mod_file(game_dir: &str, file_name: &str) -> Result<(), String> {
    validate_mutable_mod(
        file_name,
        "Le moteur principal MashClient ne peut pas être supprimé.",
    )?;

    let mods_dir = Path::new(game_dir).join("mods");
    let raw_target = mods_dir.join(file_name);
    if std::fs::symlink_metadata(&raw_target).is_err() {
        return Ok(());
    }
    let safe_target = resolve_confined_mod_file(&mods_dir, file_name)?;
    std::fs::remove_file(&safe_target)
        .map_err(|e| format!("Impossible de supprimer '{file_name}' : {e}"))?;
    Ok(())
}

fn is_fml_errored_state_token(tok: &str) -> bool {
    tok.len() >= 2
        && tok.starts_with('U')
        && tok.ends_with('E')
        && tok
            .bytes()
            .all(|b| matches!(b, b'U' | b'C' | b'H' | b'I' | b'J' | b'A' | b'D' | b'L' | b'E'))
}

fn is_fml_errored_line(trimmed: &str) -> bool {
    if trimmed
        .split_whitespace()
        .next()
        .is_some_and(is_fml_errored_state_token)
    {
        return true;
    }
    trimmed.starts_with('|')
        && trimmed
            .split('|')
            .nth(1)
            .is_some_and(|col| is_fml_errored_state_token(col.trim()))
}

fn is_token_word_byte(b: u8) -> bool {
    b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-')
}

fn is_filename_word_byte(b: u8) -> bool {
    b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-' | b'.')
}

fn contains_delimited_by(
    haystack_low: &str,
    needle_low: &str,
    is_word: fn(u8) -> bool,
) -> bool {
    if needle_low.is_empty() {
        return false;
    }
    let bytes = haystack_low.as_bytes();
    let mut start = 0usize;
    while start < haystack_low.len() {
        let Some(rel) = haystack_low[start..].find(needle_low) else {
            break;
        };
        let pos = start + rel;
        let end = pos + needle_low.len();
        let left_ok = pos == 0 || !is_word(bytes[pos - 1]);
        let right_ok = end == bytes.len() || !is_word(bytes[end]);
        if left_ok && right_ok {
            return true;
        }
        start = pos + haystack_low[pos..].chars().next().map_or(1, char::len_utf8);
    }
    false
}

fn contains_delimited_token(haystack_low: &str, needle_low: &str) -> bool {
    contains_delimited_by(haystack_low, needle_low, is_token_word_byte)
}

fn contains_delimited_filename(haystack_low: &str, file_name_low: &str) -> bool {
    contains_delimited_by(haystack_low, file_name_low, is_filename_word_byte)
}

/// Analyse un rapport de crash ou journal Forge et identifie le fichier `.jar` tiers le plus probable
/// dans `<game_dir>/mods/` afin de proposer sa désactivation en 1 clic.
pub fn identify_suspected_crash_mod(game_dir: &str, crash_text: &str) -> Option<String> {
    if crash_text.trim().is_empty() {
        return None;
    }

    struct Candidate {
        file_name: String,
        file_name_low: String,
        modid_low: Option<String>,
        packages: BTreeSet<String>,
    }

    let mut candidates: Vec<Candidate> = collect_mod_files(game_dir, false)
        .into_iter()
        .filter(|mf| !is_core_mashclient_jar(&mf.file_name))
        .map(|mf| {
            let meta = inspect_jar_archive(&mf.path, true);
            let file_name_low = mf.file_name.to_ascii_lowercase();
            Candidate {
                file_name: mf.file_name,
                file_name_low,
                modid_low: meta.modid.map(|m| m.to_ascii_lowercase()),
                packages: meta.class_packages,
            }
        })
        .collect();

    if candidates.is_empty() {
        return None;
    }
    candidates.sort_by(|a, b| a.file_name.cmp(&b.file_name));

    // 1. Mention explicite Forge : `Caught exception from <modid>` ou état d'erreur FML (`UE`, `UCE`, `UCHE`, `UCHIE`, `UCHIJE`, `UCHIJAE`)
    for line in crash_text.lines().take(MAX_CRASH_TEXT_LINES) {
        let trimmed = line.trim();
        if let Some((_, rest)) = trimmed.split_once("Caught exception from ") {
            let blamed = rest
                .trim_start()
                .split(|c: char| c.is_whitespace() || matches!(c, '(' | ':'))
                .next()
                .unwrap_or("");
            if !blamed.is_empty() {
                if let Some(hit) = candidates.iter().find(|c| {
                    c.modid_low
                        .as_deref()
                        .is_some_and(|mid| mid.eq_ignore_ascii_case(blamed))
                }) {
                    return Some(hit.file_name.clone());
                }
            }
        }
        // Table FML 1.8.9 : `| UCHIE | brokenmod | 1.0 | BrokenMod.jar |` ou `UCHE\tbrokenmod{1.0} [BrokenMod] (BrokenMod.jar)`
        if is_fml_errored_line(trimmed) {
            let line_low = trimmed.to_ascii_lowercase();
            for c in &candidates {
                if contains_delimited_filename(&line_low, &c.file_name_low) {
                    return Some(c.file_name.clone());
                }
                if c.modid_low
                    .as_deref()
                    .is_some_and(|mid| mid.len() >= 3 && contains_delimited_token(&line_low, mid))
                {
                    return Some(c.file_name.clone());
                }
            }
        }
    }

    // 2. Correspondance directe dans la pile d'appels Java (`at com.example.mod.Class.method`)
    for line in crash_text.lines().take(MAX_CRASH_TEXT_LINES) {
        let trimmed = line.trim();
        let t = trimmed.strip_prefix("[STDERR] ").unwrap_or(trimmed).trim();
        let Some(frame) = t.strip_prefix("at ") else {
            continue;
        };
        for c in &candidates {
            if c.packages.iter().any(|pkg| {
                frame
                    .strip_prefix(pkg.as_str())
                    .is_some_and(|rest| rest.starts_with('.'))
            }) {
                return Some(c.file_name.clone());
            }
        }
    }

    // 3. Mention explicite du nom d'archive `.jar` sur une ligne d'erreur Mixin / CoreMod
    for line in crash_text.lines().take(MAX_CRASH_TEXT_LINES) {
        let line_low = line.to_ascii_lowercase();
        if line_low.contains("mixin")
            || line_low.contains("coremod")
            || line_low.contains("transformer")
        {
            if let Some(hit) = candidates
                .iter()
                .find(|c| contains_delimited_filename(&line_low, &c.file_name_low))
            {
                return Some(hit.file_name.clone());
            }
        }
    }

    None
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Write;

    fn write_dummy_mod_jar(
        path: &Path,
        modid: &str,
        name: &str,
        version: &str,
        class_entry: &str,
    ) {
        let f = File::create(path).unwrap();
        let mut zip = zip::ZipWriter::new(f);
        let opts = zip::write::SimpleFileOptions::default();
        zip.start_file("mcmod.info", opts).unwrap();
        write!(
            zip,
            r#"[{{"modid":"{modid}","name":"{name}","version":"{version}"}}]"#
        )
        .unwrap();
        zip.start_file(class_entry, opts).unwrap();
        zip.write_all(&[0xCA, 0xFE, 0xBA, 0xBE]).unwrap();
        zip.finish().unwrap();
    }

    #[test]
    fn test_mods_list_toggle_core_protection_and_crash_blame() {
        let tmp = std::env::temp_dir().join("mashclient_mods_mgr_test");
        let _ = std::fs::remove_dir_all(&tmp);
        let mods_dir = tmp.join("mods");
        std::fs::create_dir_all(&mods_dir).unwrap();
        let game_dir_str = tmp.to_string_lossy().to_string();

        write_dummy_mod_jar(
            &mods_dir.join("purefps-4.5.1.jar"),
            "purefps",
            "PureFPS",
            "4.5.1",
            "dev/purefps/PureFPSMod.class",
        );
        write_dummy_mod_jar(
            &mods_dir.join("BrokenOverlay-1.2.jar"),
            "brokenoverlay",
            "Broken Overlay",
            "1.2",
            "me/author/brokenoverlay/RenderHook.class",
        );

        let listed = list_installed_mods(&game_dir_str);
        assert_eq!(listed.len(), 2);
        assert!(listed[0].is_core);
        assert_eq!(listed[1].display_name, "Broken Overlay");
        assert!(listed[1].enabled);

        // Protection du mod core
        assert!(toggle_mod_file(&game_dir_str, "purefps-4.5.1.jar").is_err());
        assert!(delete_mod_file(&game_dir_str, "purefps-4.5.1.jar").is_err());

        // Diagnostic de crash par stacktrace package
        let crash_trace = "java.lang.NullPointerException: Ticking screen\n\tat me.author.brokenoverlay.RenderHook.onTick(RenderHook.java:42)\n\tat net.minecraft.client.Minecraft.runTick(Minecraft.java:1800)\n";
        let blamed = identify_suspected_crash_mod(&game_dir_str, crash_trace);
        assert_eq!(blamed.as_deref(), Some("BrokenOverlay-1.2.jar"));

        // Désactivation puis réactivation
        let (disabled_name, en1) = toggle_mod_file(&game_dir_str, "BrokenOverlay-1.2.jar").unwrap();
        assert_eq!(disabled_name, "BrokenOverlay-1.2.jar.disabled");
        assert!(!en1);
        assert_eq!(identify_suspected_crash_mod(&game_dir_str, crash_trace), None);

        let (reenabled_name, en2) = toggle_mod_file(&game_dir_str, &disabled_name).unwrap();
        assert_eq!(reenabled_name, "BrokenOverlay-1.2.jar");
        assert!(en2);

        delete_mod_file(&game_dir_str, &reenabled_name).unwrap();
        assert_eq!(list_installed_mods(&game_dir_str).len(), 1);

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_mixed_case_disabled_bom_mcmod_fml_states_and_package_boundary() {
        let tmp = std::env::temp_dir().join("mashclient_mods_zone02_test");
        let _ = std::fs::remove_dir_all(&tmp);
        let mods_dir = tmp.join("mods");
        let import_src = tmp.join("src");
        std::fs::create_dir_all(&mods_dir).unwrap();
        std::fs::create_dir_all(&import_src).unwrap();
        let game_dir_str = tmp.to_string_lossy().to_string();

        // Empty stem and wildcard filenames must be rejected
        assert!(!is_safe_single_filename(".jar"));
        assert!(!is_safe_single_filename(".jar.disabled"));
        assert!(!is_safe_single_filename("bad*mod.jar"));

        // Truncated fake JAR with PK magic must be rejected by import_mod_jars
        let fake_jar = import_src.join("Corrupt.jar");
        std::fs::write(&fake_jar, b"PK\x03\x04not_a_real_zip").unwrap();
        assert!(import_mod_jars(&game_dir_str, &[fake_jar]).is_err());

        // JAR with UTF-8 BOM + Latin-1 byte in mcmod.info and mixed-case `.Disabled` suffix
        let bom_jar_path = mods_dir.join("BomMod-1.0.jar.Disabled");
        {
            let f = File::create(&bom_jar_path).unwrap();
            let mut zip = zip::ZipWriter::new(f);
            let opts = zip::write::SimpleFileOptions::default();
            zip.start_file("mcmod.info", opts).unwrap();
            zip.write_all(b"\xEF\xBB\xBF[{\"modid\":\"foo\",\"name\":\"Foo Mod\",\"version\":\"1.0\",\"credits\":\"Caf\xE9\"}]")
                .unwrap();
            zip.start_file("com/example/foo/Main.class", opts).unwrap();
            zip.write_all(&[0xCA, 0xFE, 0xBA, 0xBE]).unwrap();
            zip.finish().unwrap();
        }

        let listed = list_installed_mods(&game_dir_str);
        assert_eq!(listed.len(), 1);
        assert_eq!(listed[0].display_name, "Foo Mod");
        assert_eq!(listed[0].modid.as_deref(), Some("foo"));
        assert!(!listed[0].enabled);

        // Mixed-case `.Disabled` must cleanly toggle back to enabled `.jar`
        let (enabled_name, now_enabled) =
            toggle_mod_file(&game_dir_str, "BomMod-1.0.jar.Disabled").unwrap();
        assert_eq!(enabled_name, "BomMod-1.0.jar");
        assert!(now_enabled);

        // Package prefix boundary: `com.example.foo` must NOT blame `com.example.foobar.Other`
        let unrelated_trace =
            "java.lang.RuntimeException\n\tat com.example.foobar.Other.run(Other.java:12)\n";
        assert_eq!(
            identify_suspected_crash_mod(&game_dir_str, unrelated_trace),
            None
        );

        // FML PreInit/Init error states (`UCHE`, `UCHIE`) must be detected
        let fml_trace = "\tUCHIE\tfoo{1.0} [Foo Mod] (BomMod-1.0.jar)\n";
        assert_eq!(
            identify_suspected_crash_mod(&game_dir_str, fml_trace).as_deref(),
            Some("BomMod-1.0.jar")
        );

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_filename_security_and_crash_blame_no_substring_false_positive() {
        // Reserved Windows device names, traversal, separators, control chars, >255 chars
        assert!(!is_safe_single_filename("CON.jar"));
        assert!(!is_safe_single_filename("nul.jar.disabled"));
        assert!(!is_safe_single_filename("COM1.jar"));
        assert!(!is_safe_single_filename("../evil.jar"));
        assert!(!is_safe_single_filename("sub/mod.jar"));
        assert!(!is_safe_single_filename("sub\\mod.jar"));
        assert!(!is_safe_single_filename("mod\0.jar"));
        assert!(!is_safe_single_filename(&format!("{}.jar", "a".repeat(252))));

        let tmp = std::env::temp_dir().join("mashclient_mods_fp_sec_test");
        let _ = std::fs::remove_dir_all(&tmp);
        let mods_dir = tmp.join("mods");
        std::fs::create_dir_all(&mods_dir).unwrap();
        let game_dir_str = tmp.to_string_lossy().to_string();

        write_dummy_mod_jar(
            &mods_dir.join("mod.jar"),
            "alpha",
            "Alpha",
            "1.0",
            "net/alpha/Main.class",
        );
        write_dummy_mod_jar(
            &mods_dir.join("mymod.jar"),
            "beta",
            "Beta",
            "1.0",
            "net/beta/Main.class",
        );

        // `mymod.jar` in Mixin/FML line must NOT falsely blame `mod.jar`
        let mixin_err = "org.spongepowered.asm.mixin.transformer.throwables.MixinTransformerError in mymod.jar (émoji 🚀)\n";
        assert_eq!(
            identify_suspected_crash_mod(&game_dir_str, mixin_err).as_deref(),
            Some("mymod.jar")
        );

        // Timestamped Forge log `Caught exception from beta` must blame `mymod.jar`
        let fml_caught = "[12:34:56] [Client thread/ERROR] [FML]: Caught exception from beta (java.lang.IllegalStateException)\n";
        assert_eq!(
            identify_suspected_crash_mod(&game_dir_str, fml_caught).as_deref(),
            Some("mymod.jar")
        );

        // Symlink inside mods/ pointing outside must be rejected on list/toggle/delete
        #[cfg(unix)]
        {
            let outside = tmp.join("outside.jar");
            write_dummy_mod_jar(
                &outside,
                "escaped",
                "Escaped",
                "1.0",
                "net/escaped/Main.class",
            );
            std::os::unix::fs::symlink(&outside, mods_dir.join("symlinked.jar")).unwrap();
            assert!(!list_installed_mods(&game_dir_str)
                .iter()
                .any(|m| m.file_name == "symlinked.jar"));
            assert!(toggle_mod_file(&game_dir_str, "symlinked.jar").is_err());
            assert!(delete_mod_file(&game_dir_str, "symlinked.jar").is_err());
        }

        let _ = std::fs::remove_dir_all(&tmp);
    }
}

