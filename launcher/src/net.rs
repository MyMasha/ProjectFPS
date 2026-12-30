//! Couche réseau HTTPS de confiance partagée par `updater`, `runtimes`, `runner` et `auth` :
//! - Agent TLS natif (`native_tls` / Windows Schannel) sans redirection automatique (`redirects(0)`)
//! - Validation stricte des noms d'hôtes HTTPS et résolution fail-closed de chaque saut de redirection
//! - Allowlists explicites par usage (API GitHub, Releases/Adoptium, bibliothèques Minecraft/Forge/Maven/MultiMC, Microsoft OAuth2)
//! - Lecture bornée des flux texte (SHA256SUMS) et ouverture unifiée des assets GitHub Releases.

use std::io::Read;
use std::sync::Arc;
use std::time::Duration;

pub const GH_API_VERSION: &str = "2022-11-28";

const ALLOWED_RELEASE_DOWNLOAD_DOMAINS: &[&str] = &[
    "github.com",
    "api.github.com",
    "githubusercontent.com",
    "adoptium.net",
];

const ALLOWED_MC_DOWNLOAD_DOMAINS: &[&str] = &[
    "libraries.minecraft.net",
    "resources.download.minecraft.net",
    "piston-data.mojang.com",
    "piston-meta.mojang.com",
    "launchermeta.mojang.com",
    "launcher.mojang.com",
    "maven.minecraftforge.net",
    "repo1.maven.org",
    "files.multimc.org",
    "github.com",
    "githubusercontent.com",
];

const ALLOWED_MS_VERIFICATION_DOMAINS: &[&str] = &[
    "microsoft.com",
    "microsoftonline.com",
    "live.com",
];

const MAX_URL_BYTES: usize = 8192;
const MAX_REDIRECT_HOPS: usize = 5;

/// Construit un agent HTTP `ureq` utilisant le magasin TLS natif du système (TLS 1.2+ minimum)
/// sans redirection automatique et avec timeouts explicites non nuls.
pub fn build_no_redirect_agent(
    connect_secs: u64,
    read_secs: u64,
    write_secs: u64,
) -> Result<ureq::Agent, String> {
    let tls = Arc::new(
        native_tls::TlsConnector::builder()
            .min_protocol_version(Some(native_tls::Protocol::Tlsv12))
            .build()
            .map_err(|e| format!("Initialisation TLS impossible: {e}"))?,
    );
    Ok(ureq::AgentBuilder::new()
        .tls_connector(tls)
        .redirects(0)
        .timeout_connect(Duration::from_secs(connect_secs.max(1)))
        .timeout_read(Duration::from_secs(read_secs.max(1)))
        .timeout_write(Duration::from_secs(write_secs.max(1)))
        .build())
}

/// Vérifie qu'un nom d'hôte normalisé correspond exactement à `domain` ou est un sous-domaine strict (`*.domain`).
#[inline]
pub fn host_matches_domain(host: &str, domain: &str) -> bool {
    if host.is_empty() || domain.is_empty() {
        return false;
    }
    host == domain
        || (host.len() > domain.len()
            && host.ends_with(domain)
            && host.as_bytes()[host.len() - domain.len() - 1] == b'.')
}

#[inline]
fn host_matches_any(host: &str, allowed_domains: &[&str]) -> bool {
    allowed_domains
        .iter()
        .any(|domain| host_matches_domain(host, domain))
}

/// Extrait et valide strictement le nom d'hôte ASCII d'une URL `https://` :
/// rejette les antislashs (`\`, différentiel WHATWG), `@`, ports autres que 443,
/// caractères de contrôle/espaces, labels vides ou >63 octets, et caractères hors `[a-z0-9.-]`.
pub fn extract_valid_https_host(url: &str) -> Option<String> {
    if url.len() > MAX_URL_BYTES {
        return None;
    }
    let rest = url.strip_prefix("https://")?;
    if url.bytes().any(|b| b <= 0x20 || b == 0x7F || b == b'\\') {
        return None;
    }
    let authority = rest.split(['/', '?', '#']).next().unwrap_or("");
    if authority.is_empty() || authority.contains('@') {
        return None;
    }
    let host_raw = match authority.rsplit_once(':') {
        Some((h, "443")) => h,
        Some(_) => return None,
        None => authority,
    };
    if host_raw.is_empty()
        || host_raw.len() > 253
        || host_raw.starts_with('.')
        || host_raw.ends_with('.')
        || host_raw.contains("..")
    {
        return None;
    }
    let host = host_raw.to_ascii_lowercase();
    if !host
        .bytes()
        .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'.' || b == b'-')
    {
        return None;
    }
    if host
        .split('.')
        .any(|lbl| lbl.is_empty() || lbl.len() > 63 || lbl.starts_with('-') || lbl.ends_with('-'))
    {
        return None;
    }
    Some(host)
}

/// Résout un en-tête HTTP `Location` lors d'une redirection HTTPS en rejetant antislashs et contrôles.
/// Les chemins relatifs `/...` (hors `//...`) sont rattachés à l'hôte HTTPS courant.
pub fn resolve_https_redirect_location(current_url: &str, location: &str) -> Option<String> {
    let loc = location.trim();
    if loc.is_empty()
        || loc.len() > MAX_URL_BYTES
        || loc.bytes().any(|b| b <= 0x20 || b == 0x7F || b == b'\\')
    {
        return None;
    }
    if loc.starts_with('/') && !loc.starts_with("//") {
        let host = extract_valid_https_host(current_url)?;
        let resolved = format!("https://{host}{loc}");
        (resolved.len() <= MAX_URL_BYTES).then_some(resolved)
    } else {
        Some(loc.to_owned())
    }
}

/// Allowlist stricte pour les requêtes vers l'API GitHub Releases (`https://api.github.com/repos/...`),
/// bloquant toute traversée de chemin hors `/repos/`.
pub fn is_trusted_github_api_url(url: &str) -> bool {
    let Some(rest) = url.strip_prefix("https://api.github.com/repos/") else {
        return false;
    };
    if !extract_valid_https_host(url).is_some_and(|h| h == "api.github.com") {
        return false;
    }
    let path = rest.split(['?', '#']).next().unwrap_or("");
    if path.is_empty() {
        return false;
    }
    !path.split('/').any(|seg| {
        seg == "."
            || seg == ".."
            || seg.eq_ignore_ascii_case("%2e")
            || seg.eq_ignore_ascii_case("%2e%2e")
            || seg.eq_ignore_ascii_case(".%2e")
            || seg.eq_ignore_ascii_case("%2e.")
            || crate::fs_utils::find_ascii_ignore_case(seg, "%2f").is_some()
    })
}

/// Allowlist stricte pour les téléchargements GitHub Releases & Eclipse Adoptium.
pub fn is_trusted_release_download_url(url: &str) -> bool {
    extract_valid_https_host(url)
        .is_some_and(|host| host_matches_any(&host, ALLOWED_RELEASE_DOWNLOAD_DOMAINS))
}

/// Allowlist stricte pour les bibliothèques/natifs Minecraft 1.8.9, Forge, Maven Central et MultiMC.
pub fn is_trusted_mc_download_url(url: &str) -> bool {
    extract_valid_https_host(url)
        .is_some_and(|host| host_matches_any(&host, ALLOWED_MC_DOWNLOAD_DOMAINS))
}

/// Allowlist stricte pour l'URL de vérification navigateur OAuth2 Microsoft Device Code.
pub fn is_trusted_ms_verification_uri(url: &str) -> bool {
    extract_valid_https_host(url)
        .is_some_and(|host| host_matches_any(&host, ALLOWED_MS_VERIFICATION_DOMAINS))
}

/// Allowlist stricte pour l'endpoint officiel Mojang Session Server
/// (`https://sessionserver.mojang.com/session/minecraft/profile/<uuid32hex>`).
pub fn is_trusted_mojang_session_profile_url(url: &str) -> bool {
    if extract_valid_https_host(url).as_deref() != Some("sessionserver.mojang.com") {
        return false;
    }
    let Some(uuid_part) = url.strip_prefix("https://sessionserver.mojang.com/session/minecraft/profile/") else {
        return false;
    };
    crate::fs_utils::is_hex_of_len(uuid_part, 32)
}

/// Valide strictement une URL de texture de skin Mojang (`textures.minecraft.net/texture/<id>`)
/// et met à niveau `http://` (format historique du payload Mojang) vers `https://`.
pub fn normalize_trusted_mojang_texture_url(raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.len() > MAX_URL_BYTES {
        return None;
    }
    let rest = crate::fs_utils::strip_prefix_ci(trimmed, "https://")
        .or_else(|| crate::fs_utils::strip_prefix_ci(trimmed, "http://"))?;
    let https_candidate = format!("https://{rest}");
    if extract_valid_https_host(&https_candidate).as_deref() != Some("textures.minecraft.net") {
        return None;
    }
    let slash_idx = rest.find('/')?;
    let path = &rest[slash_idx..];
    let tex_id = path.strip_prefix("/texture/")?;
    if tex_id.is_empty()
        || tex_id.len() > 128
        || !tex_id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-'))
    {
        return None;
    }
    Some(format!("https://textures.minecraft.net/texture/{tex_id}"))
}

/// Allowlist stricte HTTPS pour les textures officielles Mojang (`https://textures.minecraft.net/texture/<id>`).
pub fn is_trusted_mojang_texture_url(url: &str) -> bool {
    url.starts_with("https://") && normalize_trusted_mojang_texture_url(url).as_deref() == Some(url)
}

/// Allowlist stricte HTTPS pour l'API publique LRCLIB (`https://lrclib.net/api/...`),
/// bloquant HTTP en clair, sous-domaines arbitraires, ports non standard et traversées de chemin.
pub fn is_allowed_lyrics_url(url: &str) -> bool {
    if extract_valid_https_host(url).as_deref() != Some("lrclib.net") {
        return false;
    }
    let Some(rest) = url.strip_prefix("https://") else {
        return false;
    };
    let Some(slash_idx) = rest.find('/') else {
        return false;
    };
    let path_and_query = &rest[slash_idx..];
    let path = path_and_query.split(['?', '#']).next().unwrap_or("");
    if !path.starts_with("/api/") {
        return false;
    }
    !path.split('/').any(|seg| {
        seg == "."
            || seg == ".."
            || seg.eq_ignore_ascii_case("%2e")
            || seg.eq_ignore_ascii_case("%2e%2e")
            || seg.eq_ignore_ascii_case(".%2e")
            || seg.eq_ignore_ascii_case("%2e.")
            || crate::fs_utils::find_ascii_ignore_case(seg, "%2f").is_some()
    })
}

pub enum LyricsHttpError {
    NotFound,
    Other(String),
}

pub enum GhApiError {
    Status(u16),
    Other(String),
}

enum HttpStep {
    Ok(Box<ureq::Response>),
    Redirect(Option<String>),
    Status(u16),
    Err(String),
}

enum TrustedHttpError {
    UntrustedUrl(String),
    MissingLocation(String),
    TooManyRedirects,
    Status(u16, String),
    Transport(String, String),
}

fn call_no_redirect_step(req: ureq::Request, current_url: &str) -> HttpStep {
    let extract_loc = |resp: &ureq::Response| {
        resp.header("Location")
            .and_then(|l| resolve_https_redirect_location(current_url, l))
    };
    match req.call() {
        Ok(resp) if matches!(resp.status(), 301 | 302 | 303 | 307 | 308) => {
            HttpStep::Redirect(extract_loc(&resp))
        }
        Ok(resp) if (200..300).contains(&resp.status()) => HttpStep::Ok(Box::new(resp)),
        Ok(resp) => HttpStep::Status(resp.status()),
        Err(ureq::Error::Status(301 | 302 | 303 | 307 | 308, redirect_resp)) => {
            HttpStep::Redirect(extract_loc(&redirect_resp))
        }
        Err(ureq::Error::Status(code, _)) => HttpStep::Status(code),
        Err(e) => HttpStep::Err(e.to_string()),
    }
}

fn apply_gh_headers(req: ureq::Request, accept: &str, user_agent: &str) -> ureq::Request {
    req.set("Accept", accept)
        .set("User-Agent", user_agent)
        .set("X-GitHub-Api-Version", GH_API_VERSION)
}

/// Boucle fail-closed unique validant l'allowlist HTTPS avant l'URL initiale ET avant chaque saut de redirection (max 5).
fn fetch_trusted_get(
    no_redirect_agent: &ureq::Agent,
    initial_url: &str,
    is_allowed_url: impl Fn(&str) -> bool,
    configure_request: impl Fn(ureq::Request) -> ureq::Request,
) -> Result<ureq::Response, TrustedHttpError> {
    let mut current = initial_url.to_owned();
    for _ in 0..=MAX_REDIRECT_HOPS {
        if !is_allowed_url(&current) {
            return Err(TrustedHttpError::UntrustedUrl(current));
        }
        match call_no_redirect_step(configure_request(no_redirect_agent.get(&current)), &current) {
            HttpStep::Ok(resp) => return Ok(*resp),
            HttpStep::Redirect(Some(loc)) => current = loc,
            HttpStep::Redirect(None) => return Err(TrustedHttpError::MissingLocation(current)),
            HttpStep::Status(code) => return Err(TrustedHttpError::Status(code, current)),
            HttpStep::Err(e) => return Err(TrustedHttpError::Transport(current, e)),
        }
    }
    Err(TrustedHttpError::TooManyRedirects)
}

/// Exécute une requête GET authentifiée par allowlist stricte vers `api.github.com/repos/...`.
pub fn fetch_trusted_github_api_get(
    no_redirect_agent: &ureq::Agent,
    initial_url: &str,
    accept: &str,
    user_agent: &str,
) -> Result<ureq::Response, GhApiError> {
    fetch_trusted_get(
        no_redirect_agent,
        initial_url,
        is_trusted_github_api_url,
        |req| apply_gh_headers(req, accept, user_agent),
    )
    .map_err(|err| match err {
        TrustedHttpError::UntrustedUrl(url) => GhApiError::Other(format!(
            "URL API GitHub refusée (domaine ou protocole non fiable) : {url}"
        )),
        TrustedHttpError::MissingLocation(_) => {
            GhApiError::Other("Redirection API GitHub sans en-tête Location valide.".to_owned())
        }
        TrustedHttpError::TooManyRedirects => {
            GhApiError::Other("Trop de redirections HTTPS sur l'API GitHub.".to_owned())
        }
        TrustedHttpError::Status(code, _) => GhApiError::Status(code),
        TrustedHttpError::Transport(_, e) => GhApiError::Other(e),
    })
}

/// Suit une chaîne de redirections HTTPS de téléchargement (GitHub / GitHubUserContent / Adoptium).
pub fn fetch_trusted_redirect_chain(
    no_redirect_agent: &ureq::Agent,
    initial_url: &str,
    user_agent: &str,
) -> Result<ureq::Response, String> {
    fetch_trusted_get(
        no_redirect_agent,
        initial_url,
        is_trusted_release_download_url,
        |req| req.set("User-Agent", user_agent),
    )
    .map_err(|err| match err {
        TrustedHttpError::UntrustedUrl(url) => {
            format!("URL de téléchargement refusée (domaine ou protocole non fiable) : {url}")
        }
        TrustedHttpError::MissingLocation(_) => {
            "Redirection HTTPS sans en-tête Location valide.".to_owned()
        }
        TrustedHttpError::TooManyRedirects => {
            "Trop de redirections HTTPS lors du téléchargement.".to_owned()
        }
        TrustedHttpError::Status(code, _) => {
            format!("Statut HTTP inattendu {code} lors du téléchargement.")
        }
        TrustedHttpError::Transport(_, e) => format!("Téléchargement échoué: {e}"),
    })
}

/// Ouvre le flux de téléchargement d'un asset GitHub Release : tente d'abord l'API Releases
/// (`Accept: application/octet-stream`) avec suivi fail-closed de la redirection, puis bascule
/// sur `browser_url` via `fetch_trusted_redirect_chain`.
pub fn open_trusted_github_asset_stream(
    no_redirect_agent: &ureq::Agent,
    api_url: Option<&str>,
    browser_url: &str,
    user_agent: &str,
) -> Result<ureq::Response, String> {
    if let Some(aurl) = api_url.filter(|u| is_trusted_github_api_url(u)) {
        let api_req = apply_gh_headers(
            no_redirect_agent.get(aurl),
            "application/octet-stream",
            user_agent,
        );
        match call_no_redirect_step(api_req, aurl) {
            HttpStep::Ok(resp) => return Ok(*resp),
            HttpStep::Redirect(Some(loc)) => {
                return fetch_trusted_redirect_chain(no_redirect_agent, &loc, user_agent);
            }
            HttpStep::Redirect(None) | HttpStep::Status(_) | HttpStep::Err(_) => {}
        }
    }

    if browser_url.is_empty() {
        Err("URL de téléchargement GitHub absente ou non fiable.".to_owned())
    } else {
        fetch_trusted_redirect_chain(no_redirect_agent, browser_url, user_agent)
    }
}

/// Lit un corps HTTP avec borne stricte d'octets (rejette sans troncature silencieuse ni dépassement d'entier).
pub fn read_response_bytes_bounded(
    resp: ureq::Response,
    max_bytes: u64,
    label: &str,
) -> Result<Vec<u8>, String> {
    if resp
        .header("Content-Length")
        .and_then(|s| s.trim().parse::<u64>().ok())
        .is_some_and(|cl| cl > max_bytes)
    {
        return Err(format!(
            "Fichier {label} refusé : taille supérieure à la limite autorisée."
        ));
    }
    let read_cap = max_bytes.saturating_add(1);
    let mut buf = Vec::new();
    resp.into_reader()
        .take(read_cap)
        .read_to_end(&mut buf)
        .map_err(|e| format!("Lecture {label} impossible: {e}"))?;
    if max_bytes < u64::MAX && (buf.len() as u64) > max_bytes {
        return Err(format!(
            "Fichier {label} refusé : taille supérieure à la limite autorisée."
        ));
    }
    Ok(buf)
}

/// Télécharge et lit un fichier texte de confiance (ex. `SHA256SUMS.txt`) avec limite stricte d'octets.
pub fn fetch_trusted_text_asset(
    no_redirect_agent: &ureq::Agent,
    api_url: Option<&str>,
    browser_url: &str,
    user_agent: &str,
    max_bytes: u64,
    label: &str,
) -> Result<String, String> {
    let resp = open_trusted_github_asset_stream(no_redirect_agent, api_url, browser_url, user_agent)?;
    let bytes = read_response_bytes_bounded(resp, max_bytes, label)?;
    String::from_utf8(bytes).map_err(|e| format!("Encodage UTF-8 {label} invalide: {e}"))
}

/// Ouvre un téléchargement HTTPS de confiance pour les bibliothèques/natifs Minecraft/Forge/Maven/MultiMC.
pub fn open_trusted_mc_download(
    agent: &ureq::Agent,
    url: &str,
    user_agent: &str,
) -> Result<ureq::Response, String> {
    fetch_trusted_get(agent, url, is_trusted_mc_download_url, |req| {
        req.set("User-Agent", user_agent)
    })
    .map_err(|err| match err {
        TrustedHttpError::UntrustedUrl(bad) => {
            format!("Refused untrusted or non-HTTPS download URL: {bad}")
        }
        TrustedHttpError::MissingLocation(cur) => {
            format!("Redirect missing valid Location header for {cur}")
        }
        TrustedHttpError::TooManyRedirects => {
            format!("Too many HTTPS redirects while downloading {url}")
        }
        TrustedHttpError::Status(code, cur) => {
            format!("Unexpected HTTP status {code} while downloading {cur}")
        }
        TrustedHttpError::Transport(cur, e) => format!("Download failed for {cur}: {e}"),
    })
}

/// Télécharge des octets depuis un endpoint Mojang officiel (`sessionserver.mojang.com` / `textures.minecraft.net`)
/// avec validation fail-closed avant chaque redirection et plafond strict de taille.
pub fn fetch_trusted_mojang_bytes(
    no_redirect_agent: &ureq::Agent,
    url: &str,
    is_allowed: impl Fn(&str) -> bool,
    max_bytes: u64,
    label: &str,
) -> Result<Vec<u8>, String> {
    const UA: &str = concat!("MashClient/", env!("CARGO_PKG_VERSION"));
    let resp = fetch_trusted_get(no_redirect_agent, url, is_allowed, |req| {
        req.set("User-Agent", UA)
    })
    .map_err(|err| match err {
        TrustedHttpError::UntrustedUrl(bad) => {
            format!("URL Mojang refusée ({label}) : {bad}")
        }
        TrustedHttpError::MissingLocation(_) => {
            format!("Redirection Mojang sans en-tête Location valide ({label}).")
        }
        TrustedHttpError::TooManyRedirects => {
            format!("Trop de redirections HTTPS Mojang ({label}).")
        }
        TrustedHttpError::Status(code, _) => {
            format!("Statut HTTP {code} inattendu lors de la lecture {label}.")
        }
        TrustedHttpError::Transport(_, e) => format!("Erreur réseau Mojang ({label}): {e}"),
    })?;
    read_response_bytes_bounded(resp, max_bytes, label)
}

/// Exécute une requête GET HTTPS fail-closed vers `https://lrclib.net/api/...` avec validation
/// stricte de l'allowlist à chaque saut de redirection et borne stricte sur la taille de réponse.
pub fn fetch_trusted_lyrics_json(
    no_redirect_agent: &ureq::Agent,
    url: &str,
    user_agent: &str,
    max_bytes: u64,
) -> Result<Vec<u8>, LyricsHttpError> {
    let resp = fetch_trusted_get(no_redirect_agent, url, is_allowed_lyrics_url, |req| {
        req.set("User-Agent", user_agent)
            .set("Accept", "application/json")
    })
    .map_err(|err| match err {
        TrustedHttpError::UntrustedUrl(bad) => {
            LyricsHttpError::Other(format!("URL paroles LRCLIB refusée : {bad}"))
        }
        TrustedHttpError::MissingLocation(_) => {
            LyricsHttpError::Other("Redirection LRCLIB sans en-tête Location valide.".to_owned())
        }
        TrustedHttpError::TooManyRedirects => {
            LyricsHttpError::Other("Trop de redirections HTTPS vers LRCLIB.".to_owned())
        }
        TrustedHttpError::Status(404, _) => LyricsHttpError::NotFound,
        TrustedHttpError::Status(code, _) => {
            LyricsHttpError::Other(format!("Statut HTTP {code} inattendu depuis LRCLIB."))
        }
        TrustedHttpError::Transport(_, e) => {
            LyricsHttpError::Other(format!("Erreur réseau LRCLIB: {e}"))
        }
    })?;
    read_response_bytes_bounded(resp, max_bytes, "lyrics JSON").map_err(LyricsHttpError::Other)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_host_matches_domain_and_extract_valid_https_host() {
        assert!(host_matches_domain("github.com", "github.com"));
        assert!(host_matches_domain("objects.githubusercontent.com", "githubusercontent.com"));
        assert!(!host_matches_domain("evilgithub.com", "github.com"));
        assert!(!host_matches_domain("github.com.evil.example", "github.com"));
        assert!(!host_matches_domain("evil.", ""));
        assert!(!host_matches_domain("", "github.com"));

        assert_eq!(
            extract_valid_https_host("https://API.GitHub.com:443/repos/a/b"),
            Some("api.github.com".to_owned())
        );
        assert_eq!(extract_valid_https_host("http://github.com/a/b"), None);
        assert_eq!(extract_valid_https_host("https://user@github.com/a"), None);
        assert_eq!(extract_valid_https_host("https://user:pass@github.com/a"), None);
        assert_eq!(extract_valid_https_host("https://github.com:8443/a"), None);
        assert_eq!(extract_valid_https_host("https://github.com:/a"), None);
        assert_eq!(extract_valid_https_host("https://[::1]:443/a"), None);
        assert_eq!(extract_valid_https_host("https://github.com./a"), None);
        assert_eq!(
            extract_valid_https_host(&format!("https://{}.github.com/a", "a".repeat(64))),
            None
        );
        assert_eq!(
            extract_valid_https_host(r"https://evil.example\.github.com/payload.exe"),
            None
        );
        assert!(build_no_redirect_agent(0, 0, 0).is_ok());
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
        assert_eq!(
            resolve_https_redirect_location("https://github.com/a", "https://github.com/a\r\nX: 1"),
            None
        );
    }

    #[test]
    fn test_allowlists_preserve_security_policies() {
        assert!(is_trusted_github_api_url(
            "https://api.github.com/repos/MyMasha/ProjectFPS/releases/latest"
        ));
        assert!(!is_trusted_github_api_url(
            "https://api.github.com/repos/../users/victim"
        ));
        assert!(!is_trusted_github_api_url(
            "https://api.github.com/repos/%2e%2e/users/victim"
        ));
        assert!(!is_trusted_github_api_url(
            "https://api.github.com/repos/"
        ));
        assert!(!is_trusted_github_api_url(
            r"https://api.github.com\evil.example/repos/MyMasha/ProjectFPS"
        ));
        assert!(is_trusted_release_download_url(
            "https://objects.githubusercontent.com/github-production-release-asset/foo"
        ));
        assert!(is_trusted_release_download_url(
            "https://api.adoptium.net/v3/binary/latest/8/ga/windows/x64/jre/hotspot/normal/eclipse"
        ));
        assert!(!is_trusted_release_download_url(
            "https://attacker.s3.amazonaws.com/payload.exe"
        ));
        assert!(!is_trusted_release_download_url(
            "https://attacker.blob.core.windows.net/payload.exe"
        ));

        assert!(is_trusted_mc_download_url(
            "https://libraries.minecraft.net/org/lwjgl/lwjgl/2.9.4/lwjgl.jar"
        ));
        assert!(is_trusted_mc_download_url(
            "https://files.multimc.org/maven/org/apache/logging/log4j/log4j-core/2.0-beta9-fixed/log4j-core-2.0-beta9-fixed.jar"
        ));
        assert!(!is_trusted_mc_download_url(
            "https://evil.example/minecraft.jar"
        ));
        assert!(!is_trusted_mc_download_url(
            "https://user@libraries.minecraft.net/foo.jar"
        ));

        assert!(is_trusted_ms_verification_uri("https://www.microsoft.com/link"));
        assert!(is_trusted_ms_verification_uri(
            "https://login.microsoftonline.com/common/oauth2/deviceauth"
        ));
        assert!(is_trusted_ms_verification_uri("https://login.live.com/oauth20_remoteconnect.srf"));
        assert!(!is_trusted_ms_verification_uri("https://microsoft.com.evil.example/link"));
        assert!(!is_trusted_ms_verification_uri("http://www.microsoft.com/link"));

        // Mojang sessionserver & textures.minecraft.net strict allowlists
        assert!(is_trusted_mojang_session_profile_url(
            "https://sessionserver.mojang.com/session/minecraft/profile/069a79f444e94726a5befca90e38aaf5"
        ));
        assert!(!is_trusted_mojang_session_profile_url(
            "http://sessionserver.mojang.com/session/minecraft/profile/069a79f444e94726a5befca90e38aaf5"
        ));
        assert!(!is_trusted_mojang_session_profile_url(
            "https://sessionserver.mojang.com/session/minecraft/profile/069a79f4-44e9-4726-a5be-fca90e38aaf5"
        ));
        assert!(!is_trusted_mojang_session_profile_url(
            "https://sessionserver.mojang.com/session/minecraft/profile/069a79f444e94726a5befca90e38aaf5?unsigned=false"
        ));
        assert!(!is_trusted_mojang_session_profile_url(
            "https://evil.sessionserver.mojang.com/session/minecraft/profile/069a79f444e94726a5befca90e38aaf5"
        ));

        assert_eq!(
            normalize_trusted_mojang_texture_url(
                "http://textures.minecraft.net/texture/1a4af718455d4aab528e7a61f86fa25e6a369d1768dcb13f7df319a713eb810b"
            )
            .as_deref(),
            Some("https://textures.minecraft.net/texture/1a4af718455d4aab528e7a61f86fa25e6a369d1768dcb13f7df319a713eb810b")
        );
        assert_eq!(
            normalize_trusted_mojang_texture_url(
                "HTTPS://Textures.Minecraft.NET/texture/abcDEF012345"
            )
            .as_deref(),
            Some("https://textures.minecraft.net/texture/abcDEF012345")
        );
        assert!(is_trusted_mojang_texture_url(
            "https://textures.minecraft.net/texture/abc123"
        ));
        assert!(!is_trusted_mojang_texture_url(
            "http://textures.minecraft.net/texture/abc123"
        ));
        assert!(normalize_trusted_mojang_texture_url(
            "https://textures.minecraft.net.evil.example/texture/abc123"
        )
        .is_none());
        assert!(normalize_trusted_mojang_texture_url(
            "https://sub.textures.minecraft.net/texture/abc123"
        )
        .is_none());
        assert!(normalize_trusted_mojang_texture_url(
            "https://textures.minecraft.net:8443/texture/abc123"
        )
        .is_none());
        assert!(normalize_trusted_mojang_texture_url(
            "https://user@textures.minecraft.net/texture/abc123"
        )
        .is_none());
        assert!(normalize_trusted_mojang_texture_url(
            "https://textures.minecraft.net/texture/../secret"
        )
        .is_none());
        assert!(normalize_trusted_mojang_texture_url(
            "https://textures.minecraft.net/texture/abc123?foo=bar"
        )
        .is_none());
        assert!(normalize_trusted_mojang_texture_url(
            "https://textures.minecraft.net/other/abc123"
        )
        .is_none());
        assert!(normalize_trusted_mojang_texture_url(
            "https://crafatar.com/avatars/069a79f444e94726a5befca90e38aaf5"
        )
        .is_none());

        // Strict LRCLIB HTTPS allowlist (`https://lrclib.net/api/...`)
        assert!(is_allowed_lyrics_url(
            "https://lrclib.net/api/get?artist_name=Daft%20Punk&track_name=One%20More%20Time&duration=320"
        ));
        assert!(is_allowed_lyrics_url(
            "https://lrclib.net/api/search?track_name=Starboy&artist_name=The%20Weeknd"
        ));
        assert!(is_allowed_lyrics_url(
            "https://lrclib.net:443/api/get?track_name=Test"
        ));
        assert!(!is_allowed_lyrics_url(
            "http://lrclib.net/api/get?track_name=Test"
        ));
        assert!(!is_allowed_lyrics_url(
            "https://sub.lrclib.net/api/get?track_name=Test"
        ));
        assert!(!is_allowed_lyrics_url(
            "https://lrclib.net.evil.example/api/get?track_name=Test"
        ));
        assert!(!is_allowed_lyrics_url(
            "https://lrclib.net:8443/api/get?track_name=Test"
        ));
        assert!(!is_allowed_lyrics_url(
            "https://user@lrclib.net/api/get?track_name=Test"
        ));
        assert!(!is_allowed_lyrics_url(
            "https://lrclib.net/api/../secret"
        ));
        assert!(!is_allowed_lyrics_url(
            "https://lrclib.net/api/%2e%2e/secret"
        ));
        assert!(!is_allowed_lyrics_url(
            "https://lrclib.net/other/path"
        ));
        assert!(!is_allowed_lyrics_url(
            r"https://lrclib.net\evil.example/api/get"
        ));
    }
}
