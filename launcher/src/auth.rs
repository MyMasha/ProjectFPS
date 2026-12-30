//! Authentification Microsoft Officielle par Device Code Flow OAuth2 v2.0
//! (`login.microsoftonline.com/consumers/oauth2/v2.0/devicecode` -> Xbox Live -> XSTS -> Minecraft Services).
//! Code 8 caractères copié automatiquement dans le presse-papiers Windows + ouverture propre de `https://www.microsoft.com/link`.

use crate::config::{effective_ms_client_id, MicrosoftAccount};
use crate::fs_utils::{epoch_secs_now, is_hex_of_len, is_regular_file, write_bytes_atomic, HEX_UPPER};
use crate::net::{
    build_no_redirect_agent, fetch_trusted_mojang_bytes, is_trusted_mojang_session_profile_url,
    is_trusted_mojang_texture_url, is_trusted_ms_verification_uri,
    normalize_trusted_mojang_texture_url, read_response_bytes_bounded,
};
use serde::de::DeserializeOwned;
use serde::{Deserialize, Serialize};
use serde_json::json;
use std::io::Read;
#[cfg(windows)]
use std::io::Write;
use std::path::{Path, PathBuf};
#[cfg(windows)]
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime};

const MS_SCOPE: &str = "XboxLive.signin offline_access";
const MS_DEVICE_ENDPOINT: &str =
    "https://login.microsoftonline.com/consumers/oauth2/v2.0/devicecode";
const MS_TOKEN_ENDPOINT: &str = "https://login.microsoftonline.com/consumers/oauth2/v2.0/token";
const XBL_AUTH_ENDPOINT: &str = "https://user.auth.xboxlive.com/user/authenticate";
const XSTS_AUTH_ENDPOINT: &str = "https://xsts.auth.xboxlive.com/xsts/authorize";
const MC_LOGIN_ENDPOINT: &str =
    "https://api.minecraftservices.com/authentication/login_with_xbox";
const MC_PROFILE_ENDPOINT: &str = "https://api.minecraftservices.com/minecraft/profile";
const DEFAULT_MS_VERIFICATION_URI: &str = "https://www.microsoft.com/link";
const MAX_AUTH_JSON_BYTES: u64 = 256 * 1024;

fn default_device_code_interval() -> u64 {
    5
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

fn is_valid_token_str(s: &str) -> bool {
    !s.is_empty() && !s.bytes().any(|b| b <= 0x20 || b == 0x7F)
}

fn is_valid_mc_username(s: &str) -> bool {
    !s.is_empty() && s.len() <= 32 && !s.bytes().any(|b| b < 0x20 || b == 0x7F)
}

fn read_json_bounded<T: DeserializeOwned>(resp: ureq::Response) -> Option<T> {
    let bytes = read_response_bytes_bounded(resp, MAX_AUTH_JSON_BYTES, "auth JSON").ok()?;
    serde_json::from_slice(&bytes).ok()
}

fn ensure_2xx(resp: ureq::Response) -> Result<ureq::Response, Box<ureq::Error>> {
    if (200..300).contains(&resp.status()) {
        Ok(resp)
    } else {
        Err(Box::new(ureq::Error::Status(resp.status(), resp)))
    }
}

fn post_form(
    agent: &ureq::Agent,
    url: &str,
    pairs: &[(&str, &str)],
) -> Result<ureq::Response, Box<ureq::Error>> {
    let resp = agent
        .post(url)
        .set("Content-Type", "application/x-www-form-urlencoded")
        .set("Accept", "application/json")
        .send_string(&encode_form(pairs))
        .map_err(Box::new)?;
    ensure_2xx(resp)
}

fn post_json(
    agent: &ureq::Agent,
    url: &str,
    payload: serde_json::Value,
) -> Result<ureq::Response, Box<ureq::Error>> {
    let resp = agent
        .post(url)
        .set("Content-Type", "application/json")
        .set("Accept", "application/json")
        .send_json(payload)
        .map_err(Box::new)?;
    ensure_2xx(resp)
}

fn get_mc_profile(
    agent: &ureq::Agent,
    bearer_token: &str,
) -> Result<ureq::Response, Box<ureq::Error>> {
    let resp = agent
        .get(MC_PROFILE_ENDPOINT)
        .set("Authorization", &format!("Bearer {bearer_token}"))
        .set("Accept", "application/json")
        .call()
        .map_err(Box::new)?;
    ensure_2xx(resp)
}

fn extract_xbl_uhs(resp: &XblAuthResp) -> Option<String> {
    resp.display_claims
        .xui
        .first()
        .map(|x| x.uhs.trim())
        .filter(|s| is_valid_token_str(s) && !s.contains(';'))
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
                let err_code = read_json_bounded::<OAuthTokenError>(err_resp)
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

    let mut challenge = read_json_bounded::<DeviceCodeChallenge>(resp)
        .ok_or_else(|| "Réponse Device Code Microsoft invalide.".to_owned())?;
    let device_code = challenge.device_code.trim().to_owned();
    let user_code = challenge.user_code.trim().to_owned();
    if !is_valid_token_str(&device_code)
        || user_code.is_empty()
        || user_code.len() > 64
        || user_code.bytes().any(|b| b < 0x20 || b == 0x7F)
        || challenge.expires_in == 0
    {
        return Err("Réponse Device Code Microsoft incomplète.".to_owned());
    }
    challenge.device_code = device_code;
    challenge.user_code = user_code;
    let trimmed_uri = challenge.verification_uri.trim();
    challenge.verification_uri = if is_trusted_ms_verification_uri(trimmed_uri) {
        trimmed_uri.to_owned()
    } else {
        DEFAULT_MS_VERIFICATION_URI.to_owned()
    };
    Ok(challenge)
}

pub fn poll_device_code_until_complete(
    challenge: &DeviceCodeChallenge,
    cancel_flag: &Arc<AtomicBool>,
) -> Result<MicrosoftAccount, String> {
    let device_code = challenge.device_code.trim();
    if !is_valid_token_str(device_code) {
        return Err("Code d'appareil Microsoft invalide.".to_owned());
    }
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
                ("device_code", device_code),
            ],
        ) {
            Ok(ok_resp) => {
                let tok = read_json_bounded::<OAuthTokenSuccess>(ok_resp)
                    .ok_or_else(|| "Jeton OAuth2 Microsoft illisible.".to_owned())?;
                let access = tok.access_token.trim();
                if !is_valid_token_str(access) {
                    return Err("Jeton OAuth2 Microsoft vide.".to_owned());
                }
                let refresh = tok.refresh_token.trim();
                let safe_refresh = if is_valid_token_str(refresh) {
                    refresh.to_owned()
                } else {
                    String::new()
                };
                return complete_xbox_and_mc_chain(&agent, access, safe_refresh);
            }
            Err(err) => match *err {
                ureq::Error::Status(code, err_resp) => {
                    if code == 429 || (500..=599).contains(&code) {
                        consecutive_transient_errors += 1;
                        if consecutive_transient_errors >= 10 {
                            return Err(format!("Service Microsoft OAuth2 indisponible (HTTP {code})."));
                        }
                        poll_secs = poll_secs.saturating_add(5).min(20);
                        continue;
                    }
                    let parsed = read_json_bounded::<OAuthTokenError>(err_resp).unwrap_or_default();
                    match parsed.error.as_str() {
                        "authorization_pending" => consecutive_transient_errors = 0,
                        "slow_down" => {
                            consecutive_transient_errors = 0;
                            poll_secs = poll_secs.saturating_add(5).min(20);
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
    let existing_refresh = existing.refresh_token.trim();
    if !is_valid_token_str(existing_refresh) {
        return Err("Aucun jeton de rafraîchissement enregistré, reconnectez-vous.".to_owned());
    }
    let client_id = require_ms_client_id()?;
    let agent = http_agent()?;

    let resp = match post_form(
        &agent,
        MS_TOKEN_ENDPOINT,
        &[
            ("client_id", client_id.as_str()),
            ("refresh_token", existing_refresh),
            ("grant_type", "refresh_token"),
            ("scope", MS_SCOPE),
        ],
    ) {
        Ok(r) => r,
        Err(err) => match *err {
            ureq::Error::Status(400 | 401, err_resp) => {
                let parsed = read_json_bounded::<OAuthTokenError>(err_resp).unwrap_or_default();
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

    let tok = read_json_bounded::<OAuthTokenSuccess>(resp)
        .ok_or_else(|| "Réponse de rafraîchissement Microsoft invalide.".to_owned())?;
    let access = tok.access_token.trim();
    if !is_valid_token_str(access) {
        return Err("Réponse de rafraîchissement Microsoft vide.".to_owned());
    }

    let returned_refresh = tok.refresh_token.trim();
    let next_refresh = if is_valid_token_str(returned_refresh) {
        returned_refresh.to_owned()
    } else {
        existing_refresh.to_owned()
    };
    complete_xbox_and_mc_chain(&agent, access, next_refresh)
}

fn is_token_fresh_by_clock(obtained_epoch_secs: u64, now_epoch_secs: u64) -> bool {
    obtained_epoch_secs > 0
        && now_epoch_secs > 0
        && obtained_epoch_secs <= now_epoch_secs.saturating_add(300)
        && now_epoch_secs.saturating_sub(obtained_epoch_secs) < 20 * 3600
}

/// Vérifie qu'un jeton `access_token` Minecraft en cache est réellement accepté par Mojang
/// (`GET https://api.minecraftservices.com/minecraft/profile`) avant d'autoriser un repli hors-rafraîchissement.
/// Empêche de lancer Minecraft avec un jeton expiré qui provoquerait la fausse erreur Mojang 1.8.9
/// `"The authentication servers are currently down for maintenance"` (HTTP 401 corps vide sur `sessionserver`).
pub fn is_cached_mc_token_usable(acc: &MicrosoftAccount) -> bool {
    let tok = acc.access_token.trim();
    if tok == "0" || !is_valid_token_str(tok) {
        return false;
    }
    let fresh_by_clock = is_token_fresh_by_clock(acc.obtained_epoch_secs, epoch_secs_now());

    let Ok(agent) = http_agent() else {
        return fresh_by_clock;
    };
    match get_mc_profile(&agent, tok) {
        Ok(resp) if resp.status() == 200 => {
            let Some(profile) = read_json_bounded::<McProfileResp>(resp) else {
                return fresh_by_clock;
            };
            let clean_id = normalize_mc_uuid(&profile.id);
            if !is_hex_of_len(&clean_id, 32) {
                return false;
            }
            let expected_uuid = normalize_mc_uuid(&acc.uuid);
            expected_uuid.is_empty() || clean_id == expected_uuid
        }
        Ok(_) => fresh_by_clock,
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
    let xbl_token = xbl.token.trim();
    if !is_valid_token_str(xbl_token) {
        return Err("Jeton Xbox Live vide.".to_owned());
    }
    let xbl_uhs =
        extract_xbl_uhs(&xbl).ok_or_else(|| "Identifiant Xbox UHS introuvable.".to_owned())?;

    // 2. XSTS Authorize
    let xsts_resp = match post_json(
        agent,
        XSTS_AUTH_ENDPOINT,
        json!({
            "Properties": { "SandboxId": "RETAIL", "UserTokens": [xbl_token] },
            "RelyingParty": "rp://api.minecraftservices.com/",
            "TokenType": "JWT"
        }),
    ) {
        Ok(r) => r,
        Err(err) => match *err {
            ureq::Error::Status(401, err_r) => {
                let xerr = read_json_bounded::<XstsErrorBody>(err_r)
                    .map(|b| b.xerr)
                    .unwrap_or(0);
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

    let xsts: XblAuthResp = read_json_bounded(xsts_resp)
        .ok_or_else(|| "Réponse Xbox XSTS illisible.".to_owned())?;
    let xsts_token = xsts.token.trim();
    if !is_valid_token_str(xsts_token) {
        return Err("Jeton Xbox XSTS vide.".to_owned());
    }
    let uhs = extract_xbl_uhs(&xsts).unwrap_or(xbl_uhs);

    // 3. Minecraft Services Login
    let mc_login_resp = post_json(
        agent,
        MC_LOGIN_ENDPOINT,
        json!({ "identityToken": format!("XBL3.0 x={uhs};{xsts_token}") }),
    )
    .map_err(|e| format_http_failure("Minecraft Services", &e))?;
    let mc_login: McLoginResp = read_json_bounded(mc_login_resp)
        .ok_or_else(|| "Réponse Minecraft Services illisible.".to_owned())?;
    let mc_token = mc_login.access_token.trim();
    if !is_valid_token_str(mc_token) {
        return Err("Jeton Minecraft Services vide.".to_owned());
    }

    // 4. Profil Minecraft Java (Pseudo + UUID)
    let profile_resp = match get_mc_profile(agent, mc_token) {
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

    let profile: McProfileResp = read_json_bounded(profile_resp)
        .ok_or_else(|| "Profil Minecraft illisible.".to_owned())?;
    let clean_name = profile.name.trim();
    let clean_uuid = normalize_mc_uuid(&profile.id);
    if !is_valid_mc_username(clean_name) || !is_hex_of_len(&clean_uuid, 32) {
        return Err("Profil Minecraft retourné invalide (pseudo ou UUID manquant).".to_owned());
    }

    Ok(MicrosoftAccount {
        username: clean_name.to_owned(),
        uuid: clean_uuid,
        access_token: mc_token.to_owned(),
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

    let resp = post_json(agent, XBL_AUTH_ENDPOINT, payload).map_err(|e| {
        let retryable = matches!(*e, ureq::Error::Status(400 | 401, _));
        (retryable, format_http_failure("Xbox Live", &e))
    })?;
    read_json_bounded::<XblAuthResp>(resp)
        .ok_or_else(|| (false, "Réponse Xbox Live invalide.".to_owned()))
}

fn http_agent() -> Result<ureq::Agent, String> {
    build_no_redirect_agent(10, 20, 10)
}

pub fn open_verification_browser(url: &str) {
    let trimmed = url.trim();
    let safe_url = if is_trusted_ms_verification_uri(trimmed) {
        trimmed
    } else {
        DEFAULT_MS_VERIFICATION_URI
    };
    // Ouverture propre via API ShellExecute Windows (`webbrowser`), sans troncature de caractères `&`
    let opened = webbrowser::open(safe_url).is_ok();
    #[cfg(windows)]
    if !opened {
        let explorer = crate::platform::windows_system_exe("explorer.exe");
        let _ = Command::new(&explorer).arg(safe_url).spawn();
    }
    #[cfg(not(windows))]
    let _ = opened;
}

pub fn copy_to_windows_clipboard(text: &str) {
    let copied = crate::platform::set_clipboard_unicode(text);
    #[cfg(windows)]
    if !copied {
        use std::os::windows::process::CommandExt;
        let clip = crate::platform::windows_system_exe(r"System32\clip.exe");
        let mut cmd = Command::new(&clip);
        cmd.stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .creation_flags(crate::platform::CREATE_NO_WINDOW);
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
    let cap = pairs.iter().fold(0usize, |acc, (k, v)| {
        acc.saturating_add(k.len())
            .saturating_add(v.len())
            .saturating_add(4)
    });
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

// ============================================================================
// Tête de skin Minecraft officielle (Mojang Session Server + textures.minecraft.net)
// Décodeur/encodeur PNG & zlib/DEFLATE pur Rust (zéro dépendance externe) + cache disque 24h.
// ============================================================================

const MOJANG_SESSION_PROFILE_BASE: &str =
    "https://sessionserver.mojang.com/session/minecraft/profile/";
const MAX_SESSION_PROFILE_BYTES: u64 = 64 * 1024;
pub const MAX_SKIN_PNG_BYTES: u64 = 256 * 1024;
const MAX_CACHED_HEAD_PNG_BYTES: u64 = 64 * 1024;
const MAX_PNG_DATA_URL_LEN: usize = 96 * 1024;
const MAX_DECODED_SKIN_DIM: u32 = 512;
pub const SKIN_HEAD_CACHE_TTL_SECS: u64 = 24 * 3600;
pub const SKIN_HEAD_OUTPUT_PX: u32 = 64;
const PNG_SIGNATURE: [u8; 8] = [137, 80, 78, 71, 13, 10, 26, 10];
const PNG_DATA_URL_PREFIX: &str = "data:image/png;base64,";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CachedSkinHead {
    pub data_url: String,
    pub is_fresh: bool,
}

#[derive(Deserialize)]
struct MojangSessionProfile {
    #[serde(default)]
    properties: Vec<MojangSessionProperty>,
}

#[derive(Deserialize)]
struct MojangSessionProperty {
    name: String,
    value: String,
}

#[derive(Deserialize)]
struct MojangTexturesPayload {
    #[serde(default)]
    textures: MojangTexturesMap,
}

#[derive(Deserialize, Default)]
struct MojangTexturesMap {
    #[serde(rename = "SKIN")]
    skin: Option<MojangSkinTexture>,
}

#[derive(Deserialize)]
struct MojangSkinTexture {
    url: String,
}

const fn make_crc32_table() -> [u32; 256] {
    let mut table = [0u32; 256];
    let mut i = 0usize;
    while i < 256 {
        let mut c = i as u32;
        let mut k = 0usize;
        while k < 8 {
            if (c & 1) != 0 {
                c = 0xEDB8_8320 ^ (c >> 1);
            } else {
                c >>= 1;
            }
            k += 1;
        }
        table[i] = c;
        i += 1;
    }
    table
}

const CRC32_TABLE: [u32; 256] = make_crc32_table();

fn crc32(slices: &[&[u8]]) -> u32 {
    let mut crc = 0xFFFF_FFFFu32;
    for slice in slices {
        for &b in *slice {
            let idx = ((crc ^ u32::from(b)) & 0xFF) as usize;
            crc = CRC32_TABLE[idx] ^ (crc >> 8);
        }
    }
    !crc
}

fn adler32(data: &[u8]) -> u32 {
    const MOD_ADLER: u32 = 65_521;
    let mut a: u32 = 1;
    let mut b: u32 = 0;
    for &byte in data {
        a = (a + u32::from(byte)) % MOD_ADLER;
        b = (b + a) % MOD_ADLER;
    }
    (b << 16) | a
}

const BASE64_ALPHABET: &[u8; 64] =
    b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

fn base64_encode(input: &[u8]) -> String {
    let mut out = Vec::with_capacity(input.len().div_ceil(3).saturating_mul(4));
    let (chunks, rem) = input.as_chunks::<3>();
    for &[b0, b1, b2] in chunks {
        let n = (u32::from(b0) << 16) | (u32::from(b1) << 8) | u32::from(b2);
        out.push(BASE64_ALPHABET[((n >> 18) & 0x3F) as usize]);
        out.push(BASE64_ALPHABET[((n >> 12) & 0x3F) as usize]);
        out.push(BASE64_ALPHABET[((n >> 6) & 0x3F) as usize]);
        out.push(BASE64_ALPHABET[(n & 0x3F) as usize]);
    }
    match rem {
        [b0] => {
            let n = u32::from(*b0) << 16;
            out.push(BASE64_ALPHABET[((n >> 18) & 0x3F) as usize]);
            out.push(BASE64_ALPHABET[((n >> 12) & 0x3F) as usize]);
            out.push(b'=');
            out.push(b'=');
        }
        [b0, b1] => {
            let n = (u32::from(*b0) << 16) | (u32::from(*b1) << 8);
            out.push(BASE64_ALPHABET[((n >> 18) & 0x3F) as usize]);
            out.push(BASE64_ALPHABET[((n >> 12) & 0x3F) as usize]);
            out.push(BASE64_ALPHABET[((n >> 6) & 0x3F) as usize]);
            out.push(b'=');
        }
        _ => {}
    }
    String::from_utf8(out).unwrap_or_default()
}

fn base64_val(b: u8) -> Option<u8> {
    match b {
        b'A'..=b'Z' => Some(b - b'A'),
        b'a'..=b'z' => Some(b - b'a' + 26),
        b'0'..=b'9' => Some(b - b'0' + 52),
        b'+' => Some(62),
        b'/' => Some(63),
        _ => None,
    }
}

fn base64_decode(input: &str, max_input_bytes: usize) -> Result<Vec<u8>, String> {
    if input.len() > max_input_bytes {
        return Err("Payload base64 trop volumineux.".to_owned());
    }
    let mut vals = Vec::with_capacity(input.len());
    let mut pad_count = 0usize;
    for b in input.bytes() {
        if matches!(b, b' ' | b'\n' | b'\r' | b'\t') {
            continue;
        }
        if b == b'=' {
            pad_count += 1;
            if pad_count > 2 {
                return Err("Padding base64 invalide.".to_owned());
            }
            continue;
        }
        if pad_count > 0 {
            return Err("Caractère base64 après padding.".to_owned());
        }
        let v = base64_val(b).ok_or_else(|| "Caractère base64 invalide.".to_owned())?;
        vals.push(v);
    }
    if pad_count > 0 && !(vals.len() + pad_count).is_multiple_of(4) {
        return Err("Longueur base64 paddée invalide.".to_owned());
    }
    if vals.len() % 4 == 1 {
        return Err("Longueur base64 invalide.".to_owned());
    }
    let mut out = Vec::with_capacity((vals.len() * 3) / 4);
    let (chunks, rem) = vals.as_chunks::<4>();
    for &[c0, c1, c2, c3] in chunks {
        let n = (u32::from(c0) << 18)
            | (u32::from(c1) << 12)
            | (u32::from(c2) << 6)
            | u32::from(c3);
        out.push(((n >> 16) & 0xFF) as u8);
        out.push(((n >> 8) & 0xFF) as u8);
        out.push((n & 0xFF) as u8);
    }
    match rem {
        [c0, c1] => {
            let n = (u32::from(*c0) << 18) | (u32::from(*c1) << 12);
            out.push(((n >> 16) & 0xFF) as u8);
        }
        [c0, c1, c2] => {
            let n = (u32::from(*c0) << 18) | (u32::from(*c1) << 12) | (u32::from(*c2) << 6);
            out.push(((n >> 16) & 0xFF) as u8);
            out.push(((n >> 8) & 0xFF) as u8);
        }
        _ => {}
    }
    Ok(out)
}

/// Valide strictement qu'une chaîne est une Data URL PNG base64 pure (`data:image/png;base64,...`)
/// sans aucun caractère de contrôle, guillemet ou séquence injectable en JS/HTML.
pub fn is_valid_png_data_url(s: &str) -> bool {
    if s.len() > MAX_PNG_DATA_URL_LEN {
        return false;
    }
    let Some(b64) = s.strip_prefix(PNG_DATA_URL_PREFIX) else {
        return false;
    };
    if b64.is_empty() || b64.len() % 4 == 1 {
        return false;
    }
    let mut pad = 0usize;
    for b in b64.bytes() {
        if b == b'=' {
            pad += 1;
            if pad > 2 {
                return false;
            }
        } else if pad > 0 || base64_val(b).is_none() {
            return false;
        }
    }
    pad == 0 || b64.len().is_multiple_of(4)
}

/// Encode un PNG déjà composé en Data URL `data:image/png;base64,...` bornée et validée.
pub fn encode_png_data_url(png_bytes: &[u8]) -> Result<String, String> {
    if png_bytes.len() < 67
        || (png_bytes.len() as u64) > MAX_CACHED_HEAD_PNG_BYTES
        || !png_bytes.starts_with(&PNG_SIGNATURE)
    {
        return Err("PNG de tête de skin invalide ou hors limites.".to_owned());
    }
    let url = format!("{PNG_DATA_URL_PREFIX}{}", base64_encode(png_bytes));
    if !is_valid_png_data_url(&url) {
        return Err("Data URL PNG générée invalide.".to_owned());
    }
    Ok(url)
}

// -- RFC 1950 (zlib) + RFC 1951 (DEFLATE Inflate) pur Rust --------------------

struct BitReader<'a> {
    data: &'a [u8],
    pos: usize,
    bit_buf: u32,
    bit_cnt: u8,
}

impl<'a> BitReader<'a> {
    fn new(data: &'a [u8]) -> Self {
        Self {
            data,
            pos: 0,
            bit_buf: 0,
            bit_cnt: 0,
        }
    }

    fn read_bits(&mut self, n: u8) -> Result<u32, String> {
        if n == 0 {
            return Ok(0);
        }
        while self.bit_cnt < n {
            let Some(&byte) = self.data.get(self.pos) else {
                return Err("Fin inattendue du flux DEFLATE.".to_owned());
            };
            self.bit_buf |= u32::from(byte) << self.bit_cnt;
            self.pos += 1;
            self.bit_cnt += 8;
        }
        let val = self.bit_buf & ((1u32 << n) - 1);
        self.bit_buf >>= n;
        self.bit_cnt -= n;
        Ok(val)
    }

    fn align_to_byte(&mut self) {
        let discard = self.bit_cnt % 8;
        self.bit_buf >>= discard;
        self.bit_cnt -= discard;
    }

    fn read_aligned_u16(&mut self) -> Result<u16, String> {
        let lo = self.read_bits(8)? as u16;
        let hi = self.read_bits(8)? as u16;
        Ok(lo | (hi << 8))
    }

    fn copy_aligned_bytes(&mut self, len: usize, out: &mut Vec<u8>) -> Result<(), String> {
        let mut remaining = len;
        while remaining > 0 && self.bit_cnt >= 8 {
            out.push((self.bit_buf & 0xFF) as u8);
            self.bit_buf >>= 8;
            self.bit_cnt -= 8;
            remaining -= 1;
        }
        if remaining > 0 {
            let end = self
                .pos
                .checked_add(remaining)
                .filter(|&e| e <= self.data.len())
                .ok_or_else(|| "Bloc DEFLATE non compressé tronqué.".to_owned())?;
            out.extend_from_slice(&self.data[self.pos..end]);
            self.pos = end;
        }
        Ok(())
    }
}

const MAX_HUFF_BITS: usize = 15;

struct HuffmanTable {
    counts: [u16; MAX_HUFF_BITS + 1],
    symbols: Vec<u16>,
}

impl HuffmanTable {
    fn from_lengths(lengths: &[u8], allow_empty: bool) -> Result<Self, String> {
        let mut counts = [0u16; MAX_HUFF_BITS + 1];
        for &len in lengths {
            if usize::from(len) > MAX_HUFF_BITS {
                return Err("Longueur de code Huffman invalide.".to_owned());
            }
            if len > 0 {
                counts[usize::from(len)] = counts[usize::from(len)]
                    .checked_add(1)
                    .ok_or_else(|| "Débordement de table Huffman.".to_owned())?;
            }
        }
        let total: usize = counts[1..].iter().map(|&c| usize::from(c)).sum();
        if total == 0 {
            return if allow_empty {
                Ok(Self {
                    counts,
                    symbols: Vec::new(),
                })
            } else {
                Err("Arbre Huffman vide.".to_owned())
            };
        }
        let mut left: i32 = 1;
        for &cnt in &counts[1..] {
            left = (left << 1) - i32::from(cnt);
            if left < 0 {
                return Err("Arbre Huffman sur-souscrit.".to_owned());
            }
        }
        let mut offsets = [0usize; MAX_HUFF_BITS + 1];
        for len in 1..MAX_HUFF_BITS {
            offsets[len + 1] = offsets[len] + usize::from(counts[len]);
        }
        let mut symbols = vec![0u16; total];
        for (sym, &len) in lengths.iter().enumerate() {
            if len > 0 {
                let idx = offsets[usize::from(len)];
                symbols[idx] = sym as u16;
                offsets[usize::from(len)] += 1;
            }
        }
        Ok(Self { counts, symbols })
    }

    fn decode(&self, br: &mut BitReader<'_>) -> Result<u16, String> {
        if self.symbols.is_empty() {
            return Err("Décodage sur arbre Huffman vide.".to_owned());
        }
        let mut code: i32 = 0;
        let mut first: i32 = 0;
        let mut index: usize = 0;
        for &cnt in &self.counts[1..] {
            code |= br.read_bits(1)? as i32;
            let count = i32::from(cnt);
            if code - count < first {
                let pos = index + (code - first) as usize;
                return self
                    .symbols
                    .get(pos)
                    .copied()
                    .ok_or_else(|| "Symbole Huffman hors bornes.".to_owned());
            }
            index += count as usize;
            first = (first + count) << 1;
            code <<= 1;
        }
        Err("Code Huffman invalide.".to_owned())
    }
}

fn build_fixed_huffman_tables() -> Result<(HuffmanTable, HuffmanTable), String> {
    let mut litlen = [0u8; 288];
    litlen[..144].fill(8);
    litlen[144..256].fill(9);
    litlen[256..280].fill(7);
    litlen[280..288].fill(8);
    let dist = [5u8; 32];
    Ok((
        HuffmanTable::from_lengths(&litlen, false)?,
        HuffmanTable::from_lengths(&dist, false)?,
    ))
}

fn decode_dynamic_huffman_tables(
    br: &mut BitReader<'_>,
) -> Result<(HuffmanTable, HuffmanTable), String> {
    const CL_ORDER: [usize; 19] = [
        16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15,
    ];
    let hlit = br.read_bits(5)? as usize + 257;
    let hdist = br.read_bits(5)? as usize + 1;
    let hclen = br.read_bits(4)? as usize + 4;
    if hlit > 286 || hdist > 32 {
        return Err("En-tête Huffman dynamique invalide.".to_owned());
    }
    let mut cl_lens = [0u8; 19];
    for &slot in CL_ORDER.iter().take(hclen) {
        cl_lens[slot] = br.read_bits(3)? as u8;
    }
    let cl_table = HuffmanTable::from_lengths(&cl_lens, false)?;
    let total = hlit + hdist;
    let mut lengths = Vec::with_capacity(total);
    while lengths.len() < total {
        let sym = cl_table.decode(br)?;
        match sym {
            0..=15 => lengths.push(sym as u8),
            16 => {
                let Some(&prev) = lengths.last() else {
                    return Err("Répétition Huffman 16 sans valeur précédente.".to_owned());
                };
                let repeat = br.read_bits(2)? as usize + 3;
                if lengths.len() + repeat > total {
                    return Err("Débordement des longueurs Huffman (16).".to_owned());
                }
                lengths.resize(lengths.len() + repeat, prev);
            }
            17 => {
                let repeat = br.read_bits(3)? as usize + 3;
                if lengths.len() + repeat > total {
                    return Err("Débordement des longueurs Huffman (17).".to_owned());
                }
                lengths.resize(lengths.len() + repeat, 0);
            }
            18 => {
                let repeat = br.read_bits(7)? as usize + 11;
                if lengths.len() + repeat > total {
                    return Err("Débordement des longueurs Huffman (18).".to_owned());
                }
                lengths.resize(lengths.len() + repeat, 0);
            }
            _ => return Err("Symbole de longueur Huffman invalide.".to_owned()),
        }
    }
    let (lit_lens, dist_lens) = lengths.split_at(hlit);
    if lit_lens.get(256).copied().unwrap_or(0) == 0 {
        return Err("Symbole fin de bloc (256) absent de l'arbre Huffman.".to_owned());
    }
    Ok((
        HuffmanTable::from_lengths(lit_lens, false)?,
        HuffmanTable::from_lengths(dist_lens, true)?,
    ))
}

fn inflate_raw(src: &[u8], max_output: usize) -> Result<Vec<u8>, String> {
    const LEN_BASE: [usize; 29] = [
        3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115,
        131, 163, 195, 227, 258,
    ];
    const LEN_EXTRA: [u8; 29] = [
        0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0,
    ];
    const DIST_BASE: [usize; 30] = [
        1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537,
        2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577,
    ];
    const DIST_EXTRA: [u8; 30] = [
        0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12,
        13, 13,
    ];

    let mut br = BitReader::new(src);
    let mut out = Vec::with_capacity(max_output.min(32 * 1024));
    loop {
        let bfinal = br.read_bits(1)?;
        let btype = br.read_bits(2)?;
        match btype {
            0 => {
                br.align_to_byte();
                let len = br.read_aligned_u16()?;
                let nlen = br.read_aligned_u16()?;
                if len != !nlen {
                    return Err("Bloc DEFLATE stocké corrompu (LEN != !NLEN).".to_owned());
                }
                let len_usize = usize::from(len);
                if out.len().saturating_add(len_usize) > max_output {
                    return Err("Flux DEFLATE dépasse la taille maximale autorisée.".to_owned());
                }
                br.copy_aligned_bytes(len_usize, &mut out)?;
            }
            1 | 2 => {
                let (lit_table, dist_table) = if btype == 1 {
                    build_fixed_huffman_tables()?
                } else {
                    decode_dynamic_huffman_tables(&mut br)?
                };
                loop {
                    let sym = lit_table.decode(&mut br)?;
                    match sym {
                        0..=255 => {
                            if out.len() >= max_output {
                                return Err(
                                    "Flux DEFLATE dépasse la taille maximale autorisée.".to_owned(),
                                );
                            }
                            out.push(sym as u8);
                        }
                        256 => break,
                        257..=285 => {
                            let idx = usize::from(sym - 257);
                            let length =
                                LEN_BASE[idx] + br.read_bits(LEN_EXTRA[idx])? as usize;
                            let dsym = usize::from(dist_table.decode(&mut br)?);
                            if dsym >= DIST_BASE.len() {
                                return Err("Symbole de distance DEFLATE invalide.".to_owned());
                            }
                            let distance =
                                DIST_BASE[dsym] + br.read_bits(DIST_EXTRA[dsym])? as usize;
                            if distance == 0 || distance > out.len() {
                                return Err("Distance LZ77 hors fenêtre.".to_owned());
                            }
                            if out.len().saturating_add(length) > max_output {
                                return Err(
                                    "Flux DEFLATE dépasse la taille maximale autorisée.".to_owned(),
                                );
                            }
                            for _ in 0..length {
                                let b = out[out.len() - distance];
                                out.push(b);
                            }
                        }
                        _ => return Err("Symbole DEFLATE invalide.".to_owned()),
                    }
                }
            }
            _ => return Err("Type de bloc DEFLATE réservé invalide.".to_owned()),
        }
        if bfinal == 1 {
            break;
        }
    }
    Ok(out)
}

fn zlib_decompress(data: &[u8], max_output: usize) -> Result<Vec<u8>, String> {
    if data.len() < 6 {
        return Err("Flux zlib trop court.".to_owned());
    }
    let cmf = data[0];
    let flg = data[1];
    if (cmf & 0x0F) != 8 || (cmf >> 4) > 7 {
        return Err("Méthode de compression zlib non supportée.".to_owned());
    }
    if !((u16::from(cmf) << 8) | u16::from(flg)).is_multiple_of(31) {
        return Err("Somme de contrôle d'en-tête zlib invalide.".to_owned());
    }
    if (flg & 0x20) != 0 {
        return Err("Dictionnaire prédéfini zlib non supporté.".to_owned());
    }
    let n = data.len();
    let expected_adler = u32::from_be_bytes([data[n - 4], data[n - 3], data[n - 2], data[n - 1]]);
    let out = inflate_raw(&data[2..n - 4], max_output)?;
    if adler32(&out) != expected_adler {
        return Err("Somme de contrôle Adler-32 zlib invalide.".to_owned());
    }
    Ok(out)
}

// -- Décodeur/Encodeur PNG pur Rust -------------------------------------------

struct DecodedPng {
    width: u32,
    height: u32,
    rgba: Vec<u8>,
    has_alpha_source: bool,
}

impl DecodedPng {
    #[inline]
    fn pixel(&self, x: u32, y: u32) -> [u8; 4] {
        let off = ((y as usize) * (self.width as usize) + (x as usize)) * 4;
        [
            self.rgba[off],
            self.rgba[off + 1],
            self.rgba[off + 2],
            self.rgba[off + 3],
        ]
    }
}

fn paeth_predictor(a: u8, b: u8, c: u8) -> u8 {
    let (ai, bi, ci) = (i32::from(a), i32::from(b), i32::from(c));
    let p = ai + bi - ci;
    let pa = (p - ai).abs();
    let pb = (p - bi).abs();
    let pc = (p - ci).abs();
    if pa <= pb && pa <= pc {
        a
    } else if pb <= pc {
        b
    } else {
        c
    }
}

fn unfilter_scanline(
    filter: u8,
    raw: &[u8],
    prev: &[u8],
    cur: &mut [u8],
    bpp: usize,
) -> Result<(), String> {
    match filter {
        0 => cur.copy_from_slice(raw),
        1 => {
            for i in 0..raw.len() {
                let a = if i >= bpp { cur[i - bpp] } else { 0 };
                cur[i] = raw[i].wrapping_add(a);
            }
        }
        2 => {
            for i in 0..raw.len() {
                cur[i] = raw[i].wrapping_add(prev[i]);
            }
        }
        3 => {
            for i in 0..raw.len() {
                let a = if i >= bpp { cur[i - bpp] } else { 0 };
                let avg = ((u16::from(a) + u16::from(prev[i])) >> 1) as u8;
                cur[i] = raw[i].wrapping_add(avg);
            }
        }
        4 => {
            for i in 0..raw.len() {
                let a = if i >= bpp { cur[i - bpp] } else { 0 };
                let c = if i >= bpp { prev[i - bpp] } else { 0 };
                cur[i] = raw[i].wrapping_add(paeth_predictor(a, prev[i], c));
            }
        }
        _ => return Err("Filtre de scanline PNG inconnu.".to_owned()),
    }
    Ok(())
}

fn extract_subbyte_sample(row: &[u8], px: usize, bit_depth: u8) -> u8 {
    let shift_base = usize::from(bit_depth);
    let bit_pos = px * shift_base;
    let byte = row[bit_pos / 8];
    let shift = 8 - shift_base - (bit_pos % 8);
    let mask = ((1u16 << bit_depth) - 1) as u8;
    (byte >> shift) & mask
}

struct PngPixelFormat<'a> {
    color_type: u8,
    bit_depth: u8,
    palette: &'a [[u8; 3]],
    trns: &'a [u8],
}

impl PngPixelFormat<'_> {
    fn decode_pixel(&self, row: &[u8], px: usize) -> Result<[u8; 4], String> {
        match (self.color_type, self.bit_depth) {
            (6, 8) => {
                let o = px * 4;
                Ok([row[o], row[o + 1], row[o + 2], row[o + 3]])
            }
            (6, 16) => {
                let o = px * 8;
                Ok([row[o], row[o + 2], row[o + 4], row[o + 6]])
            }
            (2, 8) => {
                let o = px * 3;
                let (r, g, b) = (row[o], row[o + 1], row[o + 2]);
                let transparent = self.trns.len() >= 6
                    && u16::from_be_bytes([self.trns[0], self.trns[1]]) == u16::from(r)
                    && u16::from_be_bytes([self.trns[2], self.trns[3]]) == u16::from(g)
                    && u16::from_be_bytes([self.trns[4], self.trns[5]]) == u16::from(b);
                Ok([r, g, b, if transparent { 0 } else { 255 }])
            }
            (2, 16) => {
                let o = px * 6;
                let r16 = u16::from_be_bytes([row[o], row[o + 1]]);
                let g16 = u16::from_be_bytes([row[o + 2], row[o + 3]]);
                let b16 = u16::from_be_bytes([row[o + 4], row[o + 5]]);
                let transparent = self.trns.len() >= 6
                    && u16::from_be_bytes([self.trns[0], self.trns[1]]) == r16
                    && u16::from_be_bytes([self.trns[2], self.trns[3]]) == g16
                    && u16::from_be_bytes([self.trns[4], self.trns[5]]) == b16;
                Ok([row[o], row[o + 2], row[o + 4], if transparent { 0 } else { 255 }])
            }
            (3, 1 | 2 | 4 | 8) => {
                let idx = usize::from(if self.bit_depth == 8 {
                    row[px]
                } else {
                    extract_subbyte_sample(row, px, self.bit_depth)
                });
                let Some(&[r, g, b]) = self.palette.get(idx) else {
                    return Err("Indice palette PNG hors bornes.".to_owned());
                };
                let a = self.trns.get(idx).copied().unwrap_or(255);
                Ok([r, g, b, a])
            }
            (0, 1 | 2 | 4 | 8 | 16) => {
                let (sample16, v) = match self.bit_depth {
                    16 => {
                        let o = px * 2;
                        (u16::from_be_bytes([row[o], row[o + 1]]), row[o])
                    }
                    8 => (u16::from(row[px]), row[px]),
                    d => {
                        let s = extract_subbyte_sample(row, px, d);
                        let scaled = match d {
                            1 => s * 255,
                            2 => s * 85,
                            4 => s * 17,
                            _ => s,
                        };
                        (u16::from(s), scaled)
                    }
                };
                let transparent = self.trns.len() >= 2
                    && u16::from_be_bytes([self.trns[0], self.trns[1]]) == sample16;
                Ok([v, v, v, if transparent { 0 } else { 255 }])
            }
            (4, 8) => {
                let o = px * 2;
                let g = row[o];
                Ok([g, g, g, row[o + 1]])
            }
            (4, 16) => {
                let o = px * 4;
                let g = row[o];
                Ok([g, g, g, row[o + 2]])
            }
            _ => Err("Format couleur/profondeur PNG non supporté.".to_owned()),
        }
    }
}

fn decode_png_rgba(png: &[u8]) -> Result<DecodedPng, String> {
    if png.len() < 33 || !png.starts_with(&PNG_SIGNATURE) {
        return Err("Signature PNG invalide.".to_owned());
    }

    let mut pos = PNG_SIGNATURE.len();
    let mut ihdr_seen = false;
    let mut width = 0u32;
    let mut height = 0u32;
    let mut bit_depth = 0u8;
    let mut color_type = 0u8;
    let mut interlace = 0u8;
    let mut palette: Vec<[u8; 3]> = Vec::new();
    let mut trns: Vec<u8> = Vec::new();
    let mut idat: Vec<u8> = Vec::new();
    let mut iend_seen = false;

    while pos + 12 <= png.len() {
        let chunk_len = u32::from_be_bytes([png[pos], png[pos + 1], png[pos + 2], png[pos + 3]])
            as usize;
        let ctype = &png[pos + 4..pos + 8];
        let data_start = pos + 8;
        let Some(data_end) = data_start.checked_add(chunk_len) else {
            return Err("Longueur de chunk PNG invalide.".to_owned());
        };
        let Some(crc_end) = data_end.checked_add(4) else {
            return Err("Chunk PNG tronqué.".to_owned());
        };
        if crc_end > png.len() {
            return Err("Chunk PNG hors limites.".to_owned());
        }
        let cdata = &png[data_start..data_end];
        let expected_crc = u32::from_be_bytes([
            png[data_end],
            png[data_end + 1],
            png[data_end + 2],
            png[data_end + 3],
        ]);
        if crc32(&[ctype, cdata]) != expected_crc {
            return Err("CRC32 de chunk PNG invalide.".to_owned());
        }
        pos = crc_end;

        if !ihdr_seen {
            if ctype != b"IHDR" || chunk_len != 13 {
                return Err("Chunk IHDR manquant ou invalide.".to_owned());
            }
            width = u32::from_be_bytes([cdata[0], cdata[1], cdata[2], cdata[3]]);
            height = u32::from_be_bytes([cdata[4], cdata[5], cdata[6], cdata[7]]);
            bit_depth = cdata[8];
            color_type = cdata[9];
            let compression = cdata[10];
            let filter_method = cdata[11];
            interlace = cdata[12];
            if width == 0
                || height == 0
                || width > MAX_DECODED_SKIN_DIM
                || height > MAX_DECODED_SKIN_DIM
                || compression != 0
                || filter_method != 0
                || interlace > 1
            {
                return Err("En-tête IHDR PNG hors limites ou non supporté.".to_owned());
            }
            ihdr_seen = true;
            continue;
        }

        match ctype {
            b"PLTE" => {
                if !chunk_len.is_multiple_of(3) || chunk_len == 0 || chunk_len > 768 {
                    return Err("Palette PLTE PNG invalide.".to_owned());
                }
                palette.clear();
                for &[r, g, b] in cdata.as_chunks::<3>().0 {
                    palette.push([r, g, b]);
                }
            }
            b"tRNS" => {
                if chunk_len > 256 {
                    return Err("Chunk tRNS PNG trop volumineux.".to_owned());
                }
                trns.clear();
                trns.extend_from_slice(cdata);
            }
            b"IDAT" => {
                if idat.len().saturating_add(chunk_len) > MAX_SKIN_PNG_BYTES as usize {
                    return Err("Données IDAT PNG trop volumineuses.".to_owned());
                }
                idat.extend_from_slice(cdata);
            }
            b"IEND" => {
                iend_seen = true;
                break;
            }
            _ => {}
        }
    }

    if !ihdr_seen || !iend_seen || idat.is_empty() {
        return Err("Fichier PNG incomplet.".to_owned());
    }

    let channels: usize = match (color_type, bit_depth) {
        (0, 1 | 2 | 4 | 8 | 16) => 1,
        (2, 8 | 16) => 3,
        (3, 1 | 2 | 4 | 8) => {
            if palette.is_empty() {
                return Err("PNG indexé sans palette PLTE.".to_owned());
            }
            1
        }
        (4, 8 | 16) => 2,
        (6, 8 | 16) => 4,
        _ => return Err("Combinaison couleur/profondeur PNG invalide.".to_owned()),
    };

    let bits_per_pixel = channels * usize::from(bit_depth);
    let bpp = (bits_per_pixel / 8).max(1);
    let passes: &[(usize, usize, usize, usize)] = if interlace == 0 {
        &[(0, 0, 1, 1)]
    } else {
        &[
            (0, 0, 8, 8),
            (4, 0, 8, 8),
            (0, 4, 4, 8),
            (2, 0, 4, 4),
            (0, 2, 2, 4),
            (1, 0, 2, 2),
            (0, 1, 1, 2),
        ]
    };

    let (w_usize, h_usize) = (width as usize, height as usize);
    let mut expected_inflated = 0usize;
    for &(xs, ys, xstep, ystep) in passes {
        let pw = if w_usize > xs {
            (w_usize - xs).div_ceil(xstep)
        } else {
            0
        };
        let ph = if h_usize > ys {
            (h_usize - ys).div_ceil(ystep)
        } else {
            0
        };
        if pw > 0 && ph > 0 {
            let row_bytes = (pw * bits_per_pixel).div_ceil(8);
            expected_inflated = expected_inflated
                .checked_add(ph * (1 + row_bytes))
                .ok_or_else(|| "Débordement de taille PNG.".to_owned())?;
        }
    }

    let inflated = zlib_decompress(&idat, expected_inflated)?;
    if inflated.len() != expected_inflated {
        return Err("Taille des données PNG décompressées incohérente.".to_owned());
    }

    let fmt = PngPixelFormat {
        color_type,
        bit_depth,
        palette: &palette,
        trns: &trns,
    };
    let mut rgba = vec![0u8; w_usize * h_usize * 4];
    let mut cursor = 0usize;
    for &(xs, ys, xstep, ystep) in passes {
        let pw = if w_usize > xs {
            (w_usize - xs).div_ceil(xstep)
        } else {
            0
        };
        let ph = if h_usize > ys {
            (h_usize - ys).div_ceil(ystep)
        } else {
            0
        };
        if pw == 0 || ph == 0 {
            continue;
        }
        let row_bytes = (pw * bits_per_pixel).div_ceil(8);
        let mut prev_row = vec![0u8; row_bytes];
        let mut cur_row = vec![0u8; row_bytes];
        for py in 0..ph {
            let filter = inflated[cursor];
            cursor += 1;
            let raw_row = &inflated[cursor..cursor + row_bytes];
            cursor += row_bytes;
            unfilter_scanline(filter, raw_row, &prev_row, &mut cur_row, bpp)?;
            let dst_y = ys + py * ystep;
            for px in 0..pw {
                let dst_x = xs + px * xstep;
                let pix = fmt.decode_pixel(&cur_row, px)?;
                let off = (dst_y * w_usize + dst_x) * 4;
                rgba[off..off + 4].copy_from_slice(&pix);
            }
            prev_row.copy_from_slice(&cur_row);
        }
    }

    let has_alpha_source = matches!(color_type, 4 | 6) || !trns.is_empty();
    Ok(DecodedPng {
        width,
        height,
        rgba,
        has_alpha_source,
    })
}

fn push_png_chunk(out: &mut Vec<u8>, ctype: &[u8; 4], data: &[u8]) {
    out.extend_from_slice(&(data.len() as u32).to_be_bytes());
    out.extend_from_slice(ctype);
    out.extend_from_slice(data);
    out.extend_from_slice(&crc32(&[ctype, data]).to_be_bytes());
}

fn encode_rgba_png(width: u32, height: u32, rgba: &[u8]) -> Result<Vec<u8>, String> {
    let expected = (width as usize)
        .checked_mul(height as usize)
        .and_then(|n| n.checked_mul(4))
        .ok_or_else(|| "Dimensions PNG invalides.".to_owned())?;
    if width == 0 || height == 0 || rgba.len() != expected {
        return Err("Tampon RGBA incompatible avec les dimensions PNG.".to_owned());
    }

    let row_bytes = (width as usize) * 4;
    let raw_len = (height as usize) * (1 + row_bytes);
    let mut raw_scanlines = Vec::with_capacity(raw_len);
    for row in rgba.chunks_exact(row_bytes) {
        raw_scanlines.push(0u8); // Filter: None
        raw_scanlines.extend_from_slice(row);
    }

    // Flux zlib valide composé de blocs DEFLATE stockés non compressés (<= 65535 octets/bloc) + Adler-32
    let mut zlib = Vec::with_capacity(raw_scanlines.len() + 16);
    zlib.push(0x78);
    zlib.push(0x01);
    let chunk_count = raw_scanlines.len().div_ceil(65_535).max(1);
    for (idx, chunk) in raw_scanlines.chunks(65_535).enumerate() {
        let is_last = idx + 1 == chunk_count;
        zlib.push(u8::from(is_last));
        let len = chunk.len() as u16;
        zlib.extend_from_slice(&len.to_le_bytes());
        zlib.extend_from_slice(&(!len).to_le_bytes());
        zlib.extend_from_slice(chunk);
    }
    zlib.extend_from_slice(&adler32(&raw_scanlines).to_be_bytes());

    let mut png = Vec::with_capacity(zlib.len() + 64);
    png.extend_from_slice(&PNG_SIGNATURE);

    let mut ihdr = [0u8; 13];
    ihdr[0..4].copy_from_slice(&width.to_be_bytes());
    ihdr[4..8].copy_from_slice(&height.to_be_bytes());
    ihdr[8] = 8; // bit depth 8
    ihdr[9] = 6; // RGBA
    push_png_chunk(&mut png, b"IHDR", &ihdr);
    push_png_chunk(&mut png, b"IDAT", &zlib);
    push_png_chunk(&mut png, b"IEND", &[]);
    Ok(png)
}

#[inline]
fn blend_over_opaque(base: [u8; 4], overlay: [u8; 4]) -> [u8; 4] {
    let sa = overlay[3];
    if sa == 0 {
        return [base[0], base[1], base[2], 255];
    }
    if sa == 255 {
        return [overlay[0], overlay[1], overlay[2], 255];
    }
    let a = u16::from(sa);
    let inv = 255 - a;
    let r = ((u16::from(overlay[0]) * a + u16::from(base[0]) * inv + 127) / 255) as u8;
    let g = ((u16::from(overlay[1]) * a + u16::from(base[1]) * inv + 127) / 255) as u8;
    let b = ((u16::from(overlay[2]) * a + u16::from(base[2]) * inv + 127) / 255) as u8;
    [r, g, b, 255]
}

/// Extrait le visage `8×8` (`x=8..16, y=8..16`) + alpha-blend la couche chapeau (`x=40..48, y=8..16`)
/// d'un PNG de skin Minecraft (`64×64` ou `64×32`), puis génère un PNG `64×64` net (nearest-neighbor 8×).
pub fn compose_skin_head_png(skin_png_bytes: &[u8]) -> Result<Vec<u8>, String> {
    let decoded = decode_png_rgba(skin_png_bytes)?;
    if decoded.width < 64 || decoded.height < 32 {
        return Err("Dimensions du skin Minecraft insuffisantes (< 64x32).".to_owned());
    }

    let apply_hat = if !decoded.has_alpha_source {
        false
    } else if decoded.height >= 64 {
        true
    } else {
        // Skin legacy 64×32 : applique la couche chapeau uniquement si la zone (32..64, 0..16)
        // contient réellement de la transparence (comportement exact d'ImageBufferDownload 1.8.9).
        let mut has_transparency = false;
        'scan: for y in 0..16u32 {
            for x in 32..64u32 {
                if decoded.pixel(x, y)[3] < 255 {
                    has_transparency = true;
                    break 'scan;
                }
            }
        }
        has_transparency
    };

    let mut head_8x8 = [[0u8; 4]; 64];
    for fy in 0..8u32 {
        for fx in 0..8u32 {
            let base = decoded.pixel(8 + fx, 8 + fy);
            let composed = if apply_hat {
                blend_over_opaque(base, decoded.pixel(40 + fx, 8 + fy))
            } else {
                [base[0], base[1], base[2], 255]
            };
            head_8x8[(fy * 8 + fx) as usize] = composed;
        }
    }

    let out_px = SKIN_HEAD_OUTPUT_PX as usize;
    let scale = out_px / 8;
    let mut out_rgba = vec![0u8; out_px * out_px * 4];
    for sy in 0..8usize {
        for sx in 0..8usize {
            let pix = head_8x8[sy * 8 + sx];
            for dy in 0..scale {
                let y = sy * scale + dy;
                for dx in 0..scale {
                    let x = sx * scale + dx;
                    let off = (y * out_px + x) * 4;
                    out_rgba[off..off + 4].copy_from_slice(&pix);
                }
            }
        }
    }
    encode_rgba_png(SKIN_HEAD_OUTPUT_PX, SKIN_HEAD_OUTPUT_PX, &out_rgba)
}

/// Parse la réponse JSON de `sessionserver.mojang.com/session/minecraft/profile/<uuid>`
/// et retourne l'URL HTTPS validée sur `https://textures.minecraft.net/texture/...`.
pub fn extract_skin_url_from_session_profile(profile_json: &[u8]) -> Result<String, String> {
    let profile: MojangSessionProfile = serde_json::from_slice(profile_json)
        .map_err(|_| "Réponse profil Mojang illisible.".to_owned())?;
    let tex_prop = profile
        .properties
        .iter()
        .find(|p| p.name == "textures")
        .ok_or_else(|| "Propriété textures absente du profil Mojang.".to_owned())?;
    let decoded_bytes = base64_decode(&tex_prop.value, MAX_SESSION_PROFILE_BYTES as usize)?;
    let tex_payload: MojangTexturesPayload = serde_json::from_slice(&decoded_bytes)
        .map_err(|_| "Payload base64 textures Mojang illisible.".to_owned())?;
    let raw_url = tex_payload
        .textures
        .skin
        .map(|s| s.url)
        .ok_or_else(|| "Aucune texture SKIN personnalisée sur ce profil.".to_owned())?;
    normalize_trusted_mojang_texture_url(&raw_url)
        .ok_or_else(|| "URL de skin Mojang refusée (domaine non fiable).".to_owned())
}

/// Calcule le chemin sûr `<game_dir>/cache/skin_heads/<uuid>.png` (refuse tout UUID non-hex 32).
pub fn skin_head_cache_path(game_dir: &Path, uuid: &str) -> Option<PathBuf> {
    let clean = normalize_mc_uuid(uuid);
    if !is_hex_of_len(&clean, 32) {
        return None;
    }
    Some(
        game_dir
            .join("cache")
            .join("skin_heads")
            .join(format!("{clean}.png")),
    )
}

/// Lit instantanément la tête de skin PNG en cache disque (`<game_dir>/cache/skin_heads/<uuid>.png`)
/// et indique si elle est toujours dans son TTL de 24h (`is_fresh`).
pub fn load_cached_skin_head(game_dir: &Path, uuid: &str) -> Option<CachedSkinHead> {
    let path = skin_head_cache_path(game_dir, uuid)?;
    if !is_regular_file(&path) {
        return None;
    }
    let meta = std::fs::symlink_metadata(&path).ok()?;
    let len = meta.len();
    if !(67..=MAX_CACHED_HEAD_PNG_BYTES).contains(&len) {
        return None;
    }
    let file = std::fs::File::open(&path).ok()?;
    let mut bytes = Vec::with_capacity(len as usize);
    file.take(MAX_CACHED_HEAD_PNG_BYTES + 1)
        .read_to_end(&mut bytes)
        .ok()?;
    if (bytes.len() as u64) > MAX_CACHED_HEAD_PNG_BYTES || !bytes.starts_with(&PNG_SIGNATURE) {
        return None;
    }
    let data_url = encode_png_data_url(&bytes).ok()?;
    let is_fresh = meta.modified().ok().is_some_and(|mtime| {
        let now = SystemTime::now();
        match now.duration_since(mtime) {
            Ok(age) => age.as_secs() < SKIN_HEAD_CACHE_TTL_SECS,
            Err(future) => future.duration().as_secs() <= 300,
        }
    });
    Some(CachedSkinHead { data_url, is_fresh })
}

fn ensure_safe_skin_cache_dir(game_dir: &Path) -> Result<PathBuf, String> {
    let cache_dir = game_dir.join("cache");
    let heads_dir = cache_dir.join("skin_heads");
    for dir in [&cache_dir, &heads_dir] {
        if std::fs::symlink_metadata(dir).is_ok_and(|m| m.file_type().is_symlink()) {
            return Err("Dossier cache/skin_heads refusé (lien symbolique).".to_owned());
        }
    }
    std::fs::create_dir_all(&heads_dir)
        .map_err(|e| format!("Création dossier cache skin_heads impossible: {e}"))?;
    Ok(heads_dir)
}

/// Persiste atomiquement un PNG de tête de skin dans `<game_dir>/cache/skin_heads/<uuid>.png`.
pub fn save_cached_skin_head(
    game_dir: &Path,
    uuid: &str,
    png_bytes: &[u8],
) -> Result<PathBuf, String> {
    if png_bytes.len() < 67
        || (png_bytes.len() as u64) > MAX_CACHED_HEAD_PNG_BYTES
        || !png_bytes.starts_with(&PNG_SIGNATURE)
    {
        return Err("PNG de tête de skin refusé avant mise en cache.".to_owned());
    }
    let path = skin_head_cache_path(game_dir, uuid)
        .ok_or_else(|| "UUID Minecraft invalide pour le cache skin.".to_owned())?;
    let _ = ensure_safe_skin_cache_dir(game_dir)?;
    write_bytes_atomic(&path, png_bytes, false)
        .map_err(|e| format!("Écriture cache tête de skin impossible: {e}"))?;
    Ok(path)
}

/// Récupère en arrière-plan le skin officiel Mojang (`sessionserver.mojang.com` -> `textures.minecraft.net`),
/// compose la tête `64×64` (visage + chapeau), met en cache disque 24h et retourne la Data URL PNG.
pub fn fetch_and_cache_skin_head(game_dir: &Path, uuid: &str) -> Result<String, String> {
    let clean_uuid = normalize_mc_uuid(uuid);
    if !is_hex_of_len(&clean_uuid, 32) {
        return Err("UUID Minecraft invalide.".to_owned());
    }
    let agent = build_no_redirect_agent(5, 5, 5)?;
    let profile_url = format!("{MOJANG_SESSION_PROFILE_BASE}{clean_uuid}");
    let profile_bytes = fetch_trusted_mojang_bytes(
        &agent,
        &profile_url,
        is_trusted_mojang_session_profile_url,
        MAX_SESSION_PROFILE_BYTES,
        "profil session Mojang",
    )?;
    let skin_url = extract_skin_url_from_session_profile(&profile_bytes)?;
    let skin_png_bytes = fetch_trusted_mojang_bytes(
        &agent,
        &skin_url,
        is_trusted_mojang_texture_url,
        MAX_SKIN_PNG_BYTES,
        "skin PNG Mojang",
    )?;
    let head_png = compose_skin_head_png(&skin_png_bytes)?;
    let _ = save_cached_skin_head(game_dir, &clean_uuid, &head_png);
    encode_png_data_url(&head_png)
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
        assert!(!is_token_fresh_by_clock(100, 0)); // broken epoch-0 system clock rejected
    }

    #[test]
    fn test_auth_sanitization_and_redaction() {
        let ch = DeviceCodeChallenge {
            device_code: "SUPER_SECRET_DEVICE_CODE_12345".to_owned(),
            user_code: "ABCD-1234".to_owned(),
            verification_uri: "https://www.microsoft.com/link".to_owned(),
            expires_in: 900,
            interval: 5,
        };
        let dbg = format!("{ch:?}");
        assert!(!dbg.contains("SUPER_SECRET_DEVICE_CODE_12345"));
        assert!(dbg.contains("[REDACTED]"));

        assert_eq!(sanitize_oauth_error_code("invalid_grant"), "invalid_grant");
        assert_eq!(
            sanitize_oauth_error_code("bad\r\n<script>alert(1)</script>"),
            "badscriptalert1script"
        );
        assert_eq!(sanitize_oauth_error_code("!!!"), "unknown_error");
        assert_eq!(sanitize_oauth_error_code(&"a".repeat(80)).len(), 40);

        assert!(is_valid_token_str("eyJhbGciOiJSUzI1NiJ9.abc.def"));
        assert!(!is_valid_token_str(""));
        assert!(!is_valid_token_str("tok with space"));
        assert!(!is_valid_token_str("tok\r\nX-Injected: 1"));

        assert!(is_valid_mc_username("Steve_123"));
        assert!(!is_valid_mc_username(""));
        assert!(!is_valid_mc_username("Steve\nInjected"));
        assert!(!is_valid_mc_username(&"a".repeat(33)));

        let bad_uhs = XblAuthResp {
            token: "tok".to_owned(),
            display_claims: XblDisplayClaims {
                xui: vec![XblUhs {
                    uhs: "1234;injected".to_owned(),
                }],
            },
        };
        assert!(extract_xbl_uhs(&bad_uhs).is_none());

        assert_eq!(encode_form(&[("k", "é&=")]), "k=%C3%A9%26%3D");
    }

    fn zlib_compress_with_zip_deflate(raw: &[u8]) -> Vec<u8> {
        use std::io::Write;
        let mut cursor = std::io::Cursor::new(Vec::new());
        {
            let mut zw = zip::ZipWriter::new(&mut cursor);
            let opts = zip::write::SimpleFileOptions::default()
                .compression_method(zip::CompressionMethod::Deflated);
            zw.start_file("d", opts).unwrap();
            zw.write_all(raw).unwrap();
            zw.finish().unwrap();
        }
        let buf = cursor.into_inner();
        // Parse local file header (signature 0x04034b50) to extract raw DEFLATE stream
        assert_eq!(&buf[0..4], b"PK\x03\x04");
        let comp_size = u32::from_le_bytes([buf[18], buf[19], buf[20], buf[21]]) as usize;
        let name_len = u16::from_le_bytes([buf[26], buf[27]]) as usize;
        let extra_len = u16::from_le_bytes([buf[28], buf[29]]) as usize;
        let data_start = 30 + name_len + extra_len;
        let deflate_bytes = &buf[data_start..data_start + comp_size];

        let mut zlib = Vec::with_capacity(deflate_bytes.len() + 6);
        zlib.push(0x78);
        zlib.push(0x9C);
        zlib.extend_from_slice(deflate_bytes);
        zlib.extend_from_slice(&adler32(raw).to_be_bytes());
        zlib
    }

    fn build_custom_png(
        dims: (u32, u32),
        bit_depth: u8,
        color_type: u8,
        palette: Option<&[[u8; 3]]>,
        trns: Option<&[u8]>,
        raw_scanlines: &[u8],
        use_deflate: bool,
    ) -> Vec<u8> {
        let (width, height) = dims;
        let zlib = if use_deflate {
            zlib_compress_with_zip_deflate(raw_scanlines)
        } else {
            let mut z = Vec::with_capacity(raw_scanlines.len() + 16);
            z.push(0x78);
            z.push(0x01);
            let chunks = raw_scanlines.len().div_ceil(65_535).max(1);
            for (idx, chunk) in raw_scanlines.chunks(65_535).enumerate() {
                z.push(u8::from(idx + 1 == chunks));
                let len = chunk.len() as u16;
                z.extend_from_slice(&len.to_le_bytes());
                z.extend_from_slice(&(!len).to_le_bytes());
                z.extend_from_slice(chunk);
            }
            z.extend_from_slice(&adler32(raw_scanlines).to_be_bytes());
            z
        };
        let mut png = Vec::new();
        png.extend_from_slice(&PNG_SIGNATURE);
        let mut ihdr = [0u8; 13];
        ihdr[0..4].copy_from_slice(&width.to_be_bytes());
        ihdr[4..8].copy_from_slice(&height.to_be_bytes());
        ihdr[8] = bit_depth;
        ihdr[9] = color_type;
        push_png_chunk(&mut png, b"IHDR", &ihdr);
        if let Some(pal) = palette {
            let mut plte = Vec::with_capacity(pal.len() * 3);
            for rgb in pal {
                plte.extend_from_slice(rgb);
            }
            push_png_chunk(&mut png, b"PLTE", &plte);
        }
        if let Some(t) = trns {
            push_png_chunk(&mut png, b"tRNS", t);
        }
        push_png_chunk(&mut png, b"IDAT", &zlib);
        push_png_chunk(&mut png, b"IEND", &[]);
        png
    }

    #[test]
    fn test_skin_head_compose_64x64_rgba_face_and_hat_blending() {
        let mut skin_rgba = vec![0u8; 64 * 64 * 4];
        let set_px = |buf: &mut [u8], x: usize, y: usize, px: [u8; 4]| {
            let off = (y * 64 + x) * 4;
            buf[off..off + 4].copy_from_slice(&px);
        };
        // Fill base face (8..16, 8..16) with warm skin tone
        for y in 8..16 {
            for x in 8..16 {
                set_px(&mut skin_rgba, x, y, [210, 160, 120, 255]);
            }
        }
        // Specific pixels to verify transparent hat, opaque hat, and semi-transparent hat
        set_px(&mut skin_rgba, 8, 8, [200, 40, 20, 255]); // hat (40,8) stays alpha=0
        set_px(&mut skin_rgba, 9, 8, [20, 40, 200, 255]);
        set_px(&mut skin_rgba, 41, 8, [10, 220, 30, 255]); // opaque hat replaces base
        set_px(&mut skin_rgba, 10, 8, [0, 0, 0, 255]);
        set_px(&mut skin_rgba, 42, 8, [255, 100, 0, 128]); // 50% alpha blend over black

        let skin_png = encode_rgba_png(64, 64, &skin_rgba).unwrap();
        let head_png = compose_skin_head_png(&skin_png).unwrap();
        let decoded = decode_png_rgba(&head_png).unwrap();
        assert_eq!(decoded.width, 64);
        assert_eq!(decoded.height, 64);

        // Verify crisp 8x8 nearest-neighbor tiles
        for dy in 0..8 {
            for dx in 0..8 {
                assert_eq!(decoded.pixel(dx, dy), [200, 40, 20, 255]);
                assert_eq!(decoded.pixel(8 + dx, dy), [10, 220, 30, 255]);
                assert_eq!(decoded.pixel(16 + dx, dy), [128, 50, 0, 255]);
                assert_eq!(decoded.pixel(24 + dx, dy), [210, 160, 120, 255]);
            }
        }

        // Data URL roundtrip & validation
        let data_url = encode_png_data_url(&head_png).unwrap();
        assert!(data_url.starts_with(PNG_DATA_URL_PREFIX));
        assert!(is_valid_png_data_url(&data_url));
        let b64_part = data_url.strip_prefix(PNG_DATA_URL_PREFIX).unwrap();
        assert_eq!(base64_decode(b64_part, MAX_PNG_DATA_URL_LEN).unwrap(), head_png);
    }

    #[test]
    fn test_skin_head_deflated_filters_palette_rgb_and_legacy_64x32() {
        // 1. Real DEFLATE-compressed 64x64 RGBA PNG with mixed scanline filters (Sub, Up, Avg, Paeth)
        let mut rgba = vec![0u8; 64 * 64 * 4];
        for y in 0..64usize {
            for x in 0..64usize {
                let off = (y * 64 + x) * 4;
                rgba[off] = ((x * 4) & 0xFF) as u8;
                rgba[off + 1] = ((y * 4) & 0xFF) as u8;
                rgba[off + 2] = (((x + y) * 2) & 0xFF) as u8;
                rgba[off + 3] = if x >= 32 && y < 16 { 0 } else { 255 };
            }
        }
        // Set opaque crown pixel on hat at (40, 8)
        let hat_off = (8 * 64 + 40) * 4;
        rgba[hat_off..hat_off + 4].copy_from_slice(&[250, 210, 40, 255]);

        let row_bytes = 64 * 4;
        let bpp = 4usize;
        let mut scanlines = Vec::with_capacity(64 * (1 + row_bytes));
        for y in 0..64usize {
            let filter = (y % 5) as u8;
            scanlines.push(filter);
            let cur = &rgba[y * row_bytes..(y + 1) * row_bytes];
            let prev = if y > 0 {
                &rgba[(y - 1) * row_bytes..y * row_bytes]
            } else {
                &[0u8; 256][..]
            };
            for i in 0..row_bytes {
                let a = if i >= bpp { cur[i - bpp] } else { 0 };
                let b = prev[i];
                let c = if i >= bpp { prev[i - bpp] } else { 0 };
                let encoded = match filter {
                    0 => cur[i],
                    1 => cur[i].wrapping_sub(a),
                    2 => cur[i].wrapping_sub(b),
                    3 => cur[i].wrapping_sub(((u16::from(a) + u16::from(b)) >> 1) as u8),
                    4 => cur[i].wrapping_sub(paeth_predictor(a, b, c)),
                    _ => unreachable!(),
                };
                scanlines.push(encoded);
            }
        }
        let deflated_png = build_custom_png((64, 64), 8, 6, None, None, &scanlines, true);
        let head = compose_skin_head_png(&deflated_png).unwrap();
        let dec = decode_png_rgba(&head).unwrap();
        assert_eq!(dec.pixel(0, 0), [250, 210, 40, 255]); // hat crown pixel
        assert_eq!(dec.pixel(8, 0), [9 * 4, 8 * 4, (9 + 8) * 2, 255]); // face pixel (9,8)

        // 2. Indexed PLTE + tRNS 64x64 skin (deflated)
        let palette = [[0, 0, 0], [180, 120, 90], [45, 190, 240]];
        let trns = [0u8, 255u8, 255u8];
        let mut pal_scan = Vec::with_capacity(64 * 65);
        for y in 0..64usize {
            pal_scan.push(0u8);
            for x in 0..64usize {
                let idx = if (8..16).contains(&x) && (8..16).contains(&y) {
                    1u8
                } else if x == 40 && y == 8 {
                    2u8
                } else {
                    0u8
                };
                pal_scan.push(idx);
            }
        }
        let indexed_png =
            build_custom_png((64, 64), 8, 3, Some(&palette), Some(&trns), &pal_scan, true);
        let indexed_head = decode_png_rgba(&compose_skin_head_png(&indexed_png).unwrap()).unwrap();
        assert_eq!(indexed_head.pixel(0, 0), [45, 190, 240, 255]);
        assert_eq!(indexed_head.pixel(8, 0), [180, 120, 90, 255]);

        // 3. RGB (no alpha, no tRNS) 64x64 skin: opaque hat background must NOT cover the face
        let mut rgb_scan = Vec::with_capacity(64 * (1 + 64 * 3));
        for y in 0..64usize {
            rgb_scan.push(0u8);
            for x in 0..64usize {
                if (8..16).contains(&x) && (8..16).contains(&y) {
                    rgb_scan.extend_from_slice(&[220, 170, 130]);
                } else {
                    rgb_scan.extend_from_slice(&[0, 0, 0]);
                }
            }
        }
        let rgb_png = build_custom_png((64, 64), 8, 2, None, None, &rgb_scan, true);
        let rgb_head = decode_png_rgba(&compose_skin_head_png(&rgb_png).unwrap()).unwrap();
        assert_eq!(rgb_head.pixel(0, 0), [220, 170, 130, 255]);

        // 4. Legacy 64x32 RGBA skin: opaque hat skipped, transparent hat applied
        let mut legacy_opaque = vec![255u8; 64 * 32 * 4];
        for y in 8..16 {
            for x in 8..16 {
                let o = (y * 64 + x) * 4;
                legacy_opaque[o..o + 4].copy_from_slice(&[90, 130, 210, 255]);
            }
        }
        let leg_opaque_png = encode_rgba_png(64, 32, &legacy_opaque).unwrap();
        let leg_opaque_head =
            decode_png_rgba(&compose_skin_head_png(&leg_opaque_png).unwrap()).unwrap();
        assert_eq!(leg_opaque_head.pixel(0, 0), [90, 130, 210, 255]);

        // Now give hat region transparency + one red pixel at (40,8)
        let mut legacy_trans = legacy_opaque;
        for y in 0..16 {
            for x in 32..64 {
                let o = (y * 64 + x) * 4;
                legacy_trans[o..o + 4].copy_from_slice(&[0, 0, 0, 0]);
            }
        }
        let red_hat = (8 * 64 + 40) * 4;
        legacy_trans[red_hat..red_hat + 4].copy_from_slice(&[240, 20, 20, 255]);
        let leg_trans_png = encode_rgba_png(64, 32, &legacy_trans).unwrap();
        let leg_trans_head =
            decode_png_rgba(&compose_skin_head_png(&leg_trans_png).unwrap()).unwrap();
        assert_eq!(leg_trans_head.pixel(0, 0), [240, 20, 20, 255]);
        assert_eq!(leg_trans_head.pixel(8, 0), [90, 130, 210, 255]);

        // 5. Reject undersized or corrupted PNGs cleanly
        let tiny_png = encode_rgba_png(32, 32, &vec![255u8; 32 * 32 * 4]).unwrap();
        assert!(compose_skin_head_png(&tiny_png).is_err());
        assert!(compose_skin_head_png(b"not a png").is_err());
        let mut corrupt = deflated_png;
        let last = corrupt.len() - 1;
        corrupt[last] ^= 0xFF;
        assert!(compose_skin_head_png(&corrupt).is_err());
    }

    #[test]
    fn test_extract_skin_url_and_disk_cache_and_data_url_hardening() {
        let tex_json = r#"{"textures":{"SKIN":{"url":"http://textures.minecraft.net/texture/1a4af718455d4aab528e7a61f86fa25e6a369d1768dcb13f7df319a713eb810b"}}}"#;
        let profile_json = serde_json::json!({
            "id": "069a79f444e94726a5befca90e38aaf5",
            "name": "Notch",
            "properties": [{
                "name": "textures",
                "value": base64_encode(tex_json.as_bytes())
            }]
        });
        let extracted = extract_skin_url_from_session_profile(
            serde_json::to_vec(&profile_json).unwrap().as_slice(),
        )
        .unwrap();
        assert_eq!(
            extracted,
            "https://textures.minecraft.net/texture/1a4af718455d4aab528e7a61f86fa25e6a369d1768dcb13f7df319a713eb810b"
        );

        // Untrusted third-party skin domain must be rejected fail-closed
        let evil_tex = r#"{"textures":{"SKIN":{"url":"https://evil.example/texture/abc"}}}"#;
        let evil_profile = serde_json::json!({
            "properties": [{ "name": "textures", "value": base64_encode(evil_tex.as_bytes()) }]
        });
        assert!(extract_skin_url_from_session_profile(
            serde_json::to_vec(&evil_profile).unwrap().as_slice()
        )
        .is_err());

        // Missing SKIN entry returns Err cleanly
        let no_skin = serde_json::json!({
            "properties": [{ "name": "textures", "value": base64_encode(b"{\"textures\":{}}") }]
        });
        assert!(extract_skin_url_from_session_profile(
            serde_json::to_vec(&no_skin).unwrap().as_slice()
        )
        .is_err());

        // Disk cache write / read / path hardening
        let tmp = std::env::temp_dir().join("mashclient_skin_head_cache_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();

        let uuid_dashed = "069A79F4-44E9-4726-A5BE-FCA90E38AAF5";
        let uuid_norm = "069a79f444e94726a5befca90e38aaf5";
        assert!(skin_head_cache_path(&tmp, "../../evil").is_none());
        assert!(skin_head_cache_path(&tmp, "not-hex").is_none());

        let sample_skin = encode_rgba_png(64, 64, &vec![180u8; 64 * 64 * 4]).unwrap();
        let head_png = compose_skin_head_png(&sample_skin).unwrap();
        let saved_path = save_cached_skin_head(&tmp, uuid_dashed, &head_png).unwrap();
        assert_eq!(
            saved_path,
            tmp.join("cache").join("skin_heads").join(format!("{uuid_norm}.png"))
        );

        let cached = load_cached_skin_head(&tmp, uuid_norm).expect("cached head must load");
        assert!(cached.is_fresh);
        assert!(is_valid_png_data_url(&cached.data_url));
        assert_eq!(cached.data_url, encode_png_data_url(&head_png).unwrap());

        // Corrupt file in cache must be rejected cleanly
        std::fs::write(&saved_path, b"corrupted").unwrap();
        assert!(load_cached_skin_head(&tmp, uuid_norm).is_none());

        // Data URL injection validation
        assert!(!is_valid_png_data_url("data:image/png;base64,"));
        assert!(!is_valid_png_data_url("data:image/png;base64,AAAA');alert(1)//"));
        assert!(!is_valid_png_data_url("data:image/png;base64,AA=A"));
        assert!(!is_valid_png_data_url("data:image/jpeg;base64,AAAA"));
        assert!(!is_valid_png_data_url("data:image/png;base64,AAA\nA"));

        let _ = std::fs::remove_dir_all(&tmp);
    }
}
