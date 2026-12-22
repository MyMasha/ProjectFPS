//! Auto-Updater GitHub Releases natif pour MashClient.
//! - Interroge directement l'API publique GitHub Releases de `MyMasha/ProjectFPS` (sans aucun jeton)
//! - Téléchargement binaire via redirections HTTPS strictement vérifiées + contrôle d'empreintes SHA-256
//! - Vérification d'intégrité des en-têtes binaires (`PK\x03\x04` pour le mod `.jar`, `MZ` pour le launcher `MashClient.exe`)
//! - Auto-remplacement atomique à chaud sous Windows (`MashClient.exe` -> `.exe.old`) avec restauration automatique en cas d'erreur.

use crate::config::app_storage_dir;
use crate::fs_utils::{
    copy_file_atomic, ends_with_ci, hex_encode_lower, is_hex_of_len, replace_file_atomic,
    starts_with_ci, strip_suffix_ci, unique_part_path, with_appended_ext,
};
use crate::net::{
    build_no_redirect_agent, fetch_trusted_github_api_get, fetch_trusted_text_asset,
    open_trusted_github_asset_stream, read_response_bytes_bounded, GhApiError,
};
use crate::AppEvent;
use serde::{Deserialize, Serialize};
use std::collections::{BTreeMap, BTreeSet};
use std::fs::{File, OpenOptions};
use std::io::{Read, Write};
use std::path::Path;
use std::process::Command;
use tao::event_loop::EventLoopProxy;

pub const LAUNCHER_VERSION: &str = env!("CARGO_PKG_VERSION");
pub const OFFICIAL_GITHUB_REPO: &str = "MyMasha/ProjectFPS";
const USER_AGENT: &str = concat!("MashClient-Updater/", env!("CARGO_PKG_VERSION"));
const MAX_UPDATE_ASSET_BYTES: u64 = 256 * 1024 * 1024;
const MAX_CHECKSUMS_BYTES: u64 = 64 * 1024;
const MAX_GH_API_JSON_BYTES: u64 = 1024 * 1024;

#[derive(Debug, Clone)]
pub struct ReleaseAssetPlan {
    pub name: String,
    pub api_url: String,
    pub browser_download_url: String,
    pub size: u64,
}

#[derive(Debug, Clone)]
pub struct PendingUpdate {
    pub tag_name: String,
    pub version: String,
    pub release_name: String,
    pub body: String,
    pub html_url: String,
    pub jar_asset: Option<ReleaseAssetPlan>,
    pub exe_asset: Option<ReleaseAssetPlan>,
    pub checksums_asset: Option<ReleaseAssetPlan>,
}

#[derive(Debug, Clone)]
#[allow(clippy::large_enum_variant)]
pub enum UpdateCheckOutcome {
    UpToDate {
        latest_version: String,
        installed_jar: Option<String>,
    },
    NoReleaseYet {
        repo: String,
    },
    Available(PendingUpdate),
}

#[derive(Debug, Clone)]
pub struct InstallOutcome {
    pub version: String,
    pub jar_installed: Option<String>,
    pub exe_staged_for_restart: bool,
}

/// Vue sérialisée vers l'interface WebView2 (aucun jeton secret n'y figure jamais).
#[derive(Debug, Clone, Serialize)]
pub struct UiUpdateView {
    pub status: String,
    pub current_version: String,
    pub installed_jar_version: Option<String>,
    pub latest_version: Option<String>,
    pub release_notes: Option<String>,
    pub download_percent: u8,
    pub message: String,
    pub has_exe_update: bool,
    pub has_jar_update: bool,
}

impl UiUpdateView {
    pub fn initial(game_dir: &str) -> Self {
        let installed_jar_version = installed_mod_version(game_dir).map(format_semver);
        Self {
            status: "idle".to_owned(),
            current_version: LAUNCHER_VERSION.to_owned(),
            installed_jar_version,
            latest_version: None,
            release_notes: None,
            download_percent: 0,
            message: "Ready to check for updates.".to_owned(),
            has_exe_update: false,
            has_jar_update: false,
        }
    }
}

#[derive(Deserialize)]
struct GhRelease {
    tag_name: String,
    #[serde(default)]
    name: String,
    #[serde(default)]
    body: String,
    #[serde(default)]
    html_url: String,
    #[serde(default)]
    assets: Vec<GhAsset>,
}

#[derive(Deserialize)]
struct GhAsset {
    name: String,
    url: String,
    #[serde(default)]
    browser_download_url: String,
    #[serde(default)]
    size: u64,
}

impl GhAsset {
    fn to_plan(&self) -> ReleaseAssetPlan {
        ReleaseAssetPlan {
            name: self.name.clone(),
            api_url: self.url.clone(),
            browser_download_url: self.browser_download_url.clone(),
            size: self.size,
        }
    }
}

/// Analyse une version sémantique `Majeur.Mineur.Patch` depuis un tag (`v3.6.0`) ou un nom d'archive (`purefps-3.6.0.jar`).
pub fn parse_semver(raw: &str) -> Option<(u32, u32, u32)> {
    let mut s = raw.trim();
    for suffix in [".jar", ".exe", ".zip"] {
        if let Some(stripped) = strip_suffix_ci(s, suffix) {
            s = stripped;
        }
    }
    for prefix in [
        "mashclient-v",
        "mashclient-",
        "mashfps-v",
        "mashfps-",
        "purefps-v",
        "purefps-",
        "pureclient-launcher-v",
        "pureclient-launcher-",
        "pureclient-v",
        "pureclient-",
        "release-v",
        "release-",
        "v",
    ] {
        if let Some(rest) = s.get(prefix.len()..).filter(|_| starts_with_ci(s, prefix)) {
            s = rest;
            break;
        }
    }

    // Recherche le premier motif numérique valide X.Y(.Z) dans la chaîne nettoyée (rejette `..` et >3 composantes)
    s.split(|c: char| !(c.is_ascii_digit() || c == '.'))
        .find_map(|part| {
            if part.contains("..") {
                return None;
            }
            let trimmed = part.trim_matches('.');
            if !trimmed.contains('.') {
                return None;
            }
            let mut nums = trimmed.split('.');
            let major = nums.next()?.parse::<u32>().ok()?;
            let minor = nums.next()?.parse::<u32>().ok()?;
            let patch = match nums.next() {
                Some(p) => p.parse::<u32>().ok()?,
                None => 0,
            };
            if nums.next().is_some() {
                return None;
            }
            Some((major, minor, patch))
        })
}

pub fn format_semver(v: (u32, u32, u32)) -> String {
    format!("{}.{}.{}", v.0, v.1, v.2)
}

fn is_safe_asset_name(name: &str) -> bool {
    !name.is_empty()
        && name != "."
        && name != ".."
        && !name.contains('/')
        && !name.contains('\\')
        && !name.contains("..")
        && !name.contains(':')
        && !name.bytes().any(|b| b < 0x20 || b == 0x7F)
}

pub fn extract_purefps_jar_semver(filename: &str) -> Option<(u32, u32, u32)> {
    if !is_safe_asset_name(filename)
        || !starts_with_ci(filename, "purefps-")
        || !ends_with_ci(filename, ".jar")
        || ends_with_ci(filename, "-sources.jar")
        || ends_with_ci(filename, "-dev.jar")
        || ends_with_ci(filename, "-javadoc.jar")
    {
        return None;
    }
    parse_semver(filename)
}

/// Les versions de développement pré-v1.0.0 portaient une numérotation 3.x / 4.x.
/// Tant que le launcher public est en branche 1.x / 2.x, on ignore ces anciens JAR hérités
/// afin que l'Auto-Updater télécharge automatiquement `purefps-1.x.y.jar`.
pub fn is_legacy_pre_v1_mod_version(
    mod_ver: (u32, u32, u32),
    reference_ver: (u32, u32, u32),
) -> bool {
    reference_ver.0 < 3 && matches!(mod_ver.0, 3 | 4)
}

pub fn installed_mod_version(game_dir: &str) -> Option<(u32, u32, u32)> {
    let launcher_ver = parse_semver(LAUNCHER_VERSION).unwrap_or((1, 0, 0));
    let mut best: Option<(u32, u32, u32)> = None;
    let dirs = [
        Path::new(game_dir).join("mods"),
        app_storage_dir().join("updates"),
    ];
    for dir in dirs {
        let Ok(entries) = std::fs::read_dir(dir) else {
            continue;
        };
        for entry in entries.flatten() {
            if !entry
                .metadata()
                .is_ok_and(|m| m.is_file() && m.len() > 64)
            {
                continue;
            }
            let os_name = entry.file_name();
            let name = os_name.to_string_lossy();
            if let Some(ver) = extract_purefps_jar_semver(&name) {
                if !is_legacy_pre_v1_mod_version(ver, launcher_ver)
                    && best.is_none_or(|cur| ver > cur)
                {
                    best = Some(ver);
                }
            }
        }
    }
    best
}

pub fn sanitize_repo(raw: &str) -> Result<String, String> {
    let mut s = raw.trim();
    if let Some(rest) = s
        .strip_prefix("https://github.com/")
        .or_else(|| s.strip_prefix("http://github.com/"))
    {
        s = rest;
    }
    s = s.trim_end_matches('/');
    if let Some(rest) = strip_suffix_ci(s, ".git") {
        s = rest;
    }

    let Some((owner, repo)) = s.split_once('/') else {
        return Err("Format du dépôt GitHub invalide (attendu : Propriétaire/Dépôt).".to_owned());
    };
    let valid_part = |p: &str| {
        !p.is_empty()
            && p.len() <= 100
            && !p.contains('/')
            && p != "."
            && p != ".."
            && p.bytes()
                .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.'))
    };
    if !valid_part(owner) || !valid_part(repo) {
        return Err("Nom de dépôt GitHub invalide.".to_owned());
    }
    let normalized = format!("{owner}/{repo}");
    #[cfg(debug_assertions)]
    let allow_custom = std::env::var("MASHCLIENT_ALLOW_CUSTOM_REPO").as_deref() == Ok("1");
    #[cfg(not(debug_assertions))]
    let allow_custom = false;
    if normalized.eq_ignore_ascii_case(OFFICIAL_GITHUB_REPO) {
        Ok(OFFICIAL_GITHUB_REPO.to_owned())
    } else if allow_custom {
        Ok(normalized)
    } else {
        Err(format!(
            "Dépôt non autorisé par sécurité : seul le dépôt officiel '{OFFICIAL_GITHUB_REPO}' est accepté."
        ))
    }
}

/// Implémentation FIPS 180-4 SHA-256 autonome (sans dépendance externe) pour vérifier l'intégrité des binaires.
pub struct Sha256 {
    state: [u32; 8],
    buf: [u8; 64],
    buf_len: usize,
    total_bits: u64,
}

impl Sha256 {
    const K: [u32; 64] = [
        0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
        0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
        0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
        0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
        0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
        0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
        0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
        0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2,
    ];

    pub fn new() -> Self {
        Self {
            state: [
                0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a,
                0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19,
            ],
            buf: [0u8; 64],
            buf_len: 0,
            total_bits: 0,
        }
    }

    fn compress(&mut self, block: &[u8; 64]) {
        let mut w = [0u32; 64];
        let (words, _) = block.as_chunks::<4>();
        for (wi, &chunk) in w[..16].iter_mut().zip(words) {
            *wi = u32::from_be_bytes(chunk);
        }
        for i in 16..64 {
            let s0 = w[i - 15].rotate_right(7) ^ w[i - 15].rotate_right(18) ^ (w[i - 15] >> 3);
            let s1 = w[i - 2].rotate_right(17) ^ w[i - 2].rotate_right(19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16].wrapping_add(s0).wrapping_add(w[i - 7]).wrapping_add(s1);
        }
        let [mut a, mut b, mut c, mut d, mut e, mut f, mut g, mut h] = self.state;
        for (&k, &wi) in Self::K.iter().zip(&w) {
            let s1 = e.rotate_right(6) ^ e.rotate_right(11) ^ e.rotate_right(25);
            let ch = (e & f) ^ ((!e) & g);
            let temp1 = h
                .wrapping_add(s1)
                .wrapping_add(ch)
                .wrapping_add(k)
                .wrapping_add(wi);
            let s0 = a.rotate_right(2) ^ a.rotate_right(13) ^ a.rotate_right(22);
            let maj = (a & b) ^ (a & c) ^ (b & c);
            let temp2 = s0.wrapping_add(maj);

            h = g;
            g = f;
            f = e;
            e = d.wrapping_add(temp1);
            d = c;
            c = b;
            b = a;
            a = temp1.wrapping_add(temp2);
        }
        for (st, delta) in self.state.iter_mut().zip([a, b, c, d, e, f, g, h]) {
            *st = st.wrapping_add(delta);
        }
    }

    pub fn update(&mut self, mut data: &[u8]) {
        self.total_bits = self.total_bits.wrapping_add((data.len() as u64).wrapping_mul(8));
        if self.buf_len > 0 {
            let take = (64 - self.buf_len).min(data.len());
            self.buf[self.buf_len..self.buf_len + take].copy_from_slice(&data[..take]);
            self.buf_len += take;
            data = &data[take..];
            if self.buf_len == 64 {
                let block = self.buf;
                self.compress(&block);
                self.buf_len = 0;
            }
        }
        let (blocks, rem) = data.as_chunks::<64>();
        for block in blocks {
            self.compress(block);
        }
        if !rem.is_empty() {
            self.buf[..rem.len()].copy_from_slice(rem);
            self.buf_len = rem.len();
        }
    }

    pub fn finalize_hex(mut self) -> String {
        let bit_len = self.total_bits;
        self.buf[self.buf_len] = 0x80;
        self.buf_len += 1;
        if self.buf_len > 56 {
            self.buf[self.buf_len..64].fill(0);
            let block = self.buf;
            self.compress(&block);
            self.buf = [0u8; 64];
            self.buf_len = 0;
        } else {
            self.buf[self.buf_len..56].fill(0);
        }
        self.buf[56..64].copy_from_slice(&bit_len.to_be_bytes());
        let block = self.buf;
        self.compress(&block);

        let mut digest = [0u8; 32];
        for (dst, word) in digest.as_chunks_mut::<4>().0.iter_mut().zip(self.state) {
            *dst = word.to_be_bytes();
        }
        hex_encode_lower(&digest)
    }
}

impl Default for Sha256 {
    fn default() -> Self {
        Self::new()
    }
}

pub fn sha256_file_hex(path: &Path) -> Result<String, String> {
    let mut f = File::open(path).map_err(|e| format!("Lecture SHA-256 {}: {e}", path.display()))?;
    let mut hasher = Sha256::new();
    let mut buf = [0u8; 64 * 1024];
    loop {
        let n = f
            .read(&mut buf)
            .map_err(|e| format!("Calcul SHA-256 {}: {e}", path.display()))?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hasher.finalize_hex())
}

pub fn parse_sha256sums(raw: &str) -> BTreeMap<String, String> {
    let mut map: BTreeMap<String, String> = BTreeMap::new();
    let mut conflicted: BTreeSet<String> = BTreeSet::new();
    let content = raw.strip_prefix('\u{FEFF}').unwrap_or(raw);

    for line in content.lines() {
        let t = line.trim();
        if t.is_empty() || t.starts_with('#') {
            continue;
        }
        let Some((hash, rest)) = t.split_once([' ', '\t']) else {
            continue;
        };
        if !is_hex_of_len(hash, 64) {
            continue;
        }
        let fname_raw = rest.trim_start_matches([' ', '\t']);
        let fname_no_star = fname_raw.strip_prefix('*').unwrap_or(fname_raw);
        let clean_name = fname_no_star
            .strip_prefix("./")
            .or_else(|| fname_no_star.strip_prefix(".\\"))
            .unwrap_or(fname_no_star)
            .trim();
        if !is_safe_asset_name(clean_name) {
            continue;
        }

        let key = clean_name.to_ascii_lowercase();
        let digest = hash.to_ascii_lowercase();
        if conflicted.contains(&key) {
            continue;
        }
        match map.get(&key) {
            Some(existing) if existing != &digest => {
                // Conflit d'empreintes pour un même fichier : rejet fail-closed
                map.remove(&key);
                conflicted.insert(key);
            }
            Some(_) => {}
            None => {
                map.insert(key, digest);
            }
        }
    }
    map
}

fn is_installer_exe_name(lower_name: &str) -> bool {
    lower_name.contains("setup")
        || lower_name.contains("installer")
        || lower_name.contains("unins")
}

fn select_portable_exe_asset(assets: &[GhAsset]) -> Option<ReleaseAssetPlan> {
    let mut best: Option<(u8, &GhAsset)> = None;
    for asset in assets {
        if !is_safe_asset_name(&asset.name) {
            continue;
        }
        let low = asset.name.to_ascii_lowercase();
        if !low.ends_with(".exe") || is_installer_exe_name(&low) {
            continue;
        }
        let rank = if low.contains("portable") {
            0 // 1. Priorité absolue à l'exécutable Windows Portable dédié aux mises à jour
        } else if low == "mashclient.exe" {
            1 // 2. Repli rétrocompatible exact sur MashClient.exe
        } else if low.contains("mash") || low.contains("pure") {
            2 // 3. Repli sur tout binaire MashClient/PureFPS qui n'est PAS un installateur Setup
        } else {
            3 // 4. Dernier repli sur tout .exe non-installateur
        };
        if best.is_none_or(|(best_rank, _)| rank < best_rank) {
            best = Some((rank, asset));
            if rank == 0 {
                break;
            }
        }
    }
    best.map(|(_, a)| a.to_plan())
}

/// Interroge `GET /repos/{owner}/{repo}/releases/latest` (API publique, sans jeton) et détermine si une mise à jour du `.jar` ou du `.exe` est disponible.
pub fn check_for_updates(
    raw_repo: &str,
    game_dir: &str,
) -> Result<UpdateCheckOutcome, String> {
    let repo = sanitize_repo(raw_repo)?;
    let no_redirect = build_no_redirect_agent(10, 90, 10)?;

    let latest_url = format!("https://api.github.com/repos/{repo}/releases/latest");
    let rel: GhRelease = match fetch_trusted_github_api_get(
        &no_redirect,
        &latest_url,
        "application/vnd.github+json",
        USER_AGENT,
    ) {
        Ok(resp) => {
            let body = read_response_bytes_bounded(
                resp,
                MAX_GH_API_JSON_BYTES,
                "GitHub Release JSON",
            )?;
            serde_json::from_slice::<GhRelease>(&body)
                .map_err(|e| format!("Réponse GitHub Release illisible: {e}"))?
        }
        Err(GhApiError::Status(404)) => {
            let repo_url = format!("https://api.github.com/repos/{repo}");
            return match fetch_trusted_github_api_get(
                &no_redirect,
                &repo_url,
                "application/vnd.github+json",
                USER_AGENT,
            ) {
                Ok(_) => Ok(UpdateCheckOutcome::NoReleaseYet { repo }),
                Err(GhApiError::Status(401 | 403)) => Err(
                    "Accès à l'API publique GitHub refusé ou limité (HTTP 401/403).".to_owned(),
                ),
                Err(GhApiError::Status(404)) => {
                    Err(format!("Dépôt GitHub '{repo}' introuvable ou inaccessible."))
                }
                Err(GhApiError::Status(code)) => {
                    Err(format!("Erreur GitHub API HTTP {code} lors de la vérification du dépôt."))
                }
                Err(GhApiError::Other(e)) => Err(format!("Impossible de vérifier le dépôt GitHub: {e}")),
            };
        }
        Err(GhApiError::Status(403)) => {
            return Err("Quota API publique GitHub temporairement atteint (HTTP 403). Réessayez plus tard.".to_owned());
        }
        Err(GhApiError::Status(code)) => {
            return Err(format!("Erreur GitHub API HTTP {code}."));
        }
        Err(GhApiError::Other(e)) => return Err(format!("Connexion à GitHub impossible: {e}")),
    };

    let rel_ver = parse_semver(&rel.tag_name)
        .or_else(|| parse_semver(&rel.name))
        .ok_or_else(|| {
            format!(
                "Tag de release '{}' non reconnu (utilisez ex: v1.0.0).",
                rel.tag_name
            )
        })?;
    let rel_ver_str = format_semver(rel_ver);

    let is_valid_jar = |name: &str| {
        is_safe_asset_name(name)
            && ends_with_ci(name, ".jar")
            && !ends_with_ci(name, "-sources.jar")
            && !ends_with_ci(name, "-dev.jar")
            && !ends_with_ci(name, "-javadoc.jar")
    };
    let jar_asset = rel
        .assets
        .iter()
        .find(|a| {
            is_valid_jar(&a.name)
                && (starts_with_ci(&a.name, "purefps")
                    || starts_with_ci(&a.name, "mashclient")
                    || starts_with_ci(&a.name, "pureclient"))
        })
        .or_else(|| rel.assets.iter().find(|a| is_valid_jar(&a.name)))
        .map(GhAsset::to_plan);

    let exe_asset = select_portable_exe_asset(&rel.assets);

    let checksums_asset = rel
        .assets
        .iter()
        .find(|a| a.name.eq_ignore_ascii_case("SHA256SUMS.txt"))
        .map(GhAsset::to_plan);

    let launcher_ver = parse_semver(LAUNCHER_VERSION).unwrap_or((1, 0, 0));
    let mod_ver = installed_mod_version(game_dir);

    let needs_exe = exe_asset.is_some() && rel_ver > launcher_ver;
    let needs_jar = jar_asset.is_some() && mod_ver.is_none_or(|cur| rel_ver > cur);

    if !needs_exe && !needs_jar {
        return Ok(UpdateCheckOutcome::UpToDate {
            latest_version: rel_ver_str,
            installed_jar: mod_ver.map(format_semver),
        });
    }

    let release_name = if rel.name.trim().is_empty() {
        format!("MashClient {rel_ver_str}")
    } else {
        rel.name
    };
    Ok(UpdateCheckOutcome::Available(PendingUpdate {
        tag_name: rel.tag_name,
        version: rel_ver_str,
        release_name,
        body: rel.body,
        html_url: rel.html_url,
        jar_asset: if needs_jar { jar_asset } else { None },
        exe_asset: if needs_exe { exe_asset } else { None },
        checksums_asset,
    }))
}

fn open_github_asset_stream(
    no_redirect_agent: &ureq::Agent,
    asset: &ReleaseAssetPlan,
) -> Result<ureq::Response, String> {
    open_trusted_github_asset_stream(
        no_redirect_agent,
        Some(asset.api_url.as_str()),
        &asset.browser_download_url,
        USER_AGENT,
    )
    .map_err(|e| format!("Téléchargement '{}' impossible: {e}", asset.name))
}

fn fetch_release_checksums(
    no_redirect_agent: &ureq::Agent,
    asset: &ReleaseAssetPlan,
) -> Result<std::collections::BTreeMap<String, String>, String> {
    let raw = fetch_trusted_text_asset(
        no_redirect_agent,
        Some(asset.api_url.as_str()),
        &asset.browser_download_url,
        USER_AGENT,
        MAX_CHECKSUMS_BYTES,
        "SHA256SUMS.txt",
    )?;
    Ok(parse_sha256sums(&raw))
}

struct AssetDownloadSpec<'a> {
    asset: &'a ReleaseAssetPlan,
    part_path: &'a Path,
    expected_magic: &'a [u8],
    min_bytes: u64,
    expected_sha256: &'a str,
    base_done: u64,
    total_plan_bytes: u64,
}

fn stream_asset_to_part_file(
    no_redirect_agent: &ureq::Agent,
    spec: &AssetDownloadSpec<'_>,
    proxy: &EventLoopProxy<AppEvent>,
) -> Result<u64, String> {
    let asset = spec.asset;
    if !is_hex_of_len(spec.expected_sha256, 64) {
        return Err(format!(
            "Empreinte SHA-256 attendue invalide pour '{}'.",
            asset.name
        ));
    }
    if asset.size > MAX_UPDATE_ASSET_BYTES {
        return Err(format!("Archive '{}' dépasse la taille maximale autorisée.", asset.name));
    }
    let resp = open_github_asset_stream(no_redirect_agent, asset)?;
    if resp
        .header("Content-Length")
        .and_then(|s| s.trim().parse::<u64>().ok())
        .is_some_and(|cl| cl > MAX_UPDATE_ASSET_BYTES)
    {
        return Err(format!("Archive '{}' dépasse la taille maximale autorisée.", asset.name));
    }
    let mut reader = resp.into_reader();
    let mut out = OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(spec.part_path)
        .map_err(|e| format!("Création fichier temporaire {}: {e}", spec.part_path.display()))?;

    let mut buf = [0u8; 64 * 1024];
    let mut header_probe = Vec::with_capacity(spec.expected_magic.len());
    let mut hasher = Sha256::new();
    let mut written: u64 = 0;
    let mut last_pct: u8 = 255;

    let stream_res: Result<(), String> = (|| {
        loop {
            let n = reader
                .read(&mut buf)
                .map_err(|e| format!("Lecture réseau interrompue ({}): {e}", asset.name))?;
            if n == 0 {
                break;
            }
            written = written.saturating_add(n as u64);
            if written > MAX_UPDATE_ASSET_BYTES {
                return Err(format!("Téléchargement '{}' interrompu : taille maximale dépassée.", asset.name));
            }
            if header_probe.len() < spec.expected_magic.len() {
                let need = spec.expected_magic.len() - header_probe.len();
                header_probe.extend_from_slice(&buf[..n.min(need)]);
            }
            hasher.update(&buf[..n]);
            out.write_all(&buf[..n])
                .map_err(|e| format!("Écriture disque ({}): {e}", asset.name))?;

            let done = u128::from(spec.base_done).saturating_add(u128::from(written));
            let denom = u128::from(spec.total_plan_bytes).max(done).max(1);
            let pct = ((done.saturating_mul(100)) / denom).min(99) as u8;
            if pct != last_pct {
                last_pct = pct;
                let _ = proxy.send_event(AppEvent::UpdateProgress {
                    percent: pct,
                    message: format!("Téléchargement de {} ({pct}%)...", asset.name),
                });
            }
        }
        out.sync_all()
            .map_err(|e| format!("Validation écriture {}: {e}", asset.name))?;
        Ok(())
    })();

    drop(out);
    if let Err(e) = stream_res {
        let _ = std::fs::remove_file(spec.part_path);
        return Err(e);
    }

    let size_mismatch = asset.size > 0 && written != asset.size;
    if written < spec.min_bytes || size_mismatch || header_probe.as_slice() != spec.expected_magic {
        let _ = std::fs::remove_file(spec.part_path);
        return Err(format!(
            "Fichier téléchargé '{}' corrompu ou incomplet ({} octets).",
            asset.name, written
        ));
    }

    let actual_hash = hasher.finalize_hex();
    if !actual_hash.eq_ignore_ascii_case(spec.expected_sha256) {
        let _ = std::fs::remove_file(spec.part_path);
        return Err(format!(
            "Vérification d'intégrité SHA-256 échouée pour '{}' (fichier rejeté).",
            asset.name
        ));
    }

    Ok(written)
}

fn purge_old_purefps_jars(dir: &Path, keep_name: &str) {
    let Ok(entries) = std::fs::read_dir(dir) else {
        return;
    };
    for entry in entries.flatten() {
        if !entry.file_type().is_ok_and(|t| t.is_file()) {
            continue;
        }
        let os_name = entry.file_name();
        let fname = os_name.to_string_lossy();
        if starts_with_ci(&fname, "purefps-")
            && ends_with_ci(&fname, ".jar")
            && !fname.eq_ignore_ascii_case(keep_name)
        {
            let _ = std::fs::remove_file(entry.path());
        }
    }
}

/// Télécharge et installe atomiquement les composants mis à jour (`.jar` du mod et/ou `.exe` du Launcher).
pub fn download_and_install_update(
    plan: &PendingUpdate,
    game_dir: &str,
    proxy: &EventLoopProxy<AppEvent>,
) -> Result<InstallOutcome, String> {
    let no_redirect_agent = build_no_redirect_agent(10, 90, 10)?;
    let updates_dir = app_storage_dir().join("updates");
    std::fs::create_dir_all(&updates_dir)
        .map_err(|e| format!("Création dossier updates: {e}"))?;

    let sums_asset = plan.checksums_asset.as_ref().ok_or_else(|| {
        "Mise à jour refusée : fichier SHA256SUMS.txt absent de cette GitHub Release.".to_owned()
    })?;
    let checksums = fetch_release_checksums(&no_redirect_agent, sums_asset)?;

    let total_bytes = plan
        .jar_asset
        .as_ref()
        .map_or(0, |a| a.size)
        .saturating_add(plan.exe_asset.as_ref().map_or(0, |a| a.size));
    let mut completed_bytes: u64 = 0;

    let mut jar_installed: Option<String> = None;
    let mut exe_staged_for_restart = false;

    // 1. Mise à jour du mod Forge 1.8.9 (`purefps-X.Y.Z.jar` — nom généré uniquement depuis le SemVer validé)
    if let Some(ref jar) = plan.jar_asset {
        let ver_tuple = parse_semver(&plan.version)
            .ok_or_else(|| format!("Version de mise à jour invalide : '{}'", plan.version))?;
        let canonical_name = format!("purefps-{}.jar", format_semver(ver_tuple));
        let final_cache_path = updates_dir.join(&canonical_name);
        let part_path = unique_part_path(&final_cache_path);
        let expected_jar_sha = checksums
            .get(&jar.name.to_ascii_lowercase())
            .or_else(|| checksums.get(&canonical_name.to_ascii_lowercase()))
            .map(String::as_str)
            .ok_or_else(|| {
                format!(
                    "Mise à jour refusée : empreinte SHA-256 absente dans SHA256SUMS.txt pour '{}'.",
                    jar.name
                )
            })?;

        let dl_bytes = stream_asset_to_part_file(
            &no_redirect_agent,
            &AssetDownloadSpec {
                asset: jar,
                part_path: &part_path,
                expected_magic: b"PK\x03\x04",
                min_bytes: 4096,
                expected_sha256: expected_jar_sha,
                base_done: completed_bytes,
                total_plan_bytes: total_bytes,
            },
            proxy,
        )?;
        completed_bytes = completed_bytes.saturating_add(dl_bytes);

        replace_file_atomic(&part_path, &final_cache_path)
            .map_err(|e| format!("Validation archive {canonical_name}: {e}"))?;

        // Purge les anciennes versions dans le cache `updates/`
        purge_old_purefps_jars(&updates_dir, &canonical_name);

        // Déploie atomiquement dans `<game_dir>/mods/` si le dossier d'instance est accessible
        let mods_dir = Path::new(game_dir).join("mods");
        if std::fs::create_dir_all(&mods_dir).is_ok() {
            let target_mod = mods_dir.join(&canonical_name);
            if copy_file_atomic(&final_cache_path, &target_mod).is_ok() {
                purge_old_purefps_jars(&mods_dir, &canonical_name);
            }
        }

        jar_installed = Some(canonical_name);
    }

    // 2. Auto-remplacement atomique de l'exécutable Windows (`MashClient.exe`)
    if let Some(ref exe) = plan.exe_asset {
        let current_exe = std::env::current_exe()
            .map_err(|e| format!("Chemin de l'exécutable courant inaccessible: {e}"))?;
        let staged_exe = unique_part_path(&current_exe);
        let old_exe = with_appended_ext(&current_exe, "old");
        let expected_exe_sha = checksums
            .get(&exe.name.to_ascii_lowercase())
            .or_else(|| checksums.get("mashclient-windows-portable.exe"))
            .or_else(|| checksums.get("mashclient.exe"))
            .map(String::as_str)
            .ok_or_else(|| {
                format!(
                    "Mise à jour refusée : empreinte SHA-256 absente dans SHA256SUMS.txt pour '{}'.",
                    exe.name
                )
            })?;

        let _ = stream_asset_to_part_file(
            &no_redirect_agent,
            &AssetDownloadSpec {
                asset: exe,
                part_path: &staged_exe,
                expected_magic: b"MZ",
                min_bytes: 32 * 1024,
                expected_sha256: expected_exe_sha,
                base_done: completed_bytes,
                total_plan_bytes: total_bytes,
            },
            proxy,
        )?;

        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            if let Ok(meta) = std::fs::symlink_metadata(&staged_exe) {
                let mut perms = meta.permissions();
                perms.set_mode(0o755);
                let _ = std::fs::set_permissions(&staged_exe, perms);
            }
        }

        if std::fs::symlink_metadata(&old_exe).is_ok_and(|m| m.file_type().is_symlink()) {
            let _ = std::fs::remove_file(&staged_exe);
            return Err("Mise à jour refusée : l'emplacement de sauvegarde .old est un lien symbolique.".to_owned());
        }
        let _ = std::fs::remove_file(&old_exe);
        std::fs::rename(&current_exe, &old_exe).map_err(|e| {
            let _ = std::fs::remove_file(&staged_exe);
            format!("Impossible de renommer l'exécutable actif pour mise à jour: {e}")
        })?;

        if let Err(e) = std::fs::rename(&staged_exe, &current_exe) {
            // Restauration immédiate si le déplacement final échoue
            let _ = std::fs::rename(&old_exe, &current_exe);
            let _ = std::fs::remove_file(&staged_exe);
            return Err(format!("Échec de l'installation du nouvel exécutable: {e}"));
        }

        exe_staged_for_restart = true;
    }

    let _ = proxy.send_event(AppEvent::UpdateProgress {
        percent: 100,
        message: format!("Mise à jour v{} installée.", plan.version),
    });

    Ok(InstallOutcome {
        version: plan.version.clone(),
        jar_installed,
        exe_staged_for_restart,
    })
}

/// Nettoie silencieusement au démarrage l'ancien binaire `.exe.old` laissé par une mise à jour précédente.
pub fn cleanup_old_launcher_binary() {
    if let Ok(current_exe) = std::env::current_exe() {
        let old_a = with_appended_ext(&current_exe, "old");
        let _ = std::fs::remove_file(old_a);
        let old_b = current_exe.with_extension("exe.old");
        let _ = std::fs::remove_file(old_b);
    }
}

/// Relance le nouvel exécutable MashClient installé à l'emplacement courant.
pub fn restart_launcher_process() -> Result<(), String> {
    let current_exe =
        std::env::current_exe().map_err(|e| format!("Exécutable introuvable: {e}"))?;
    Command::new(&current_exe)
        .arg("--after-update")
        .spawn()
        .map(|_| ())
        .map_err(|e| format!("Impossible de relancer {}: {e}", current_exe.display()))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::net::{
        is_trusted_github_api_url, is_trusted_release_download_url,
        resolve_https_redirect_location,
    };

    #[test]
    fn test_parse_semver_variants() {
        assert_eq!(parse_semver("v4.0.0"), Some((4, 0, 0)));
        assert_eq!(parse_semver("mashclient-v4.0.0"), Some((4, 0, 0)));
        assert_eq!(parse_semver("MashClient v4.1.2"), Some((4, 1, 2)));
        assert_eq!(parse_semver("v3.5.0"), Some((3, 5, 0)));
        assert_eq!(parse_semver("3.6.2"), Some((3, 6, 2)));
        assert_eq!(parse_semver("purefps-4.0.0.jar"), Some((4, 0, 0)));
        assert_eq!(parse_semver("PUREFPS-1.0.3.JAR"), Some((1, 0, 3)));
        assert_eq!(parse_semver("PureClient v4.0"), Some((4, 0, 0)));
        assert_eq!(parse_semver("build 1. v2.0.3"), Some((2, 0, 3)));
        assert_eq!(parse_semver("1.0..3"), None);
        assert_eq!(parse_semver("..1.2"), None);
        assert_eq!(parse_semver("192.168.1.1"), None);
        assert_eq!(parse_semver("é😀a"), None);
        assert_eq!(
            extract_purefps_jar_semver("purefps-4.0.0.jar"),
            Some((4, 0, 0))
        );
        assert_eq!(extract_purefps_jar_semver("purefps-4.0.0-sources.jar"), None);
        assert_eq!(extract_purefps_jar_semver("purefps-4.0.0-javadoc.jar"), None);
        assert_eq!(extract_purefps_jar_semver("purefps-../1.0.0.jar"), None);
        assert_eq!(extract_purefps_jar_semver("purefps-1.0.0\0.jar"), None);
        assert_eq!(USER_AGENT, format!("MashClient-Updater/{LAUNCHER_VERSION}"));
    }

    #[test]
    fn test_sha256_nist_vectors_and_streaming() {
        let h_empty = Sha256::new().finalize_hex();
        assert_eq!(
            h_empty,
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        );
        let mut h_abc = Sha256::default();
        h_abc.update(b"a");
        h_abc.update(b"bc");
        assert_eq!(
            h_abc.finalize_hex(),
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        );
        let mut h_56 = Sha256::new();
        h_56.update(b"abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq");
        assert_eq!(
            h_56.finalize_hex(),
            "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
        );
    }

    #[test]
    fn test_parse_sha256sums_hardening() {
        let valid_a = "a".repeat(64);
        let valid_b = "B".repeat(64);
        let valid_c = "c".repeat(64);
        let valid_d = "d".repeat(64);
        let raw = format!(
            "\u{FEFF}# comment\r\n\
             {valid_a}  *purefps-1.0.4.jar\r\n\
             {valid_b}  ./MashClient-Windows-Portable.exe\n\
             {valid_c}  .\\helper.zip\n\
             {short}  too-short.jar\n\
             {nonhex}  non-hex.jar\n\
             {valid_a}  ../escape.jar\n\
             {valid_a}  sub/dir.jar\n\
             {valid_a}  bad\x07ctrl.jar\n\
             {valid_a}  dup.jar\n\
             {valid_d}  DUP.JAR\n",
            short = "a".repeat(63),
            nonhex = "z".repeat(64),
        );
        let sums = parse_sha256sums(&raw);
        assert_eq!(sums.get("purefps-1.0.4.jar"), Some(&valid_a));
        assert_eq!(
            sums.get("mashclient-windows-portable.exe"),
            Some(&"b".repeat(64))
        );
        assert_eq!(sums.get("helper.zip"), Some(&valid_c));
        assert!(!sums.contains_key("too-short.jar"));
        assert!(!sums.contains_key("non-hex.jar"));
        assert!(!sums.contains_key("../escape.jar"));
        assert!(!sums.contains_key("sub/dir.jar"));
        assert!(!sums.contains_key("bad\x07ctrl.jar"));
        assert!(!sums.contains_key("dup.jar"));
    }

    #[test]
    fn test_resolve_https_redirect_location() {
        assert_eq!(
            resolve_https_redirect_location(
                "https://github.com/MyMasha/ProjectFPS/releases/latest",
                "/MyMasha/ProjectFPS/releases/tag/v1.0.3"
            ),
            Some("https://github.com/MyMasha/ProjectFPS/releases/tag/v1.0.3".to_owned())
        );
        assert_eq!(
            resolve_https_redirect_location(
                "https://github.com/a",
                "//evil.example/payload.exe"
            ),
            Some("//evil.example/payload.exe".to_owned())
        );
        assert!(!is_trusted_release_download_url("//evil.example/payload.exe"));
        assert_eq!(
            resolve_https_redirect_location("https://github.com/a", "https://evil.example\\foo"),
            None
        );
    }

    #[test]
    fn test_sanitize_repo() {
        assert_eq!(
            sanitize_repo("MyMasha/ProjectFPS").unwrap(),
            "MyMasha/ProjectFPS"
        );
        assert_eq!(
            sanitize_repo("https://github.com/MyMasha/ProjectFPS.git").unwrap(),
            "MyMasha/ProjectFPS"
        );
        assert!(sanitize_repo("invalid_repo_without_slash").is_err());
    }

    #[test]
    fn test_trusted_url_rejects_backslash_and_broad_clouds() {
        assert!(is_trusted_release_download_url(
            "https://objects.githubusercontent.com/github-production-release-asset/foo"
        ));
        assert!(is_trusted_release_download_url(
            "https://github.com/MyMasha/ProjectFPS/releases/download/v1.0.0/MashClient.exe"
        ));
        assert!(!is_trusted_release_download_url(
            r"https://evil.example\.github.com/payload.exe"
        ));
        assert!(!is_trusted_release_download_url(
            "https://attacker.s3.amazonaws.com/payload.exe"
        ));
        assert!(!is_trusted_release_download_url(
            "https://attacker.blob.core.windows.net/payload.exe"
        ));
        assert!(!is_trusted_github_api_url(
            r"https://api.github.com\evil.example/repos/MyMasha/ProjectFPS"
        ));
    }

    #[test]
    fn test_select_portable_exe_never_picks_setup_installer() {
        let mk = |name: &str| GhAsset {
            name: name.to_owned(),
            url: format!("https://api.github.com/repos/MyMasha/ProjectFPS/releases/assets/{name}"),
            browser_download_url: format!(
                "https://github.com/MyMasha/ProjectFPS/releases/download/v1.0.0/{name}"
            ),
            size: 1_000_000,
        };

        // Même si Setup apparaît AVANT Portable, l'Auto-Updater choisit strictement Portable
        let both = vec![
            mk("MashClient-Windows-Setup.exe"),
            mk("MashClient-Windows-Portable.exe"),
            mk("purefps-1.0.0.jar"),
        ];
        let picked = select_portable_exe_asset(&both).expect("must pick portable exe");
        assert_eq!(picked.name, "MashClient-Windows-Portable.exe");

        // Rétrocompatibilité avec un ancien MashClient.exe
        let legacy = vec![mk("MashClient-Windows-Setup.exe"), mk("MashClient.exe")];
        let picked_legacy = select_portable_exe_asset(&legacy).expect("must pick legacy exe");
        assert_eq!(picked_legacy.name, "MashClient.exe");

        // Ne doit JAMAIS sélectionner un installateur seul
        let only_setup = vec![
            mk("MashClient-Windows-Setup.exe"),
            mk("MashClient-Installer.exe"),
        ];
        assert!(select_portable_exe_asset(&only_setup).is_none());
    }

    #[test]
    fn test_legacy_pre_v1_mod_version_handling() {
        // Sur branche publique 1.x / 2.x, un ancien purefps-4.5.14.jar hérité ne doit pas bloquer purefps-1.0.1.jar
        assert!(is_legacy_pre_v1_mod_version((4, 5, 14), (1, 0, 1)));
        assert!(is_legacy_pre_v1_mod_version((3, 6, 0), (1, 0, 1)));
        assert!(!is_legacy_pre_v1_mod_version((1, 0, 0), (1, 0, 1)));
        assert!(!is_legacy_pre_v1_mod_version((2, 0, 0), (1, 0, 1)));
        // Sur une future branche 3.x+, la règle legacy ne s'applique plus
        assert!(!is_legacy_pre_v1_mod_version((4, 0, 0), (3, 0, 0)));
    }
}
