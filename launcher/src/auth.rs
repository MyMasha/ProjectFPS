//! Authentification Microsoft Officielle par Device Code Flow OAuth2 v2.0
//! (`login.microsoftonline.com/consumers/oauth2/v2.0/devicecode` -> Xbox Live -> XSTS -> Minecraft Services).
//! Code 8 caractères copié automatiquement dans le presse-papiers Windows + ouverture propre de `https://www.microsoft.com/link`.

use crate::config::{effective_ms_client_id, MicrosoftAccount};
use serde::{Deserialize, Serialize};
use serde_json::json;
#[cfg(windows)]
use std::io::Write;
#[cfg(windows)]
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

const MS_SCOPE: &str = "XboxLive.signin offline_access";
const MS_DEVICE_ENDPOINT: &str =
    "https://login.microsoftonline.com/consumers/oauth2/v2.0/devicecode";
const MS_TOKEN_ENDPOINT: &str = "https://login.microsoftonline.com/consumers/oauth2/v2.0/token";
const XBL_AUTH_ENDPOINT: &str = "https://user.auth.xboxlive.com/user/authenticate";
const XSTS_AUTH_ENDPOINT: &str = "https://xsts.auth.xboxlive.com/xsts/authorize";
const MC_LOGIN_ENDPOINT: &str =
    "https://api.minecraftservices.com/authentication/login_with_xbox";
const MC_PROFILE_ENDPOINT: &str = "https://api.minecraftservices.com/minecraft/profile";

fn default_device_code_interval() -> u64 {
    5
}

fn epoch_secs_now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_secs())
        .unwrap_or(0)
}

fn require_ms_client_id() -> Result<String, String> {
    effective_ms_client_id().ok_or_else(|| {
        "Client ID Microsoft OAuth2 non configuré dans cette compilation open-source (définissez MASHCLIENT_MS_CLIENT_ID ou utilisez la release officielle GitHub).".to_owned()
    })
}

#[derive(Clone, Serialize, Deserialize)]
pub struct DeviceCodeChallenge {
    pub device_code: String,
    pub user_code: String,
    pub verification_uri: String,
    pub expires_in: u64,
    #[serde(default = "default_device_code_interval")]
    pub interval: u64,
}

impl std::fmt::Debug for DeviceCodeChallenge {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("DeviceCodeChallenge")
            .field("device_code", &"[REDACTED]")
            .field("user_code", &self.user_code)
            .field("verification_uri", &self.verification_uri)
            .field("expires_in", &self.expires_in)
            .field("interval", &self.interval)
            .finish()
    }
}

#[derive(Deserialize)]
struct OAuthTokenSuccess {
    access_token: String,
    #[serde(default)]
    refresh_token: String,
}

#[derive(Deserialize, Default)]
struct OAuthTokenError {
    #[serde(default)]
    error: String,
}

#[derive(Deserialize)]
struct XblDisplayClaims {
    xui: Vec<XblUhs>,
}

#[derive(Deserialize)]
struct XblUhs {
    uhs: String,
}

#[derive(Deserialize)]
struct XblAuthResp {
    #[serde(rename = "Token")]
    token: String,
    #[serde(rename = "DisplayClaims")]
    display_claims: XblDisplayClaims,
}

#[derive(Deserialize)]
struct XstsErrorBody {
    #[serde(rename = "XErr", default)]
    xerr: u64,
}

#[derive(Deserialize)]
struct McLoginResp {
    access_token: String,
}

#[derive(Deserialize)]
struct McProfileResp {
    id: String,
    name: String,
}

fn sanitize_oauth_error_code(raw: &str) -> String {
    let mut clean = String::with_capacity(raw.len().min(40));
    for c in raw
        .chars()
        .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '-'))
        .take(40)
    {
        clean.push(c);
    }
    if clean.is_empty() {
        "unknown_error".to_owned()
    } else {
        clean
    }
}

fn format_http_failure(service: &str, err: &ureq::Error) -> String {
    match err {
        ureq::Error::Status(code, _) => format!("{service} indisponible (HTTP {code})."),
        ureq::Error::Transport(_) => format!("Impossible de joindre {service} (erreur réseau/TLS)."),
    }
}

fn post_form(
    agent: &ureq::Agent,
    url: &str,
    pairs: &[(&str, &str)],
) -> Result<ureq::Response, Box<ureq::Error>> {
    agent
        .post(url)
        .set("Content-Type", "application/x-www-form-urlencoded")
        .set("Accept", "application/json")
        .send_string(&encode_form(pairs))
        .map_err(Box::new)
}

fn post_json(
    agent: &ureq::Agent,
    url: &str,
    payload: serde_json::Value,
) -> Result<ureq::Response, Box<ureq::Error>> {
    agent
        .post(url)
        .set("Content-Type", "application/json")
        .set("Accept", "application/json")
        .send_json(payload)
        .map_err(Box::new)
}

fn get_mc_profile(
    agent: &ureq::Agent,
    bearer_token: &str,
) -> Result<ureq::Response, Box<ureq::Error>> {
    agent
        .get(MC_PROFILE_ENDPOINT)
        .set("Authorization", &format!("Bearer {bearer_token}"))
        .set("Accept", "application/json")
        .call()
        .map_err(Box::new)
}

fn extract_xbl_uhs(resp: &XblAuthResp) -> Option<String> {
    resp.display_claims
        .xui
        .first()
        .map(|x| x.uhs.trim())
        .filter(|s| !s.is_empty())
        .map(ToOwned::to_owned)
}

pub fn start_device_code_flow() -> Result<DeviceCodeChallenge, String> {
    let client_id = require_ms_client_id()?;
    let agent = http_agent()?;

    let resp = match post_form(
        &agent,
        MS_DEVICE_ENDPOINT,
        &[("client_id", client_id.as_str()), ("scope", MS_SCOPE)],
    ) {
        Ok(r) => r,
        Err(err) => match *err {
            ureq::Error::Status(code, err_resp) => {
                let err_code = err_resp
                    .into_json::<OAuthTokenError>()
                    .ok()
                    .map(|p| sanitize_oauth_error_code(&p.error))
                    .filter(|s| s != "unknown_error");
                return match err_code {
                    Some(ec) => Err(format!("Service Microsoft OAuth2 refusé (HTTP {code}, {ec}).")),
                    None => Err(format!("Service Microsoft OAuth2 indisponible (HTTP {code}).")),
                };
            }
            e => return Err(format_http_failure("Microsoft OAuth2", &e)),
        },
    };

    let challenge = resp
        .into_json::<DeviceCodeChallenge>()
        .map_err(|_| "Réponse Device Code Microsoft invalide.".to_owned())?;
    if challenge.device_code.trim().is_empty() || challenge.user_code.trim().is_empty() {
        return Err("Réponse Device Code Microsoft incomplète.".to_owned());
    }
    Ok(challenge)
}

pub fn poll_device_code_until_complete(
    challenge: &DeviceCodeChallenge,
    cancel_flag: &Arc<AtomicBool>,
) -> Result<MicrosoftAccount, String> {
    let client_id = require_ms_client_id()?;
    let agent = http_agent()?;
    let mut poll_secs = challenge.interval.clamp(3, 15);
    let deadline = Instant::now() + Duration::from_secs(challenge.expires_in.min(900));
    let mut consecutive_transient_errors = 0u32;

    while Instant::now() < deadline {
        if cancel_flag.load(Ordering::Acquire) {
            return Err("Connexion Microsoft annulée.".to_owned());
        }

        // Attente fractionnée 250ms pour répondre instantanément au bouton Annuler et respecter l'expiration
        for _ in 0..(poll_secs * 4) {
            if cancel_flag.load(Ordering::Acquire) {
                return Err("Connexion Microsoft annulée.".to_owned());
            }
            if Instant::now() >= deadline {
                break;
            }
            std::thread::sleep(Duration::from_millis(250));
        }
        if Instant::now() >= deadline {
            break;
        }

        match post_form(
            &agent,
            MS_TOKEN_ENDPOINT,
            &[
                ("grant_type", "urn:ietf:params:oauth:grant-type:device_code"),
                ("client_id", client_id.as_str()),
                ("device_code", challenge.device_code.as_str()),
            ],
        ) {
            Ok(ok_resp) => {
                let tok = ok_resp
                    .into_json::<OAuthTokenSuccess>()
                    .map_err(|_| "Jeton OAuth2 Microsoft illisible.".to_owned())?;
                if tok.access_token.trim().is_empty() {
                    return Err("Jeton OAuth2 Microsoft vide.".to_owned());
                }
                return complete_xbox_and_mc_chain(&agent, &tok.access_token, tok.refresh_token);
            }
            Err(err) => match *err {
                ureq::Error::Status(code, err_resp) => {
                    if code == 429 || (500..=599).contains(&code) {
                        consecutive_transient_errors += 1;
                        if consecutive_transient_errors >= 10 {
                            return Err(format!("Service Microsoft OAuth2 indisponible (HTTP {code})."));
                        }
                        poll_secs = (poll_secs + 5).min(20);
                        continue;
                    }
                    let parsed = err_resp.into_json::<OAuthTokenError>().unwrap_or_default();
                    match parsed.error.as_str() {
                        "authorization_pending" => consecutive_transient_errors = 0,
                        "slow_down" => {
                            consecutive_transient_errors = 0;
                            poll_secs = (poll_secs + 5).min(20);
                        }
                        "authorization_declined" | "access_denied" => {
                            return Err("Autorisation refusée sur le compte Microsoft.".to_owned());
                        }
                        "expired_token" => {
                            return Err("Le code Microsoft a expiré. Relancez la connexion.".to_owned());
                        }
                        other => {
                            let safe_code = sanitize_oauth_error_code(other);
                            return Err(format!(
                                "Erreur d'authentification Microsoft ({safe_code}). Réessayez la connexion."
                            ));
                        }
                    }
                }
                ureq::Error::Transport(_) => {
                    // Tolérance aux micro-coupures réseau pendant l'attente navigateur
                    consecutive_transient_errors += 1;
                    if consecutive_transient_errors >= 20 {
                        return Err(
                            "Impossible de joindre Microsoft OAuth2 (perte réseau persistante)."
                                .to_owned(),
                        );
                    }
                }
            },
        }
    }

    Err("Délai dépassé : validez le code sur microsoft.com/link puis réessayez.".to_owned())
}

pub fn normalize_mc_uuid(raw: &str) -> String {
    let trimmed = raw.trim();
    let mut out = String::with_capacity(trimmed.len().min(32));
    for c in trimmed.chars() {
        if c != '-' {
            out.push(c.to_ascii_lowercase());
        }
    }
    out
}

pub fn refresh_microsoft_session(existing: &MicrosoftAccount) -> Result<MicrosoftAccount, String> {
    if existing.refresh_token.trim().is_empty() {
        return Err("Aucun jeton de rafraîchissement enregistré, reconnectez-vous.".to_owned());
    }
    let client_id = require_ms_client_id()?;
    let agent = http_agent()?;

    let resp = match post_form(
        &agent,
        MS_TOKEN_ENDPOINT,
        &[
            ("client_id", client_id.as_str()),
            ("refresh_token", existing.refresh_token.as_str()),
            ("grant_type", "refresh_token"),
            ("scope", MS_SCOPE),
        ],
    ) {
        Ok(r) => r,
        Err(err) => match *err {
            ureq::Error::Status(400 | 401, err_resp) => {
                let parsed = err_resp.into_json::<OAuthTokenError>().unwrap_or_default();
                if parsed.error.is_empty() {
                    return Err("Session Microsoft expirée : cliquez sur votre compte en haut à droite pour vous reconnecter.".to_owned());
                }
                let safe_code = sanitize_oauth_error_code(&parsed.error);
                return Err(format!(
                    "Session Microsoft expirée ({safe_code}) : cliquez sur votre compte en haut à droite pour vous reconnecter."
                ));
            }
            e => return Err(format_http_failure("Serveur Microsoft OAuth2", &e)),
        },
    };

    let tok = resp
        .into_json::<OAuthTokenSuccess>()
        .map_err(|_| "Réponse de rafraîchissement Microsoft invalide.".to_owned())?;
    if tok.access_token.trim().is_empty() {
        return Err("Réponse de rafraîchissement Microsoft vide.".to_owned());
    }

    let next_refresh = if tok.refresh_token.trim().is_empty() {
        existing.refresh_token.clone()
    } else {
        tok.refresh_token
    };
    complete_xbox_and_mc_chain(&agent, &tok.access_token, next_refresh)
}

fn is_token_fresh_by_clock(obtained_epoch_secs: u64, now_epoch_secs: u64) -> bool {
    obtained_epoch_secs > 0
        && obtained_epoch_secs <= now_epoch_secs.saturating_add(300)
        && now_epoch_secs.saturating_sub(obtained_epoch_secs) < 20 * 3600
}

/// Vérifie qu'un jeton `access_token` Minecraft en cache est réellement accepté par Mojang
/// (`GET https://api.minecraftservices.com/minecraft/profile`) avant d'autoriser un repli hors-rafraîchissement.
/// Empêche de lancer Minecraft avec un jeton expiré qui provoquerait la fausse erreur Mojang 1.8.9
/// `"The authentication servers are currently down for maintenance"` (HTTP 401 corps vide sur `sessionserver`).
pub fn is_cached_mc_token_usable(acc: &MicrosoftAccount) -> bool {
    let tok = acc.access_token.trim();
    if tok.is_empty() || tok == "0" || tok.bytes().any(|b| b <= 0x20 || b == 0x7F) {
        return false;
    }
    let fresh_by_clock = is_token_fresh_by_clock(acc.obtained_epoch_secs, epoch_secs_now());

    let Ok(agent) = http_agent() else {
        return fresh_by_clock;
    };
    match get_mc_profile(&agent, tok) {
        Ok(_) => true,
        Err(err) if matches!(*err, ureq::Error::Status(401 | 403 | 404, _)) => false,
        Err(_) => fresh_by_clock,
    }
}

fn complete_xbox_and_mc_chain(
    agent: &ureq::Agent,
    ms_access_token: &str,
    refresh_token: String,
) -> Result<MicrosoftAccount, String> {
    // 1. Xbox Live Authenticate (préfixe `d=` requis pour les jetons OAuth2 v2.0 consommateurs)
    let xbl = match request_xbl_token(agent, &format!("d={ms_access_token}")) {
        Ok(resp) => resp,
        Err((true, _)) => request_xbl_token(agent, ms_access_token).map_err(|(_, msg)| msg)?,
        Err((false, msg)) => return Err(msg),
    };
    if xbl.token.trim().is_empty() {
        return Err("Jeton Xbox Live vide.".to_owned());
    }
    let xbl_uhs =
        extract_xbl_uhs(&xbl).ok_or_else(|| "Identifiant Xbox UHS introuvable.".to_owned())?;

    // 2. XSTS Authorize
    let xsts_resp = match post_json(
        agent,
        XSTS_AUTH_ENDPOINT,
        json!({
            "Properties": { "SandboxId": "RETAIL", "UserTokens": [xbl.token] },
            "RelyingParty": "rp://api.minecraftservices.com/",
            "TokenType": "JWT"
        }),
    ) {
        Ok(r) => r,
        Err(err) => match *err {
            ureq::Error::Status(401, err_r) => {
                let xerr = err_r.into_json::<XstsErrorBody>().map(|b| b.xerr).unwrap_or(0);
                let msg = match xerr {
                    2_148_916_233 => "Ce compte Microsoft n'a pas encore de profil Xbox (connectez-vous une fois sur xbox.com).",
                    2_148_916_235 => "Xbox Live n'est pas disponible dans la région associée à ce compte Microsoft.",
                    2_148_916_236 | 2_148_916_237 => "Vérification d'âge adulte requise sur le compte Microsoft (xbox.com).",
                    2_148_916_238 => "Compte mineur Microsoft : l'autorisation multijoueur d'un groupe familial Xbox est requise.",
                    _ => "Autorisation Xbox XSTS refusée pour ce compte.",
                };
                return Err(msg.to_owned());
            }
            e => return Err(format_http_failure("Xbox XSTS", &e)),
        },
    };

    let xsts: XblAuthResp = xsts_resp
        .into_json()
        .map_err(|_| "Réponse Xbox XSTS illisible.".to_owned())?;
    if xsts.token.trim().is_empty() {
        return Err("Jeton Xbox XSTS vide.".to_owned());
    }
    let uhs = extract_xbl_uhs(&xsts).unwrap_or(xbl_uhs);

    // 3. Minecraft Services Login
    let mc_login: McLoginResp = post_json(
        agent,
        MC_LOGIN_ENDPOINT,
        json!({ "identityToken": format!("XBL3.0 x={uhs};{}", xsts.token) }),
    )
    .map_err(|e| format_http_failure("Minecraft Services", &e))?
    .into_json()
    .map_err(|_| "Réponse Minecraft Services illisible.".to_owned())?;
    if mc_login.access_token.trim().is_empty() {
        return Err("Jeton Minecraft Services vide.".to_owned());
    }

    // 4. Profil Minecraft Java (Pseudo + UUID)
    let profile_resp = match get_mc_profile(agent, &mc_login.access_token) {
        Ok(r) => r,
        Err(err) => match *err {
            ureq::Error::Status(404, _) => {
                return Err("Ce compte Microsoft ne possède pas de licence Minecraft: Java Edition.".to_owned());
            }
            ureq::Error::Status(401 | 403, _) => {
                return Err("Autorisation Minecraft Services refusée lors de la lecture du profil.".to_owned());
            }
            e => return Err(format_http_failure("Minecraft Profile", &e)),
        },
    };

    let profile: McProfileResp = profile_resp
        .into_json()
        .map_err(|_| "Profil Minecraft illisible.".to_owned())?;
    let clean_uuid = normalize_mc_uuid(&profile.id);
    if profile.name.trim().is_empty()
        || clean_uuid.len() != 32
        || !clean_uuid.bytes().all(|b| b.is_ascii_hexdigit())
    {
        return Err("Profil Minecraft retourné invalide (pseudo ou UUID manquant).".to_owned());
    }

    Ok(MicrosoftAccount {
        username: profile.name.trim().to_owned(),
        uuid: clean_uuid,
        access_token: mc_login.access_token,
        refresh_token,
        obtained_epoch_secs: epoch_secs_now(),
    })
}

/// Retourne `Err((retry_without_prefix, message))` pour ne retenter sans `d=` que sur refus HTTP 400/401.
fn request_xbl_token(agent: &ureq::Agent, ticket: &str) -> Result<XblAuthResp, (bool, String)> {
    let payload = json!({
        "Properties": {
            "AuthMethod": "RPS",
            "SiteName": "user.auth.xboxlive.com",
            "RpsTicket": ticket
        },
        "RelyingParty": "http://auth.xboxlive.com",
        "TokenType": "JWT"
    });

    post_json(agent, XBL_AUTH_ENDPOINT, payload)
        .map_err(|e| {
            let retryable = matches!(*e, ureq::Error::Status(400 | 401, _));
            (retryable, format_http_failure("Xbox Live", &e))
        })?
        .into_json::<XblAuthResp>()
        .map_err(|_| (false, "Réponse Xbox Live invalide.".to_owned()))
}

fn http_agent() -> Result<ureq::Agent, String> {
    let tls = native_tls::TlsConnector::new()
        .map_err(|e| format!("Initialisation TLS Windows Schannel impossible: {e}"))?;
    Ok(ureq::AgentBuilder::new()
        .tls_connector(Arc::new(tls))
        .redirects(0)
        .timeout_connect(Duration::from_secs(10))
        .timeout_read(Duration::from_secs(20))
        .timeout_write(Duration::from_secs(10))
        .build())
}

pub fn is_trusted_ms_verification_uri(url: &str) -> bool {
    let Some(host) = crate::updater::extract_valid_https_host(url) else {
        return false;
    };

    const ALLOWED_MS_HOSTS: &[&str] = &["microsoft.com", "microsoftonline.com", "live.com"];
    ALLOWED_MS_HOSTS.iter().any(|&d| {
        host == d || host.strip_suffix(d).is_some_and(|prefix| prefix.ends_with('.'))
    })
}

#[cfg(windows)]
fn windows_system_tool(relative: &str) -> std::path::PathBuf {
    let root = std::env::var("SystemRoot")
        .or_else(|_| std::env::var("WINDIR"))
        .unwrap_or_else(|_| r"C:\Windows".to_owned());
    std::path::Path::new(&root).join(relative)
}

pub fn open_verification_browser(url: &str) {
    let safe_url = if is_trusted_ms_verification_uri(url) {
        url
    } else {
        "https://www.microsoft.com/link"
    };
    // Ouverture propre via API ShellExecute Windows (`webbrowser`), sans troncature de caractères `&`
    let opened = webbrowser::open(safe_url).is_ok();
    #[cfg(windows)]
    if !opened {
        let explorer = windows_system_tool("explorer.exe");
        let _ = Command::new(&explorer).arg(safe_url).spawn();
    }
    #[cfg(not(windows))]
    let _ = opened;
}

pub fn copy_to_windows_clipboard(text: &str) {
    let copied = crate::win_compat::set_clipboard_unicode(text);
    #[cfg(windows)]
    if !copied {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        let clip = windows_system_tool(r"System32\clip.exe");
        let mut cmd = Command::new(&clip);
        cmd.stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .creation_flags(CREATE_NO_WINDOW);
        if let Ok(mut child) = cmd.spawn() {
            if let Some(mut stdin) = child.stdin.take() {
                let _ = stdin.write_all(text.as_bytes());
            }
            let _ = child.wait();
        }
    }
    #[cfg(not(windows))]
    let _ = copied;
}

pub fn encode_form(pairs: &[(&str, &str)]) -> String {
    let cap = pairs.iter().map(|(k, v)| k.len() + v.len() + 4).sum();
    let mut out = String::with_capacity(cap);
    for (idx, &(k, v)) in pairs.iter().enumerate() {
        if idx > 0 {
            out.push('&');
        }
        push_percent_encoded(&mut out, k);
        out.push('=');
        push_percent_encoded(&mut out, v);
    }
    out
}

fn push_percent_encoded(out: &mut String, input: &str) {
    const HEX_UPPER: &[u8; 16] = b"0123456789ABCDEF";
    for b in input.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            out.push('%');
            out.push(HEX_UPPER[(b >> 4) as usize] as char);
            out.push(HEX_UPPER[(b & 0x0F) as usize] as char);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_percent_encode_form() {
        let encoded = encode_form(&[
            ("client_id", "00000000-0000-0000-0000-000000000000"),
            ("scope", MS_SCOPE),
        ]);
        assert_eq!(
            encoded,
            "client_id=00000000-0000-0000-0000-000000000000&scope=XboxLive.signin%20offline_access"
        );
    }

    #[test]
    fn test_live_microsoft_device_code_endpoint() {
        if effective_ms_client_id().is_none() {
            println!("Skipping live Microsoft OAuth2 test (MASHCLIENT_MS_CLIENT_ID not configured)");
            return;
        }
        let challenge = start_device_code_flow()
            .expect("Live HTTPS request to Microsoft OAuth2 devicecode endpoint must succeed");
        println!(
            "LIVE MS DEVICE CODE OK -> user_code={} verification_uri={} expires_in={}",
            challenge.user_code, challenge.verification_uri, challenge.expires_in
        );
        assert!(!challenge.user_code.is_empty());
        assert!(!challenge.device_code.is_empty());
        assert!(challenge.verification_uri.starts_with("https://"));
    }

    #[test]
    fn test_normalize_mc_uuid_and_empty_token_guard() {
        assert_eq!(
            normalize_mc_uuid(" 550e8400-e29b-41d4-a716-446655440000 "),
            "550e8400e29b41d4a716446655440000"
        );
        assert_eq!(
            normalize_mc_uuid("550e8400e29b41d4a716446655440000"),
            "550e8400e29b41d4a716446655440000"
        );
        let offline_acc = MicrosoftAccount {
            username: "OfflineUser".into(),
            uuid: "00000000000000000000000000000000".into(),
            access_token: "0".into(),
            refresh_token: String::new(),
            obtained_epoch_secs: 0,
        };
        assert!(!is_cached_mc_token_usable(&offline_acc));
        let empty_acc = MicrosoftAccount {
            access_token: "   ".into(),
            ..offline_acc
        };
        assert!(!is_cached_mc_token_usable(&empty_acc));
        let crlf_acc = MicrosoftAccount {
            access_token: "abc\r\nX-Injected: 1".into(),
            ..empty_acc
        };
        assert!(!is_cached_mc_token_usable(&crlf_acc));
        assert_eq!(
            normalize_mc_uuid("550E8400-E29B-41D4-A716-446655440000"),
            "550e8400e29b41d4a716446655440000"
        );
    }

    #[test]
    fn test_device_code_default_interval_and_clock_freshness() {
        let parsed: DeviceCodeChallenge = serde_json::from_str(
            r#"{"device_code":"dev","user_code":"ABCD-1234","verification_uri":"https://www.microsoft.com/link","expires_in":900}"#,
        )
        .expect("RFC 8628 interval omission must default to 5");
        assert_eq!(parsed.interval, 5);

        assert!(is_token_fresh_by_clock(10_000, 10_500));
        assert!(is_token_fresh_by_clock(10_200, 10_000)); // small skew <= 300s
        assert!(!is_token_fresh_by_clock(u64::MAX, 10_000)); // far future rejected
        assert!(!is_token_fresh_by_clock(10_000, 10_000 + 21 * 3600)); // expired rejected
        assert!(!is_token_fresh_by_clock(0, 10_000));
    }
}
