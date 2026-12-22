//! Utilitaires partagés I/O atomiques, extraction ZIP sécurisée, helpers ASCII/hex et horodatage.

use std::cmp::Ordering as CmpOrdering;
use std::fs::{File, OpenOptions};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::{Component, Path, PathBuf};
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

/// Lit au plus `max_bytes` octets depuis le début d'un fichier régulier (rejette les liens symboliques)
/// et décode en UTF-8 tolérant (caractères invalides remplacés par U+FFFD).
pub fn read_regular_file_head_lossy(path: &Path, max_bytes: u64) -> Option<String> {
    if !is_regular_file(path) {
        return None;
    }
    let f = File::open(path).ok()?;
    let mut buf = Vec::with_capacity(max_bytes.min(64 * 1024) as usize);
    f.take(max_bytes).read_to_end(&mut buf).ok()?;
    Some(String::from_utf8_lossy(&buf).into_owned())
}

/// Lit au plus les `max_bytes` derniers octets d'un fichier régulier (rejette les liens symboliques)
/// et décode en UTF-8 tolérant.
pub fn read_regular_file_tail_lossy(path: &Path, max_bytes: u64) -> Option<String> {
    if !is_regular_file(path) {
        return None;
    }
    let mut f = File::open(path).ok()?;
    let len = f.metadata().ok()?.len();
    if len > max_bytes {
        let _ = f.seek(SeekFrom::Start(len - max_bytes));
    }
    let mut buf = Vec::with_capacity(len.min(max_bytes).min(64 * 1024) as usize);
    f.take(max_bytes).read_to_end(&mut buf).ok()?;
    Some(String::from_utf8_lossy(&buf).into_owned())
}

/// Retourne une erreur si `path` existe déjà en tant que lien symbolique.
fn reject_if_symlink(path: &Path) -> std::io::Result<()> {
    if std::fs::symlink_metadata(path).is_ok_and(|m| m.file_type().is_symlink()) {
        return Err(std::io::Error::new(
            std::io::ErrorKind::PermissionDenied,
            format!("refusing to operate on symbolic link '{}'", path.display()),
        ));
    }
    Ok(())
}

/// Normalise un préfixe de nom temporaire en ASCII sûr et borné (évite `ENAMETOOLONG` et chemins spéciaux).
fn sanitize_temp_base_name(raw: &str) -> String {
    let mut clean = String::with_capacity(raw.len().min(48));
    for b in raw.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'.' | b'_' | b'-') {
            clean.push(b as char);
            if clean.len() >= 48 {
                break;
            }
        }
    }
    let trimmed = clean.trim_matches('.');
    if trimmed.is_empty() {
        "file".to_owned()
    } else {
        trimmed.to_owned()
    }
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
    let safe_base = sanitize_temp_base_name(base_name);
    let pid = std::process::id();
    let mut last_err: Option<std::io::Error> = None;

    for _ in 0..64 {
        let seq = UNIQUE_TMP_COUNTER.fetch_add(1, Ordering::Relaxed);
        let tmp = parent.join(format!(".{safe_base}.{pid}.{seq}.tmp"));
        let mut opts = OpenOptions::new();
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

/// Remplace atomiquement `dst` par `tmp` (refuse d'écraser un lien symbolique, avec courtes tentatives
/// sous Windows en cas de verrou transitoire antivirus/indexeur), et supprime `tmp` en cas d'échec.
pub fn replace_file_atomic(tmp: &Path, dst: &Path) -> std::io::Result<()> {
    if let Err(e) = reject_if_symlink(dst) {
        let _ = std::fs::remove_file(tmp);
        return Err(e);
    }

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
/// puis remplace `path` atomiquement. Refuse d'écraser un lien symbolique.
/// Si `restricted` vaut `true`, applique les permissions `0600` sous Unix.
pub fn write_bytes_atomic(path: &Path, bytes: &[u8], restricted: bool) -> std::io::Result<()> {
    reject_if_symlink(path)?;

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
    reject_if_symlink(dst)?;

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

/// Vérifie qu'aucun composant existant de `rel` sous `base_dir` n'est un lien symbolique.
fn reject_symlink_in_subpath(base_dir: &Path, rel: &Path) -> Result<(), String> {
    let mut cur = base_dir.to_path_buf();
    for comp in rel.components() {
        let Component::Normal(seg) = comp else {
            return Err("Archive zip refusée : chemin relatif invalide.".to_owned());
        };
        cur.push(seg);
        if std::fs::symlink_metadata(&cur).is_ok_and(|m| m.file_type().is_symlink()) {
            return Err(format!(
                "Archive zip refusée : lien symbolique détecté sur '{}'.",
                cur.display()
            ));
        }
    }
    Ok(())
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
    reject_if_symlink(dst_path)
        .map_err(|e| format!("Extraction '{}' refusée: {e}", dst_path.display()))?;

    if let Some(parent) = dst_path.parent().filter(|p| !p.as_os_str().is_empty()) {
        std::fs::create_dir_all(parent)
            .map_err(|e| format!("Création dossier '{}' échouée: {e}", parent.display()))?;
    }

    let (write_path, mut out_f) = if atomic {
        let mut opened: Option<(PathBuf, File)> = None;
        let mut last_err: Option<std::io::Error> = None;
        for _ in 0..16 {
            let cand = unique_part_path(dst_path);
            match OpenOptions::new().write(true).create_new(true).open(&cand) {
                Ok(f) => {
                    opened = Some((cand, f));
                    break;
                }
                Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => continue,
                Err(e) => {
                    last_err = Some(e);
                    break;
                }
            }
        }
        match opened {
            Some(pair) => pair,
            None => {
                let err_msg = last_err
                    .map(|e| e.to_string())
                    .unwrap_or_else(|| "unable to allocate temporary extraction file".to_owned());
                return Err(format!("Extraction '{}' échouée: {err_msg}", dst_path.display()));
            }
        }
    } else {
        reject_if_symlink(dst_path)
            .map_err(|e| format!("Extraction '{}' refusée: {e}", dst_path.display()))?;
        let f = OpenOptions::new()
            .write(true)
            .create(true)
            .truncate(true)
            .open(dst_path)
            .map_err(|e| format!("Extraction '{}' échouée: {e}", dst_path.display()))?;
        (dst_path.to_path_buf(), f)
    };

    let read_cap = max_entry_bytes.saturating_add(1);
    let mut limited = entry.take(read_cap);
    let copy_res = std::io::copy(&mut limited, &mut out_f).and_then(|written| {
        if atomic {
            out_f.sync_all().map(|()| written)
        } else {
            out_f.flush().map(|()| written)
        }
    });
    drop(out_f);

    let written = match copy_res {
        Ok(n) => n,
        Err(e) => {
            let _ = std::fs::remove_file(&write_path);
            return Err(format!("Copie '{}' échouée: {e}", dst_path.display()));
        }
    };

    if max_entry_bytes < u64::MAX && written > max_entry_bytes {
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
    reject_if_symlink(target_dir)
        .map_err(|e| format!("Dossier cible '{}' refusé: {e}", target_dir.display()))?;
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
        if safe_rel.as_os_str().is_empty() {
            continue;
        }
        if !safe_rel
            .components()
            .all(|c| matches!(c, Component::Normal(_)))
        {
            return Err(format!(
                "Archive zip refusée : chemin non sécurisé détecté ('{}').",
                entry.name()
            ));
        }
        reject_symlink_in_subpath(target_dir, &safe_rel)?;

        let out_path = target_dir.join(&safe_rel);
        if entry.is_dir() {
            std::fs::create_dir_all(&out_path)
                .map_err(|e| format!("Création dossier '{}' échouée: {e}", out_path.display()))?;
        } else {
            let remaining_total = max_total_bytes.saturating_sub(total_extracted);
            if entry.size() > max_entry_bytes {
                return Err(format!(
                    "Archive zip refusée : entrée '{}' trop volumineuse.",
                    entry.name()
                ));
            }
            if entry.size() > remaining_total {
                return Err(
                    "Archive zip refusée : limite totale de décompression dépassée.".to_owned(),
                );
            }
            let effective_cap = max_entry_bytes.min(remaining_total);
            let written = extract_zip_entry_bounded(entry, &out_path, effective_cap, false)
                .map_err(|err| {
                    if remaining_total < max_entry_bytes
                        && err.contains("limite de décompression par fichier")
                    {
                        "Archive zip refusée : limite totale de décompression dépassée.".to_owned()
                    } else {
                        err
                    }
                })?;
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

/// Retire `prefix` en début de `s` (comparaison ASCII insensible à la casse, sans allocation).
#[inline]
pub fn strip_prefix_ci<'a>(s: &'a str, prefix: &str) -> Option<&'a str> {
    (s.len() >= prefix.len()
        && s.is_char_boundary(prefix.len())
        && s[..prefix.len()].eq_ignore_ascii_case(prefix))
    .then(|| &s[prefix.len()..])
}

/// Vérifie si `s` commence par `prefix` (comparaison ASCII insensible à la casse, sans allocation).
#[inline]
pub fn starts_with_ci(s: &str, prefix: &str) -> bool {
    strip_prefix_ci(s, prefix).is_some()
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
/// L'indice retourné est toujours garanti sur une frontière UTF-8 valide de `haystack`.
pub fn find_ascii_ignore_case(haystack: &str, needle_ascii: &str) -> Option<usize> {
    let h = haystack.as_bytes();
    let n = needle_ascii.as_bytes();
    if n.is_empty() {
        return Some(0);
    }
    let limit = h.len().checked_sub(n.len())?;
    let first_lower = n[0].to_ascii_lowercase();
    let first_upper = n[0].to_ascii_uppercase();
    for i in 0..=limit {
        let b = h[i];
        if (b == first_lower || b == first_upper)
            && h[i..i + n.len()].eq_ignore_ascii_case(n)
            && haystack.is_char_boundary(i)
        {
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

/// Vérifie que `s` est une chaîne hexadécimale ASCII pure de longueur exacte `expected_len`.
#[inline]
pub fn is_hex_of_len(s: &str, expected_len: usize) -> bool {
    s.len() == expected_len && s.bytes().all(|b| b.is_ascii_hexdigit())
}

/// Encode une tranche d'octets en chaîne hexadécimale minuscule.
pub fn hex_encode_lower(bytes: &[u8]) -> String {
    let mut out = Vec::with_capacity(bytes.len().saturating_mul(2));
    for &b in bytes {
        out.push(HEX_LOWER[(b >> 4) as usize]);
        out.push(HEX_LOWER[(b & 0x0F) as usize]);
    }
    String::from_utf8(out).unwrap_or_default()
}

#[cfg_attr(not(windows), allow(dead_code))]
#[inline]
fn hex_nibble(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

/// Décode une chaîne hexadécimale ASCII en octets (`None` si longueur impaire ou caractère non-hex).
#[cfg_attr(not(windows), allow(dead_code))]
pub fn hex_decode(s: &str) -> Option<Vec<u8>> {
    let bytes = s.as_bytes();
    if !bytes.len().is_multiple_of(2) {
        return None;
    }
    let mut out = Vec::with_capacity(bytes.len() / 2);
    for &[hi_b, lo_b] in bytes.as_chunks::<2>().0 {
        let hi = hex_nibble(hi_b)?;
        let lo = hex_nibble(lo_b)?;
        out.push((hi << 4) | lo);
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

        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let mode = std::fs::symlink_metadata(&f1).unwrap().permissions().mode() & 0o777;
            assert_eq!(mode, 0o600);
        }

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

    #[cfg(unix)]
    #[test]
    fn test_atomic_ops_and_zip_reject_symlinks() {
        use std::os::unix::fs::symlink;

        let tmp = std::env::temp_dir().join("mashclient_fs_utils_symlink_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();

        let victim = tmp.join("victim.txt");
        std::fs::write(&victim, "original").unwrap();
        let link = tmp.join("link.txt");
        symlink(&victim, &link).unwrap();

        assert!(!is_regular_file(&link));
        assert!(write_text_atomic(&link, "tampered", false).is_err());
        assert!(copy_file_atomic(&victim, &link).is_err());
        assert_eq!(std::fs::read_to_string(&victim).unwrap(), "original");

        // Pre-existing symlinked directory inside zip target_dir must be rejected
        let outside_dir = tmp.join("outside");
        std::fs::create_dir_all(&outside_dir).unwrap();
        let target_dir = tmp.join("zip_target");
        std::fs::create_dir_all(&target_dir).unwrap();
        symlink(&outside_dir, target_dir.join("sub")).unwrap();

        let zip_path = tmp.join("sub_file.zip");
        {
            let f = File::create(&zip_path).unwrap();
            let mut z = zip::ZipWriter::new(f);
            let opts = zip::write::SimpleFileOptions::default();
            z.start_file("sub/pwn.txt", opts).unwrap();
            z.write_all(b"evil").unwrap();
            z.finish().unwrap();
        }
        assert!(extract_zip_to_dir(&zip_path, &target_dir, 16, 1024, 4096).is_err());
        assert!(!outside_dir.join("pwn.txt").exists());

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_ascii_ci_and_hex_roundtrip() {
        assert!(starts_with_ci("PureFPS-1.0.3.jar", "purefps-"));
        assert_eq!(strip_prefix_ci("HTTPS://Example.com", "https://"), Some("Example.com"));
        assert_eq!(strip_prefix_ci("é😀a", "http://"), None);
        assert!(!starts_with_ci("é😀a", "purefps-"));
        assert!(ends_with_ci("Mod.JAR.Disabled", ".disabled"));
        assert_eq!(strip_suffix_ci("Mod.JAR.Disabled", ".disabled"), Some("Mod.JAR"));
        assert!(is_hex_of_len("0123456789abcdefABCDEF", 22));
        assert!(!is_hex_of_len("0123456789abcdefABCDEF", 20));
        assert!(!is_hex_of_len("0123456789abcdefg", 17));
        assert_eq!(find_ascii_ignore_case("Hello World", "world"), Some(6));
        assert_eq!(find_ascii_ignore_case("Hello World", "WORLD"), Some(6));
        assert_eq!(find_ascii_ignore_case("é😀Hello", "hello"), Some("é😀".len()));
        assert_eq!(find_ascii_ignore_case("Hello", ""), Some(0));
        assert_eq!(find_ascii_ignore_case("Hello", "xyz"), None);
        assert_eq!(
            cmp_ascii_ignore_case("Alpha", "beta"),
            CmpOrdering::Less
        );

        let sample = [0x00u8, 0x0A, 0xDE, 0xAD, 0xBE, 0xEF];
        let enc = hex_encode_lower(&sample);
        assert_eq!(enc, "000adeadbeef");
        assert_eq!(hex_decode(&enc).as_deref(), Some(&sample[..]));
        assert_eq!(hex_decode("000ADEADBEEF").as_deref(), Some(&sample[..]));
        assert_eq!(hex_decode("abc"), None);
        assert_eq!(hex_decode("zz"), None);
        assert_eq!(hex_decode("éé"), None);
    }

    #[test]
    fn test_read_regular_file_head_and_tail_lossy() {
        let tmp = std::env::temp_dir().join("mashclient_fs_utils_head_tail_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();
        let file = tmp.join("sample.txt");
        std::fs::write(&file, b"0123456789abcdef").unwrap();
        assert_eq!(read_regular_file_head_lossy(&file, 6).as_deref(), Some("012345"));
        assert_eq!(read_regular_file_tail_lossy(&file, 4).as_deref(), Some("cdef"));
        #[cfg(unix)]
        {
            let link = tmp.join("link.txt");
            std::os::unix::fs::symlink(&file, &link).unwrap();
            assert!(read_regular_file_head_lossy(&link, 6).is_none());
            assert!(read_regular_file_tail_lossy(&link, 4).is_none());
        }
        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_extract_zip_to_dir_rejects_zip_slip_and_bombs_and_extracts_valid() {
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

        // Total byte limit enforced across multiple files
        let multi_zip = tmp.join("multi.zip");
        {
            let f = File::create(&multi_zip).unwrap();
            let mut z = zip::ZipWriter::new(f);
            let opts = zip::write::SimpleFileOptions::default();
            z.start_file("a.bin", opts).unwrap();
            z.write_all(&[b'A'; 60]).unwrap();
            z.start_file("b.bin", opts).unwrap();
            z.write_all(&[b'B'; 60]).unwrap();
            z.finish().unwrap();
        }
        assert!(extract_zip_to_dir(&multi_zip, &tmp.join("out_bomb"), 64, 100, 100).is_err());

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
        extract_zip_to_dir(&ok_zip, &out_ok, 64, u64::MAX, u64::MAX).unwrap();
        assert_eq!(
            std::fs::read_to_string(out_ok.join("sub").join("file.txt")).unwrap(),
            "safe"
        );

        let _ = std::fs::remove_dir_all(&tmp);
    }
}
