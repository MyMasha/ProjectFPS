//! Utilitaires partagés I/O atomiques, extraction ZIP sécurisée, helpers ASCII/hex et horodatage.

use std::cmp::Ordering as CmpOrdering;
use std::fs::File;
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::time::{SystemTime, UNIX_EPOCH};

static UNIQUE_TMP_COUNTER: AtomicU64 = AtomicU64::new(1);

pub const HEX_LOWER: &[u8; 16] = b"0123456789abcdef";
pub const HEX_UPPER: &[u8; 16] = b"0123456789ABCDEF";

/// Horodatage UNIX courant en secondes (repli 0 si horloge système antérieure à 1970).
pub fn epoch_secs_now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

/// Retourne `true` uniquement si `path` existe et est un fichier régulier (rejette les liens symboliques).
pub fn is_regular_file(path: &Path) -> bool {
    std::fs::symlink_metadata(path).is_ok_and(|m| m.file_type().is_file())
}

/// Ajoute `.<suffix>` au chemin complet sans écraser l'extension existante.
pub fn with_appended_ext(base: &Path, suffix: &str) -> PathBuf {
    let mut os = base.as_os_str().to_os_string();
    os.push(".");
    os.push(suffix);
    PathBuf::from(os)
}

/// Génère un chemin temporaire `.part.<pid>.<seq>` unique adjacent au fichier cible.
pub fn unique_part_path(dst: &Path) -> PathBuf {
    let seq = UNIQUE_TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
    let mut os = dst.as_os_str().to_os_string();
    os.push(format!(".part.{}.{seq}", std::process::id()));
    PathBuf::from(os)
}

/// Crée de manière exclusive (`create_new(true)`) un fichier temporaire unique dans `parent`.
fn create_unique_temp_file(
    parent: &Path,
    base_name: &str,
    restricted: bool,
) -> std::io::Result<(PathBuf, File)> {
    let _ = restricted;
    let pid = std::process::id();
    let mut last_err: Option<std::io::Error> = None;

    for _ in 0..16 {
        let seq = UNIQUE_TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
        let tmp = parent.join(format!(".{base_name}.{pid}.{seq}.tmp"));
        let mut opts = std::fs::OpenOptions::new();
        opts.write(true).create_new(true);
        #[cfg(unix)]
        if restricted {
            use std::os::unix::fs::OpenOptionsExt;
            opts.mode(0o600);
        }
        match opts.open(&tmp) {
            Ok(f) => return Ok((tmp, f)),
            Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => continue,
            Err(e) => {
                last_err = Some(e);
                break;
            }
        }
    }

    Err(last_err.unwrap_or_else(|| {
        std::io::Error::new(
            std::io::ErrorKind::AlreadyExists,
            "unable to allocate unique temporary file",
        )
    }))
}

/// Remplace atomiquement `dst` par `tmp` (avec courtes tentatives sous Windows en cas de verrou transitoire
/// antivirus/indexeur), et supprime `tmp` en cas d'échec.
pub fn replace_file_atomic(tmp: &Path, dst: &Path) -> std::io::Result<()> {
    #[cfg(not(windows))]
    let rename_res = std::fs::rename(tmp, dst);

    #[cfg(windows)]
    let rename_res = {
        let mut res = std::fs::rename(tmp, dst);
        if res.is_err() {
            for delay_ms in [15u64, 40, 80] {
                std::thread::sleep(std::time::Duration::from_millis(delay_ms));
                res = std::fs::rename(tmp, dst);
                if res.is_ok() {
                    break;
                }
            }
        }
        res
    };

    rename_res.inspect_err(|_| {
        let _ = std::fs::remove_file(tmp);
    })
}

/// Écrit `bytes` dans un fichier temporaire exclusif adjacent à `path`, synchronise sur disque (`sync_all`),
/// puis remplace `path` atomiquement. Si `restricted` vaut `true`, applique les permissions `0600` sous Unix.
pub fn write_bytes_atomic(path: &Path, bytes: &[u8], restricted: bool) -> std::io::Result<()> {
    let parent = path
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or_else(|| Path::new("."));
    let base_name = path
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("file");

    let (tmp, mut f) = create_unique_temp_file(parent, base_name, restricted)?;

    #[cfg(unix)]
    if restricted {
        use std::os::unix::fs::PermissionsExt;
        if let Err(e) = f.set_permissions(std::fs::Permissions::from_mode(0o600)) {
            drop(f);
            let _ = std::fs::remove_file(&tmp);
            return Err(e);
        }
    }

    if let Err(e) = f.write_all(bytes).and_then(|()| f.sync_all()) {
        drop(f);
        let _ = std::fs::remove_file(&tmp);
        return Err(e);
    }
    drop(f);

    replace_file_atomic(&tmp, path)
}

/// Variante texte UTF-8 de [`write_bytes_atomic`].
pub fn write_text_atomic(path: &Path, content: &str, restricted: bool) -> std::io::Result<()> {
    write_bytes_atomic(path, content.as_bytes(), restricted)
}

/// Copie atomiquement un fichier `src` vers `dst` via un fichier temporaire exclusif dans le dossier cible.
pub fn copy_file_atomic(src: &Path, dst: &Path) -> std::io::Result<()> {
    let parent = dst
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or_else(|| Path::new("."));
    let base_name = dst
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("copy");

    let (tmp, mut dst_file) = create_unique_temp_file(parent, base_name, false)?;
    let copy_res = (|| -> std::io::Result<()> {
        let mut src_file = File::open(src)?;
        std::io::copy(&mut src_file, &mut dst_file)?;
        dst_file.sync_all()
    })();
    drop(dst_file);

    if let Err(e) = copy_res {
        let _ = std::fs::remove_file(&tmp);
        return Err(e);
    }

    replace_file_atomic(&tmp, dst)
}

/// Détecte un lien symbolique dans une entrée d'archive ZIP (mode Unix `0o120000`).
pub fn is_zip_symlink<R: Read>(entry: &zip::read::ZipFile<'_, R>) -> bool {
    entry
        .unix_mode()
        .is_some_and(|m| (m & 0o170000) == 0o120000)
}

/// Extrait une entrée ZIP individuelle avec borne stricte de taille et écriture atomique optionnelle.
pub fn extract_zip_entry_bounded<R: Read>(
    entry: zip::read::ZipFile<'_, R>,
    dst_path: &Path,
    max_entry_bytes: u64,
    atomic: bool,
) -> Result<u64, String> {
    if entry.size() > max_entry_bytes {
        return Err(format!(
            "Archive zip refusée : entrée '{}' trop volumineuse.",
            entry.name()
        ));
    }
    if let Some(parent) = dst_path.parent() {
        std::fs::create_dir_all(parent)
            .map_err(|e| format!("Création dossier '{}' échouée: {e}", parent.display()))?;
    }

    let write_path = if atomic {
        unique_part_path(dst_path)
    } else {
        dst_path.to_path_buf()
    };

    let mut out_f = File::create(&write_path)
        .map_err(|e| format!("Extraction '{}' échouée: {e}", dst_path.display()))?;
    let mut limited = entry.take(max_entry_bytes + 1);
    let copy_res = std::io::copy(&mut limited, &mut out_f)
        .and_then(|written| out_f.flush().map(|()| written));
    drop(out_f);

    let written = match copy_res {
        Ok(n) => n,
        Err(e) => {
            let _ = std::fs::remove_file(&write_path);
            return Err(format!("Copie '{}' échouée: {e}", dst_path.display()));
        }
    };

    if written > max_entry_bytes {
        let _ = std::fs::remove_file(&write_path);
        return Err(
            "Archive zip refusée : limite de décompression par fichier dépassée.".to_owned(),
        );
    }

    if atomic {
        replace_file_atomic(&write_path, dst_path)
            .map_err(|e| format!("Validation '{}' échouée: {e}", dst_path.display()))?;
    }

    Ok(written)
}

/// Extrait intégralement une archive ZIP dans `target_dir` en bloquant Zip-Slip, liens symboliques
/// et bombes de décompression (`max_entries`, `max_entry_bytes`, `max_total_bytes`).
pub fn extract_zip_to_dir(
    zip_path: &Path,
    target_dir: &Path,
    max_entries: usize,
    max_entry_bytes: u64,
    max_total_bytes: u64,
) -> Result<(), String> {
    let f = File::open(zip_path).map_err(|e| format!("Ouverture archive zip: {e}"))?;
    let mut archive = zip::ZipArchive::new(f).map_err(|e| format!("Archive zip invalide: {e}"))?;
    if archive.len() > max_entries {
        return Err("Archive zip refusée : nombre excessif d'entrées.".to_owned());
    }
    std::fs::create_dir_all(target_dir).map_err(|e| e.to_string())?;

    let mut total_extracted: u64 = 0;
    for i in 0..archive.len() {
        let entry = archive.by_index(i).map_err(|e| e.to_string())?;
        if is_zip_symlink(&entry) {
            continue;
        }
        let Some(safe_rel) = entry.enclosed_name().map(|p| p.to_path_buf()) else {
            return Err(format!(
                "Archive zip refusée : chemin non sécurisé détecté ('{}').",
                entry.name()
            ));
        };
        let out_path = target_dir.join(safe_rel);
        if entry.is_dir() {
            std::fs::create_dir_all(&out_path)
                .map_err(|e| format!("Création dossier '{}' échouée: {e}", out_path.display()))?;
        } else {
            let written = extract_zip_entry_bounded(entry, &out_path, max_entry_bytes, false)?;
            total_extracted = total_extracted.saturating_add(written);
            if total_extracted > max_total_bytes {
                let _ = std::fs::remove_file(&out_path);
                return Err(
                    "Archive zip refusée : limite totale de décompression dépassée.".to_owned(),
                );
            }
        }
    }
    Ok(())
}

/// Vérifie si `s` commence par `prefix` (comparaison ASCII insensible à la casse, sans allocation).
#[inline]
pub fn starts_with_ci(s: &str, prefix: &str) -> bool {
    s.len() >= prefix.len()
        && s.is_char_boundary(prefix.len())
        && s[..prefix.len()].eq_ignore_ascii_case(prefix)
}

/// Vérifie si `s` se termine par `suffix` (comparaison ASCII insensible à la casse, sans allocation).
#[inline]
pub fn ends_with_ci(s: &str, suffix: &str) -> bool {
    strip_suffix_ci(s, suffix).is_some()
}

/// Retire `suffix` en fin de `s` (comparaison ASCII insensible à la casse, sans allocation).
#[inline]
pub fn strip_suffix_ci<'a>(s: &'a str, suffix: &str) -> Option<&'a str> {
    let split = s.len().checked_sub(suffix.len())?;
    (s.is_char_boundary(split) && s[split..].eq_ignore_ascii_case(suffix)).then(|| &s[..split])
}

/// Recherche insensible à la casse (ASCII pur) sans allocation.
/// L'aiguille `needle_lower_ascii` doit être en minuscules ASCII pures.
pub fn find_ascii_ignore_case(haystack: &str, needle_lower_ascii: &str) -> Option<usize> {
    let h = haystack.as_bytes();
    let n = needle_lower_ascii.as_bytes();
    if n.is_empty() {
        return Some(0);
    }
    let limit = h.len().checked_sub(n.len())?;
    let first = n[0];
    let first_upper = first.to_ascii_uppercase();
    for i in 0..=limit {
        let b = h[i];
        if (b == first || b == first_upper) && h[i..i + n.len()].eq_ignore_ascii_case(n) {
            return Some(i);
        }
    }
    None
}

/// Compare deux chaînes par ordre lexicographique ASCII insensible à la casse (sans allocation).
#[inline]
pub fn cmp_ascii_ignore_case(a: &str, b: &str) -> CmpOrdering {
    a.bytes()
        .map(|x| x.to_ascii_lowercase())
        .cmp(b.bytes().map(|x| x.to_ascii_lowercase()))
}

/// Encode une tranche d'octets en chaîne hexadécimale minuscule.
pub fn hex_encode_lower(bytes: &[u8]) -> String {
    let mut out = Vec::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(HEX_LOWER[(b >> 4) as usize]);
        out.push(HEX_LOWER[(b & 0x0F) as usize]);
    }
    String::from_utf8(out).unwrap_or_default()
}

/// Décode une chaîne hexadécimale en octets (`None` si longueur impaire ou caractère non-hex).
#[cfg_attr(not(windows), allow(dead_code))]
pub fn hex_decode(s: &str) -> Option<Vec<u8>> {
    let bytes = s.as_bytes();
    if !bytes.len().is_multiple_of(2) {
        return None;
    }
    let mut out = Vec::with_capacity(bytes.len() / 2);
    for &[hi_b, lo_b] in bytes.as_chunks::<2>().0 {
        let hi = (hi_b as char).to_digit(16)?;
        let lo = (lo_b as char).to_digit(16)?;
        out.push(((hi << 4) | lo) as u8);
    }
    Some(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_atomic_write_and_copy_and_regular_file() {
        let tmp = std::env::temp_dir().join("mashclient_fs_utils_atomic_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();

        let f1 = tmp.join("alpha.txt");
        write_text_atomic(&f1, "hello-v1", true).unwrap();
        assert!(is_regular_file(&f1));
        assert_eq!(std::fs::read_to_string(&f1).unwrap(), "hello-v1");

        // Overwrite atomically
        write_text_atomic(&f1, "hello-v2", false).unwrap();
        assert_eq!(std::fs::read_to_string(&f1).unwrap(), "hello-v2");

        // Atomic copy
        let f2 = tmp.join("beta.txt");
        copy_file_atomic(&f1, &f2).unwrap();
        assert!(is_regular_file(&f2));
        assert_eq!(std::fs::read_to_string(&f2).unwrap(), "hello-v2");

        // Appended ext & unique part paths must not collide
        assert_eq!(with_appended_ext(&f1, "old"), tmp.join("alpha.txt.old"));
        assert_ne!(unique_part_path(&f1), unique_part_path(&f1));

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_ascii_ci_and_hex_roundtrip() {
        assert!(starts_with_ci("PureFPS-1.0.3.jar", "purefps-"));
        assert!(!starts_with_ci("é😀a", "purefps-"));
        assert!(ends_with_ci("Mod.JAR.Disabled", ".disabled"));
        assert_eq!(strip_suffix_ci("Mod.JAR.Disabled", ".disabled"), Some("Mod.JAR"));
        assert_eq!(find_ascii_ignore_case("Hello World", "world"), Some(6));
        assert_eq!(find_ascii_ignore_case("Hello", "xyz"), None);
        assert_eq!(
            cmp_ascii_ignore_case("Alpha", "beta"),
            CmpOrdering::Less
        );

        let sample = [0x00u8, 0x0A, 0xDE, 0xAD, 0xBE, 0xEF];
        let enc = hex_encode_lower(&sample);
        assert_eq!(enc, "000adeadbeef");
        assert_eq!(hex_decode(&enc).as_deref(), Some(&sample[..]));
        assert_eq!(hex_decode("abc"), None);
        assert_eq!(hex_decode("zz"), None);
    }

    #[test]
    fn test_extract_zip_to_dir_rejects_zip_slip_and_extracts_valid() {
        let tmp = std::env::temp_dir().join("mashclient_fs_utils_zip_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();

        let evil_zip = tmp.join("evil.zip");
        {
            let f = File::create(&evil_zip).unwrap();
            let mut z = zip::ZipWriter::new(f);
            let opts = zip::write::SimpleFileOptions::default();
            z.start_file("../escape.txt", opts).unwrap();
            z.write_all(b"pwned").unwrap();
            z.finish().unwrap();
        }
        assert!(extract_zip_to_dir(&evil_zip, &tmp.join("out_evil"), 64, 1024, 4096).is_err());
        assert!(!tmp.join("escape.txt").exists());

        let ok_zip = tmp.join("ok.zip");
        {
            let f = File::create(&ok_zip).unwrap();
            let mut z = zip::ZipWriter::new(f);
            let opts = zip::write::SimpleFileOptions::default();
            z.start_file("sub/file.txt", opts).unwrap();
            z.write_all(b"safe").unwrap();
            z.finish().unwrap();
        }
        let out_ok = tmp.join("out_ok");
        extract_zip_to_dir(&ok_zip, &out_ok, 64, 1024, 4096).unwrap();
        assert_eq!(
            std::fs::read_to_string(out_ok.join("sub").join("file.txt")).unwrap(),
            "safe"
        );

        let _ = std::fs::remove_dir_all(&tmp);
    }
}
