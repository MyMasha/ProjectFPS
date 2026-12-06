//! Gestionnaire des mods tiers (`.jar` / `.jar.disabled`) par instance (`1.8.9 PureFPS` ou `1.8.9 PureFPS Vulkan`) :
//! - Lecture des métadonnées Forge `mcmod.info` dans les archives `.jar`
//! - Importation de `.jar`, activation/désactivation instantanée et suppression sécurisée (protège `purefps-*.jar`)
//! - Diagnostic anti-crash croisant les rapports d'erreur Forge/JVM avec les mods tiers installés.

use serde::{Deserialize, Serialize};
use std::cmp::Ordering as CmpOrdering;
use std::collections::BTreeSet;
use std::fs::File;
use std::io::Read;
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};

static MOD_IMPORT_TMP_COUNTER: AtomicU64 = AtomicU64::new(1);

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

fn starts_with_ascii_ignore_case(s: &str, prefix: &str) -> bool {
    s.as_bytes()
        .get(..prefix.len())
        .is_some_and(|head| head.eq_ignore_ascii_case(prefix.as_bytes()))
}

fn strip_suffix_ascii_ignore_case<'a>(s: &'a str, suffix: &str) -> Option<&'a str> {
    let split = s.len().checked_sub(suffix.len())?;
    if s.is_char_boundary(split) && s[split..].eq_ignore_ascii_case(suffix) {
        Some(&s[..split])
    } else {
        None
    }
}

fn cmp_ascii_ignore_case(a: &str, b: &str) -> CmpOrdering {
    a.bytes()
        .map(|x| x.to_ascii_lowercase())
        .cmp(b.bytes().map(|x| x.to_ascii_lowercase()))
}

pub fn is_core_mashclient_jar(file_name: &str) -> bool {
    let trimmed = file_name.trim();
    let base = strip_suffix_ascii_ignore_case(trimmed, ".disabled").unwrap_or(trimmed);
    strip_suffix_ascii_ignore_case(base, ".jar").is_some()
        && (starts_with_ascii_ignore_case(base, "purefps-")
            || starts_with_ascii_ignore_case(base, "mashclient-")
            || starts_with_ascii_ignore_case(base, "pureclient-")
            || base.eq_ignore_ascii_case("purefps.jar"))
}

fn is_safe_single_filename(file_name: &str) -> bool {
    let has_forbidden = file_name.bytes().any(|b| {
        b < 0x20 || b == 0x7F || matches!(b, b'/' | b'\\' | b':' | b'<' | b'>' | b'"' | b'|' | b'?' | b'*')
    });
    if file_name.is_empty() || file_name != file_name.trim() || file_name.contains("..") || has_forbidden {
        return false;
    }
    let mut comps = Path::new(file_name).components();
    if !matches!(comps.next(), Some(Component::Normal(_))) || comps.next().is_some() {
        return false;
    }
    let base = strip_suffix_ascii_ignore_case(file_name, ".disabled").unwrap_or(file_name);
    strip_suffix_ascii_ignore_case(base, ".jar").is_some_and(|stem| !stem.trim().is_empty())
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
    let Ok(mut file) = File::open(path) else { return false; };
    let mut magic = [0u8; 4];
    file.read_exact(&mut magic).is_ok() && &magic == b"PK\x03\x04" && zip::ZipArchive::new(file).is_ok()
}

fn resolve_confined_mod_file(mods_dir: &Path, file_name: &str) -> Result<PathBuf, String> {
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
    let base = strip_suffix_ascii_ignore_case(file_name, ".disabled").unwrap_or(file_name);
    strip_suffix_ascii_ignore_case(base, ".jar").unwrap_or(base).replace('_', " ")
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

fn inspect_jar_archive(path: &Path, collect_packages: bool) -> JarMetadata {
    let mut meta = JarMetadata::default();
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
            let Ok(entry) = archive.by_index_raw(i) else { continue; };
            let name = entry.name();
            if !name.ends_with(".class") || name.contains('$') || name.starts_with("META-INF/") {
                continue;
            }
            let mut parts = name.split('/');
            let (Some(p0), Some(p1), Some(p2)) = (parts.next(), parts.next(), parts.next()) else {
                continue;
            };
            let ignored = matches!(
                (p0, p1),
                ("net", "minecraft" | "minecraftforge")
                    | ("cpw", "mods")
                    | ("org", "spongepowered" | "apache" | "lwjgl")
                    | ("com", "google" | "mojang")
                    | ("io", "netty")
                    | ("dev", "purefps")
                    | ("javax", "annotation")
                    | ("kotlin", "Metadata")
            );
            if !ignored {
                let has_p3 = parts.next().is_some();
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
        let enabled = if strip_suffix_ascii_ignore_case(&file_name, ".jar").is_some() {
            true
        } else if include_disabled
            && strip_suffix_ascii_ignore_case(&file_name, ".jar.disabled").is_some()
        {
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

fn copy_file_atomic_into_dir(src: &Path, dst: &Path) -> Result<(), String> {
    let parent = dst
        .parent()
        .ok_or_else(|| "Dossier mods cible invalide.".to_owned())?;
    let pid = std::process::id();
    let mut created_tmp: Option<(PathBuf, File)> = None;
    let mut last_err = String::new();
    for _ in 0..16 {
        let seq = MOD_IMPORT_TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
        let tmp = parent.join(format!(".mod_import_{pid}_{seq}.tmp"));
        match std::fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&tmp)
        {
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
    let (tmp, mut dst_file) = created_tmp.ok_or_else(|| {
        if last_err.is_empty() {
            "Impossible de créer un fichier temporaire dans mods/.".to_owned()
        } else {
            last_err
        }
    })?;

    let copy_res = (|| -> std::io::Result<()> {
        let mut src_file = File::open(src)?;
        std::io::copy(&mut src_file, &mut dst_file)?;
        dst_file.sync_all()
    })();
    drop(dst_file);
    if let Err(e) = copy_res {
        let _ = std::fs::remove_file(&tmp);
        return Err(e.to_string());
    }

    std::fs::rename(&tmp, dst).map_err(|e| {
        let _ = std::fs::remove_file(&tmp);
        e.to_string()
    })
}

pub fn import_mod_jars(game_dir: &str, source_paths: &[PathBuf]) -> Result<usize, String> {
    let mods_dir = Path::new(game_dir).join("mods");
    std::fs::create_dir_all(&mods_dir)
        .map_err(|e| format!("Création du dossier mods impossible: {e}"))?;

    let mut imported = 0usize;
    for src in source_paths {
        let is_regular = std::fs::symlink_metadata(src)
            .map(|m| m.file_type().is_file())
            .unwrap_or(false);
        if !is_regular {
            continue;
        }
        let Some(fname_os) = src.file_name() else {
            continue;
        };
        let fname = fname_os.to_string_lossy();
        if !is_safe_single_filename(&fname) || strip_suffix_ascii_ignore_case(&fname, ".jar").is_none() {
            continue;
        }
        if is_core_mashclient_jar(&fname) {
            return Err(
                "Le moteur principal PureFPS est déjà géré automatiquement par MashClient."
                    .to_owned(),
            );
        }
        if !is_valid_jar_archive(src) {
            return Err(format!(
                "Le fichier '{fname}' n'est pas une archive JAR/ZIP valide."
            ));
        }
        let dst = mods_dir.join(fname.as_ref());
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
            copy_file_atomic_into_dir(src, &dst)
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

    let (new_name, now_enabled) =
        if let Some(stripped) = strip_suffix_ascii_ignore_case(file_name, ".disabled") {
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

fn contains_delimited_token(haystack_low: &str, needle_low: &str) -> bool {
    if needle_low.is_empty() {
        return false;
    }
    let bytes = haystack_low.as_bytes();
    let mut start = 0usize;
    while let Some(rel) = haystack_low[start..].find(needle_low) {
        let pos = start + rel;
        let end = pos + needle_low.len();
        let left_ok = pos == 0 || !is_token_word_byte(bytes[pos - 1]);
        let right_ok = end == bytes.len() || !is_token_word_byte(bytes[end]);
        if left_ok && right_ok {
            return true;
        }
        start = end;
    }
    false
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
    for line in crash_text.lines() {
        let trimmed = line.trim();
        if let Some(rest) = trimmed.strip_prefix("Caught exception from ") {
            let blamed = rest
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
                if line_low.contains(&c.file_name_low) {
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
    for line in crash_text.lines() {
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
    let crash_low = crash_text.to_ascii_lowercase();
    for line in crash_low.lines() {
        if line.contains("mixin") || line.contains("coremod") || line.contains("transformer") {
            if let Some(hit) = candidates.iter().find(|c| line.contains(&c.file_name_low)) {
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
}
