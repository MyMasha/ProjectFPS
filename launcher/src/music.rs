//! Module Musique temps réel MashClient :
//! - Détection native arrière-plan Spotify & Apple Music sous Windows 10/11 via Windows SMTC
//!   (un unique worker persistant PowerShell 5.1 masqué `CREATE_NO_WINDOW`, protocole JSON-lines,
//!   contrôles Play/Pause/Précédent/Suivant sur stdin, pochette extraite uniquement au changement de piste)
//! - Récupération asynchrone non-bloquante des paroles synchronisées (LRC) / texte via `https://lrclib.net`
//!   (allowlist HTTPS stricte + timeout 5s + réponse bornée <= 256 Ko)
//! - Cache disque atomique `<game_dir>/cache/lyrics/<fnv1a64_hex>.json` (TTL 30 jours)
//! - Pont temps réel atomique `<game_dir>/cache/now_playing.json` (léger, sans pochette) lu par le HUD Minecraft
//! - Compilation cross-platform propre (stub `available: false` hors Windows).

use crate::events::AppEvent;
use crate::fs_utils::{
    epoch_secs_now, is_regular_file, write_text_atomic, HEX_UPPER,
};
use crate::net::{
    build_no_redirect_agent, fetch_trusted_lyrics_json, is_allowed_lyrics_url, LyricsHttpError,
};
use crate::platform::fnv1a64;
use serde::{Deserialize, Serialize};
use std::io::Read;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tao::event_loop::EventLoopProxy;

/// Taille maximale autorisée d'une pochette binaire brute (256 Ko).
pub const MAX_COVER_BYTES: usize = 256 * 1024;

/// Taille maximale d'une Data URL de pochette validée (base64 + en-tête MIME).
pub const MAX_COVER_DATA_URL_LEN: usize = 360 * 1024;

/// Taille maximale d'une réponse HTTP JSON depuis `https://lrclib.net` (256 Ko).
pub const MAX_LYRICS_RESPONSE_BYTES: u64 = 256 * 1024;

/// Taille maximale d'un fichier de cache paroles lu depuis le disque (512 Ko).
const MAX_CACHED_LYRICS_FILE_BYTES: u64 = 512 * 1024;

/// Durée de vie du cache disque pour des paroles trouvées ou instrumentales (30 jours).
pub const LYRICS_CACHE_TTL_SECS: u64 = 30 * 24 * 3600;

/// Durée de vie du cache disque pour un titre confirmé introuvable sur LRCLIB (24 heures).
const LYRICS_NOT_FOUND_TTL_SECS: u64 = 24 * 3600;

const LYRICS_CACHE_SCHEMA_VERSION: u8 = 1;
const MAX_LYRIC_LINES: usize = 2000;
const MAX_PLAIN_LYRICS_BYTES: usize = 128 * 1024;
const MAX_METADATA_FIELD_CHARS: usize = 256;
const LRCLIB_USER_AGENT: &str = concat!("MashClient/", env!("CARGO_PKG_VERSION"));

const ALLOWED_COVER_DATA_PREFIXES: &[&str] = &[
    "data:image/png;base64,",
    "data:image/jpeg;base64,",
    "data:image/webp;base64,",
];

/// État de lecture média normalisé (contrat JSON partagé avec WebView2).
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum MusicPlaybackStatus {
    Playing,
    Paused,
    Stopped,
    Idle,
}

impl MusicPlaybackStatus {
    #[cfg_attr(not(any(target_os = "windows", test)), allow(dead_code))]
    pub fn from_worker_str(raw: &str) -> Self {
        match raw.trim().to_ascii_lowercase().as_str() {
            "playing" => Self::Playing,
            "paused" => Self::Paused,
            "stopped" => Self::Stopped,
            _ => Self::Idle,
        }
    }
}

/// Source applicative détectée par Windows SMTC.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum MusicSource {
    Spotify,
    AppleMusic,
    Other,
    None,
}

impl MusicSource {
    pub const fn is_preferred(self) -> bool {
        matches!(self, Self::Spotify | Self::AppleMusic)
    }
}

/// Statut de résolution des paroles pour la piste courante.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum LyricsStatus {
    Synced,
    Plain,
    Instrumental,
    NotFound,
    Loading,
    Idle,
}

/// Actions de contrôle média acceptées par la commande IPC `music_control`.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MusicControlAction {
    PlayPause,
    Next,
    Previous,
    RefreshLyrics,
}

impl MusicControlAction {
    /// Parse strictement l'identifiant d'action reçu via IPC (`play_pause`, `next`, `previous`, `refresh_lyrics`).
    pub fn parse(raw: &str) -> Option<Self> {
        let trimmed = raw.trim();
        if trimmed.eq_ignore_ascii_case("play_pause") {
            Some(Self::PlayPause)
        } else if trimmed.eq_ignore_ascii_case("next") {
            Some(Self::Next)
        } else if trimmed.eq_ignore_ascii_case("previous") {
            Some(Self::Previous)
        } else if trimmed.eq_ignore_ascii_case("refresh_lyrics") {
            Some(Self::RefreshLyrics)
        } else {
            None
        }
    }

    #[cfg_attr(not(target_os = "windows"), allow(dead_code))]
    pub const fn as_worker_command(self) -> Option<&'static str> {
        match self {
            Self::PlayPause => Some("play_pause"),
            Self::Next => Some("next"),
            Self::Previous => Some("previous"),
            Self::RefreshLyrics => None,
        }
    }
}

/// Ligne de parole synchronisée horodatée (millisecondes depuis le début du morceau).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct LyricLine {
    pub time_ms: u64,
    pub text: String,
}

/// Résultat normalisé d'une recherche de paroles (LRCLIB ou cache disque).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedLyrics {
    pub status: LyricsStatus,
    pub synced_lyrics: Vec<LyricLine>,
    pub plain_lyrics: String,
}

impl ParsedLyrics {
    pub fn not_found() -> Self {
        Self {
            status: LyricsStatus::NotFound,
            synced_lyrics: Vec::new(),
            plain_lyrics: String::new(),
        }
    }
}

/// Instantané complet poussé vers l'UI WebView2 (`{ "kind": "music_state", "data": ... }`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct MusicStateSnapshot {
    pub enabled: bool,
    pub available: bool,
    pub playing: bool,
    pub status: MusicPlaybackStatus,
    pub source: MusicSource,
    pub source_label: String,
    pub title: String,
    pub artist: String,
    pub album: String,
    pub position_ms: u64,
    pub duration_ms: u64,
    pub updated_at_ms: u64,
    pub cover_data_url: Option<String>,
    pub lyrics_status: LyricsStatus,
    pub synced_lyrics: Vec<LyricLine>,
    pub plain_lyrics: String,
}

impl MusicStateSnapshot {
    /// Construit un état inactif cohérent avec les drapeaux `enabled` et `available`.
    pub fn idle(enabled: bool, available: bool) -> Self {
        Self {
            enabled,
            available,
            playing: false,
            status: MusicPlaybackStatus::Idle,
            source: MusicSource::None,
            source_label: String::new(),
            title: String::new(),
            artist: String::new(),
            album: String::new(),
            position_ms: 0,
            duration_ms: 0,
            updated_at_ms: epoch_millis_now(),
            cover_data_url: None,
            lyrics_status: LyricsStatus::Idle,
            synced_lyrics: Vec::new(),
            plain_lyrics: String::new(),
        }
    }
}

/// Représentation d'une session SMTC candidate pour les tests et la logique de sélection prioritaire.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SessionCandidate {
    pub app_id: String,
    pub status: MusicPlaybackStatus,
    pub is_current: bool,
}

/// Horodatage UNIX courant en millisecondes.
pub fn epoch_millis_now() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| u64::try_from(d.as_millis()).unwrap_or(u64::MAX))
        .unwrap_or(0)
}

fn sanitize_metadata_text(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len().min(MAX_METADATA_FIELD_CHARS));
    for ch in raw.trim().chars() {
        if ch.is_control() {
            continue;
        }
        out.push(ch);
        if out.chars().count() >= MAX_METADATA_FIELD_CHARS {
            break;
        }
    }
    out.trim().to_owned()
}

/// Classifie un `SourceAppUserModelId` Windows SMTC en `(MusicSource, source_label)`.
pub fn classify_source(app_id: &str) -> (MusicSource, String) {
    let trimmed = app_id.trim();
    if trimmed.is_empty() {
        return (MusicSource::None, String::new());
    }
    let low = trimmed.to_ascii_lowercase();
    if low.contains("spotify") {
        return (MusicSource::Spotify, "Spotify".to_owned());
    }
    if low.contains("applemusic") || low.contains("apple.music") || low.contains("itunes") {
        return (MusicSource::AppleMusic, "Apple Music".to_owned());
    }

    let friendly = if low.contains("chrome") {
        "Chrome".to_owned()
    } else if low.contains("msedge") || low.contains("edge") {
        "Edge".to_owned()
    } else if low.contains("firefox") {
        "Firefox".to_owned()
    } else if low.contains("brave") {
        "Brave".to_owned()
    } else if low.contains("opera") {
        "Opera".to_owned()
    } else if low.contains("vlc") {
        "VLC".to_owned()
    } else if low.contains("tidal") {
        "TIDAL".to_owned()
    } else if low.contains("deezer") {
        "Deezer".to_owned()
    } else if low.contains("musicbee") {
        "MusicBee".to_owned()
    } else if low.contains("foobar") {
        "foobar2000".to_owned()
    } else {
        // Extrait un nom court propre sans suffixe `.exe` ni PackageFamilyName `_hash!App`
        let base = trimmed
            .rsplit(['\\', '/'])
            .next()
            .unwrap_or(trimmed)
            .split('!')
            .next()
            .unwrap_or(trimmed)
            .split('_')
            .next()
            .unwrap_or(trimmed);
        let without_exe = crate::fs_utils::strip_suffix_ci(base, ".exe").unwrap_or(base);
        let clean = sanitize_metadata_text(without_exe);
        if clean.is_empty() {
            "Media".to_owned()
        } else {
            clean
        }
    };
    (MusicSource::Other, friendly)
}

/// Normalise `(title, artist, album)` issus de SMTC.
/// Gère notamment la particularité d'Apple Music sous Windows où `Artist` vaut parfois `"Artiste — Album"`
/// lorsque `AlbumTitle` est laissé vide.
pub fn normalize_track_metadata(
    source: MusicSource,
    raw_title: &str,
    raw_artist: &str,
    raw_album: &str,
) -> (String, String, String) {
    let title = sanitize_metadata_text(raw_title);
    let mut artist = sanitize_metadata_text(raw_artist);
    let mut album = sanitize_metadata_text(raw_album);

    if source == MusicSource::AppleMusic && album.is_empty() {
        if let Some((art_part, alb_part)) = artist.split_once(" \u{2014} ") {
            let clean_art = art_part.trim();
            let clean_alb = alb_part.trim();
            if !clean_art.is_empty() && !clean_alb.is_empty() {
                album = clean_alb.to_owned();
                artist = clean_art.to_owned();
            }
        }
    }
    (title, artist, album)
}

/// Sélectionne la session SMTC prioritaire selon les règles :
/// 1. Spotify / Apple Music en lecture (`Playing`)
/// 2. Spotify / Apple Music en pause (`Paused`)
/// 3. Session courante Spotify / Apple Music (ou autre session Spotify / Apple Music)
/// 4. Autre application uniquement si elle est en lecture (`Playing`) en dernier recours.
pub fn select_preferred_session_index(candidates: &[SessionCandidate]) -> Option<usize> {
    let mut best_idx: Option<usize> = None;
    let mut best_rank: i32 = -1;

    for (idx, cand) in candidates.iter().enumerate() {
        let (src, _) = classify_source(&cand.app_id);
        let rank = if src.is_preferred() {
            match cand.status {
                MusicPlaybackStatus::Playing => {
                    if cand.is_current { 60 } else { 50 }
                }
                MusicPlaybackStatus::Paused => {
                    if cand.is_current { 40 } else { 30 }
                }
                _ => {
                    if cand.is_current { 20 } else { 15 }
                }
            }
        } else if src != MusicSource::None && cand.status == MusicPlaybackStatus::Playing {
            if cand.is_current { 10 } else { 5 }
        } else {
            -1
        };

        if rank > best_rank {
            best_rank = rank;
            best_idx = Some(idx);
        }
    }

    best_idx
}

/// Valide strictement qu'une pochette est une Data URL image PNG/JPEG/WebP base64 pure et bornée.
pub fn is_valid_cover_data_url(url: &str) -> bool {
    if url.len() > MAX_COVER_DATA_URL_LEN {
        return false;
    }
    let Some(b64) = ALLOWED_COVER_DATA_PREFIXES
        .iter()
        .find_map(|prefix| url.strip_prefix(prefix))
    else {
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
        } else if pad > 0
            || !(b.is_ascii_alphanumeric() || b == b'+' || b == b'/')
        {
            return false;
        }
    }
    pad == 0 || b64.len().is_multiple_of(4)
}

// ============================================================================
// Parseur LRC & Réponses JSON LRCLIB
// ============================================================================

fn parse_lrc_timestamp_ms(tag: &str) -> Option<u64> {
    let trimmed = tag.trim();
    let (mins_str, sec_part) = trimmed.split_once(':')?;
    if mins_str.is_empty()
        || mins_str.len() > 4
        || !mins_str.bytes().all(|b| b.is_ascii_digit())
    {
        return None;
    }
    let minutes: u64 = mins_str.parse().ok()?;

    let (secs_str, frac_opt) = if let Some((s, f)) = sec_part.split_once('.') {
        (s, Some(f))
    } else if let Some((s, f)) = sec_part.split_once(':') {
        (s, Some(f))
    } else {
        (sec_part, None)
    };

    if secs_str.is_empty()
        || secs_str.len() > 2
        || !secs_str.bytes().all(|b| b.is_ascii_digit())
    {
        return None;
    }
    let seconds: u64 = secs_str.parse().ok()?;
    if seconds >= 60 {
        return None;
    }

    let millis: u64 = match frac_opt {
        None => 0,
        Some(f) => {
            if f.is_empty() || f.len() > 3 || !f.bytes().all(|b| b.is_ascii_digit()) {
                return None;
            }
            let raw: u64 = f.parse().ok()?;
            match f.len() {
                1 => raw.saturating_mul(100),
                2 => raw.saturating_mul(10),
                3 => raw,
                _ => return None,
            }
        }
    };

    Some(
        minutes
            .saturating_mul(60_000)
            .saturating_add(seconds.saturating_mul(1_000))
            .saturating_add(millis),
    )
}

/// Parse un texte de paroles au format LRC (`[mm:ss.xx]`, `[mm:ss.xxx]`, `[mm:ss]`,
/// lignes multi-timestamps `[00:12.00][01:04.50]Refrain`), ignore les lignes vides et tags métadonnées,
/// et retourne un vecteur trié par `time_ms` croissant.
pub fn parse_lrc(lrc: &str) -> Vec<LyricLine> {
    let mut lines: Vec<LyricLine> = Vec::new();
    let mut timestamps: Vec<u64> = Vec::with_capacity(4);

    for raw_line in lrc.lines() {
        let mut rest = raw_line.trim_matches(|c: char| c == '\r' || c.is_whitespace());
        if rest.is_empty() {
            continue;
        }
        timestamps.clear();

        while let Some(after_open) = rest.strip_prefix('[') {
            let Some(close_idx) = after_open.find(']') else {
                break;
            };
            let inside = &after_open[..close_idx];
            if let Some(ts_ms) = parse_lrc_timestamp_ms(inside) {
                timestamps.push(ts_ms);
                rest = &after_open[close_idx + 1..];
            } else {
                // Tag métadonnée LRC (ex. `[ar:...]`, `[ti:...]`, `[offset:...]`) : ignorer cette ligne si aucun timestamp
                if timestamps.is_empty() {
                    rest = "";
                }
                break;
            }
        }

        if timestamps.is_empty() {
            continue;
        }

        let text = rest.trim();
        if text.is_empty() {
            continue;
        }

        for &time_ms in &timestamps {
            if lines.len() >= MAX_LYRIC_LINES {
                break;
            }
            lines.push(LyricLine {
                time_ms,
                text: text.to_owned(),
            });
        }
        if lines.len() >= MAX_LYRIC_LINES {
            break;
        }
    }

    lines.sort_by_key(|line| line.time_ms);
    lines
}

#[derive(Debug, Deserialize)]
struct LrclibTrackResponse {
    #[serde(rename = "trackName", default)]
    track_name: String,
    #[serde(rename = "artistName", default)]
    artist_name: String,
    #[serde(default)]
    duration: Option<f64>,
    #[serde(default)]
    instrumental: bool,
    #[serde(rename = "plainLyrics", default)]
    plain_lyrics: Option<String>,
    #[serde(rename = "syncedLyrics", default)]
    synced_lyrics: Option<String>,
}

fn truncate_plain_lyrics(raw: &str) -> String {
    let trimmed = raw.replace("\r\n", "\n").replace('\r', "\n");
    let trimmed = trimmed.trim();
    if trimmed.len() <= MAX_PLAIN_LYRICS_BYTES {
        return trimmed.to_owned();
    }
    let mut end = MAX_PLAIN_LYRICS_BYTES;
    while end > 0 && !trimmed.is_char_boundary(end) {
        end -= 1;
    }
    trimmed[..end].trim_end().to_owned()
}

fn convert_lrclib_track(track: &LrclibTrackResponse) -> ParsedLyrics {
    if track.instrumental {
        return ParsedLyrics {
            status: LyricsStatus::Instrumental,
            synced_lyrics: Vec::new(),
            plain_lyrics: String::new(),
        };
    }

    let plain_from_resp = track
        .plain_lyrics
        .as_deref()
        .map(truncate_plain_lyrics)
        .unwrap_or_default();

    if let Some(raw_synced) = track.synced_lyrics.as_deref() {
        let parsed_lines = parse_lrc(raw_synced);
        if !parsed_lines.is_empty() {
            let plain = if !plain_from_resp.is_empty() {
                plain_from_resp
            } else {
                let mut joined = String::new();
                for (i, line) in parsed_lines.iter().enumerate() {
                    if i > 0 {
                        joined.push('\n');
                    }
                    joined.push_str(&line.text);
                }
                truncate_plain_lyrics(&joined)
            };
            return ParsedLyrics {
                status: LyricsStatus::Synced,
                synced_lyrics: parsed_lines,
                plain_lyrics: plain,
            };
        }
    }

    if !plain_from_resp.is_empty() {
        return ParsedLyrics {
            status: LyricsStatus::Plain,
            synced_lyrics: Vec::new(),
            plain_lyrics: plain_from_resp,
        };
    }

    ParsedLyrics::not_found()
}

/// Décode une réponse JSON de `https://lrclib.net/api/get`.
pub fn parse_lrclib_track_json(bytes: &[u8]) -> Result<ParsedLyrics, String> {
    let track: LrclibTrackResponse = serde_json::from_slice(bytes)
        .map_err(|e| format!("Réponse JSON LRCLIB invalide: {e}"))?;
    Ok(convert_lrclib_track(&track))
}

fn normalize_match_text(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    let mut prev_space = false;
    for ch in s.trim().chars() {
        if ch.is_whitespace() {
            if !prev_space && !out.is_empty() {
                out.push(' ');
                prev_space = true;
            }
        } else {
            for lc in ch.to_lowercase() {
                out.push(lc);
            }
            prev_space = false;
        }
    }
    out.trim_end().to_owned()
}

fn score_search_candidate(
    cand: &LrclibTrackResponse,
    exp_artist: &str,
    exp_title: &str,
    exp_duration_ms: u64,
) -> i32 {
    let mut score: i32 = 0;

    let has_synced = cand
        .synced_lyrics
        .as_deref()
        .is_some_and(|s| !s.trim().is_empty());
    let has_plain = cand
        .plain_lyrics
        .as_deref()
        .is_some_and(|s| !s.trim().is_empty());

    if has_synced {
        score += 100;
    } else if has_plain {
        score += 40;
    } else if cand.instrumental {
        score += 30;
    } else {
        score -= 50;
    }

    let cand_title = normalize_match_text(&cand.track_name);
    if !exp_title.is_empty() && !cand_title.is_empty() {
        if cand_title == exp_title {
            score += 60;
        } else if cand_title.contains(exp_title) || exp_title.contains(&cand_title) {
            score += 25;
        }
    }

    let cand_artist = normalize_match_text(&cand.artist_name);
    if !exp_artist.is_empty() && !cand_artist.is_empty() {
        if cand_artist == exp_artist {
            score += 60;
        } else if cand_artist.contains(exp_artist) || exp_artist.contains(&cand_artist) {
            score += 25;
        }
    }

    if exp_duration_ms > 0 {
        if let Some(d_secs) = cand.duration.filter(|d| d.is_finite() && *d > 0.0) {
            let cand_ms = (d_secs * 1000.0).round() as u64;
            let diff_ms = cand_ms.abs_diff(exp_duration_ms);
            if diff_ms <= 3_000 {
                score += 45;
            } else if diff_ms <= 10_000 {
                score += 20;
            } else if diff_ms > 30_000 {
                score -= 20;
            }
        }
    }

    score
}

/// Décode une réponse tableau JSON de `https://lrclib.net/api/search` et retient la meilleure correspondance.
pub fn parse_lrclib_search_json(
    bytes: &[u8],
    expected_artist: &str,
    expected_title: &str,
    expected_duration_ms: u64,
) -> Result<Option<ParsedLyrics>, String> {
    let list: Vec<LrclibTrackResponse> = serde_json::from_slice(bytes)
        .map_err(|e| format!("Réponse JSON recherche LRCLIB invalide: {e}"))?;
    if list.is_empty() {
        return Ok(None);
    }

    let exp_artist = normalize_match_text(expected_artist);
    let exp_title = normalize_match_text(expected_title);

    let best = list.iter().max_by_key(|cand| {
        score_search_candidate(cand, &exp_artist, &exp_title, expected_duration_ms)
    });

    Ok(best.map(convert_lrclib_track))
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

fn append_query_param(url: &mut String, first: &mut bool, key: &str, value: &str) {
    url.push(if *first { '?' } else { '&' });
    *first = false;
    push_percent_encoded(url, key);
    url.push('=');
    push_percent_encoded(url, value);
}

/// Construit l'URL HTTPS stricte `https://lrclib.net/api/get?...` pour une piste.
pub fn build_lrclib_get_url(artist: &str, title: &str, album: &str, duration_ms: u64) -> String {
    let mut url = String::from("https://lrclib.net/api/get");
    let mut first = true;
    append_query_param(&mut url, &mut first, "artist_name", artist.trim());
    append_query_param(&mut url, &mut first, "track_name", title.trim());
    if !album.trim().is_empty() {
        append_query_param(&mut url, &mut first, "album_name", album.trim());
    }
    let duration_secs = duration_ms.saturating_add(500) / 1000;
    if duration_secs > 0 {
        let secs_str = duration_secs.to_string();
        append_query_param(&mut url, &mut first, "duration", &secs_str);
    }
    url
}

/// Construit l'URL HTTPS stricte de repli `https://lrclib.net/api/search?...`.
pub fn build_lrclib_search_url(artist: &str, title: &str) -> String {
    let mut url = String::from("https://lrclib.net/api/search");
    let mut first = true;
    append_query_param(&mut url, &mut first, "track_name", title.trim());
    if !artist.trim().is_empty() {
        append_query_param(&mut url, &mut first, "artist_name", artist.trim());
    }
    url
}

/// Nettoie les suffixes fréquents de streaming (`(feat. ...)`, `- Remastered`, `[Radio Edit]`)
/// pour améliorer le taux de correspondance lors du repli `/api/search`.
fn clean_track_title_for_search(title: &str) -> String {
    let mut cur = title.trim();
    for sep in [" (", " [", " - "] {
        if let Some((head, _)) = cur.split_once(sep) {
            let trimmed_head = head.trim();
            if trimmed_head.len() >= 2 {
                cur = trimmed_head;
            }
        }
    }
    cur.to_owned()
}

fn primary_artist_for_search(artist: &str) -> String {
    let trimmed = artist.trim();
    for sep in [", ", " & ", " feat. ", " ft. ", "; "] {
        if let Some((head, _)) = trimmed.split_once(sep) {
            let h = head.trim();
            if h.len() >= 2 {
                return h.to_owned();
            }
        }
    }
    trimmed.to_owned()
}

/// Interroge `https://lrclib.net/api/get` (puis `/api/search` sur 404) avec timeout 5s et borne 256 Ko.
pub fn fetch_lyrics_from_lrclib(
    artist: &str,
    title: &str,
    album: &str,
    duration_ms: u64,
) -> Result<ParsedLyrics, String> {
    if title.trim().is_empty() {
        return Ok(ParsedLyrics::not_found());
    }
    let agent = build_no_redirect_agent(5, 5, 5)?;

    if !artist.trim().is_empty() {
        let get_url = build_lrclib_get_url(artist, title, album, duration_ms);
        if is_allowed_lyrics_url(&get_url) {
            match fetch_trusted_lyrics_json(
                &agent,
                &get_url,
                LRCLIB_USER_AGENT,
                MAX_LYRICS_RESPONSE_BYTES,
            ) {
                Ok(bytes) => {
                    let parsed = parse_lrclib_track_json(&bytes)?;
                    if parsed.status != LyricsStatus::NotFound {
                        return Ok(parsed);
                    }
                }
                Err(LyricsHttpError::NotFound) => {}
                Err(LyricsHttpError::Other(e)) => return Err(e),
            }
        }
    }

    let search_url = build_lrclib_search_url(artist, title);
    if is_allowed_lyrics_url(&search_url) {
        match fetch_trusted_lyrics_json(
            &agent,
            &search_url,
            LRCLIB_USER_AGENT,
            MAX_LYRICS_RESPONSE_BYTES,
        ) {
            Ok(bytes) => {
                if let Some(parsed) =
                    parse_lrclib_search_json(&bytes, artist, title, duration_ms)?
                {
                    if parsed.status != LyricsStatus::NotFound {
                        return Ok(parsed);
                    }
                }
            }
            Err(LyricsHttpError::NotFound) => {}
            Err(LyricsHttpError::Other(e)) => return Err(e),
        }
    }

    // Repli léger si le titre contenait `(feat. ...)` / `- Remastered` ou plusieurs artistes
    let cleaned_title = clean_track_title_for_search(title);
    let primary_artist = primary_artist_for_search(artist);
    if cleaned_title != title.trim() || primary_artist != artist.trim() {
        let fallback_url = build_lrclib_search_url(&primary_artist, &cleaned_title);
        if is_allowed_lyrics_url(&fallback_url) {
            match fetch_trusted_lyrics_json(
                &agent,
                &fallback_url,
                LRCLIB_USER_AGENT,
                MAX_LYRICS_RESPONSE_BYTES,
            ) {
                Ok(bytes) => {
                    if let Some(parsed) = parse_lrclib_search_json(
                        &bytes,
                        &primary_artist,
                        &cleaned_title,
                        duration_ms,
                    )? {
                        if parsed.status != LyricsStatus::NotFound {
                            return Ok(parsed);
                        }
                    }
                }
                Err(LyricsHttpError::NotFound) => {}
                Err(LyricsHttpError::Other(e)) => return Err(e),
            }
        }
    }

    Ok(ParsedLyrics::not_found())
}

// ============================================================================
// Cache disque atomique `<game_dir>/cache/lyrics/<fnv1a64_hex>.json`
// ============================================================================

#[derive(Debug, Clone, Serialize, Deserialize)]
struct CachedLyricsFile {
    schema_version: u8,
    artist_norm: String,
    title_norm: String,
    cached_at_epoch_secs: u64,
    lyrics_status: LyricsStatus,
    synced_lyrics: Vec<LyricLine>,
    plain_lyrics: String,
}

fn canonical_track_key(artist: &str, title: &str) -> String {
    let a = normalize_match_text(artist);
    let t = normalize_match_text(title);
    if t.is_empty() {
        return String::new();
    }
    format!("{a}\x1f{t}")
}

/// Calcule le chemin déterministe `<game_dir>/cache/lyrics/<fnv1a64_hex>.json` pour une piste.
pub fn lyrics_cache_path(game_dir: &Path, artist: &str, title: &str) -> PathBuf {
    let key = canonical_track_key(artist, title);
    let hash = fnv1a64(key.as_bytes());
    game_dir
        .join("cache")
        .join("lyrics")
        .join(format!("{hash:016x}.json"))
}

/// Charge les paroles depuis le cache disque si présentes, régulières (hors symlink),
/// cohérentes avec `(artist, title)` et dans le TTL (30 jours ; 24h pour `not_found`).
pub fn load_cached_lyrics(
    game_dir: &Path,
    artist: &str,
    title: &str,
    now_epoch_secs: u64,
) -> Option<ParsedLyrics> {
    let title_norm = normalize_match_text(title);
    if title_norm.is_empty() {
        return None;
    }
    let artist_norm = normalize_match_text(artist);
    let path = lyrics_cache_path(game_dir, artist, title);
    if !is_regular_file(&path) {
        return None;
    }

    let file = std::fs::File::open(&path).ok()?;
    let mut bytes = Vec::new();
    file.take(MAX_CACHED_LYRICS_FILE_BYTES.saturating_add(1))
        .read_to_end(&mut bytes)
        .ok()?;
    if (bytes.len() as u64) > MAX_CACHED_LYRICS_FILE_BYTES {
        return None;
    }

    let entry: CachedLyricsFile = serde_json::from_slice(&bytes).ok()?;
    if entry.schema_version != LYRICS_CACHE_SCHEMA_VERSION
        || entry.artist_norm != artist_norm
        || entry.title_norm != title_norm
    {
        return None;
    }

    let ttl = if entry.lyrics_status == LyricsStatus::NotFound {
        LYRICS_NOT_FOUND_TTL_SECS
    } else {
        LYRICS_CACHE_TTL_SECS
    };
    let age = now_epoch_secs.checked_sub(entry.cached_at_epoch_secs)?;
    if age > ttl {
        return None;
    }

    Some(ParsedLyrics {
        status: entry.lyrics_status,
        synced_lyrics: entry.synced_lyrics,
        plain_lyrics: entry.plain_lyrics,
    })
}

/// Sauvegarde atomiquement les paroles résolues dans `<game_dir>/cache/lyrics/<fnv1a64_hex>.json`.
pub fn save_cached_lyrics(
    game_dir: &Path,
    artist: &str,
    title: &str,
    parsed: &ParsedLyrics,
    now_epoch_secs: u64,
) -> Result<(), String> {
    let title_norm = normalize_match_text(title);
    if title_norm.is_empty() {
        return Ok(());
    }
    let path = lyrics_cache_path(game_dir, artist, title);
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)
            .map_err(|e| format!("Création dossier cache paroles impossible: {e}"))?;
    }
    let payload = CachedLyricsFile {
        schema_version: LYRICS_CACHE_SCHEMA_VERSION,
        artist_norm: normalize_match_text(artist),
        title_norm,
        cached_at_epoch_secs: now_epoch_secs,
        lyrics_status: parsed.status,
        synced_lyrics: parsed.synced_lyrics.clone(),
        plain_lyrics: parsed.plain_lyrics.clone(),
    };
    let json = serde_json::to_string(&payload)
        .map_err(|e| format!("Sérialisation cache paroles impossible: {e}"))?;
    write_text_atomic(&path, &json, false)
        .map_err(|e| format!("Écriture atomique cache paroles impossible: {e}"))
}

// ============================================================================
// Pont temps réel atomique `<game_dir>/cache/now_playing.json` (HUD in-game)
// ============================================================================

/// Calcule le chemin du fichier pont temps réel `<game_dir>/cache/now_playing.json`
/// consommé par le HUD Minecraft (`MusicHudBridge.java`).
pub fn now_playing_path(game_dir: &Path) -> PathBuf {
    game_dir.join("cache").join("now_playing.json")
}

/// Charge JSON légère écrite dans `<game_dir>/cache/now_playing.json` (volontairement
/// sans `cover_data_url` afin de rester légère et instantanée à relire côté Java).
#[derive(Debug, Serialize)]
struct NowPlayingBridgePayload<'a> {
    enabled: bool,
    playing: bool,
    status: MusicPlaybackStatus,
    source: MusicSource,
    source_label: &'a str,
    title: &'a str,
    artist: &'a str,
    album: &'a str,
    position_ms: u64,
    duration_ms: u64,
    updated_at_ms: u64,
    lyrics_status: LyricsStatus,
    synced_lyrics: &'a [LyricLine],
    plain_lyrics: &'a str,
}

/// Écrit atomiquement `<game_dir>/cache/now_playing.json` (fichier temporaire + `rename` via `fs_utils`)
/// sans `cover_data_url` pour alimenter le module HUD `hud_music` en direct dans Minecraft.
pub fn write_now_playing_atomic(
    game_dir: &Path,
    snapshot: &MusicStateSnapshot,
) -> Result<(), String> {
    if game_dir.as_os_str().is_empty() {
        return Ok(());
    }
    let path = now_playing_path(game_dir);
    if let Some(parent) = path.parent() {
        std::fs::create_dir_all(parent)
            .map_err(|e| format!("Création dossier cache now_playing impossible: {e}"))?;
    }
    let payload = NowPlayingBridgePayload {
        enabled: snapshot.enabled,
        playing: snapshot.playing,
        status: snapshot.status,
        source: snapshot.source,
        source_label: &snapshot.source_label,
        title: &snapshot.title,
        artist: &snapshot.artist,
        album: &snapshot.album,
        position_ms: snapshot.position_ms,
        duration_ms: snapshot.duration_ms,
        updated_at_ms: snapshot.updated_at_ms,
        lyrics_status: snapshot.lyrics_status,
        synced_lyrics: &snapshot.synced_lyrics,
        plain_lyrics: &snapshot.plain_lyrics,
    };
    let json = serde_json::to_string(&payload)
        .map_err(|e| format!("Sérialisation now_playing impossible: {e}"))?;
    write_text_atomic(&path, &json, false)
        .map_err(|e| format!("Écriture atomique now_playing impossible: {e}"))
}

/// Persiste de manière sérialisée (anti-course) le dernier `MusicStateSnapshot` dans
/// `<game_dir>/cache/now_playing.json` si le dossier de jeu existe ; ne panique jamais.
fn persist_latest_now_playing(
    shared: &Mutex<SharedMusicState>,
    game_dir: &Mutex<PathBuf>,
    io_lock: &Mutex<()>,
) {
    let _io_guard = io_lock.lock().unwrap_or_else(|e| e.into_inner());
    let snapshot = shared
        .lock()
        .map(|s| s.snapshot.clone())
        .unwrap_or_else(|e| e.into_inner().snapshot.clone());
    let dir = game_dir
        .lock()
        .map(|g| g.clone())
        .unwrap_or_else(|e| e.into_inner().clone());
    if !dir.is_dir() {
        return;
    }
    let _ = write_now_playing_atomic(&dir, &snapshot);
}

// ============================================================================
// Encodage PowerShell `-EncodedCommand` (UTF-16LE + Base64 pur Rust)
// ============================================================================

#[cfg(any(target_os = "windows", test))]
fn compact_powershell_script(script: &str) -> String {
    let mut compacted = String::with_capacity(script.len());
    for line in script.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() || trimmed.starts_with('#') {
            continue;
        }
        if !compacted.is_empty() {
            compacted.push('\n');
        }
        compacted.push_str(trimmed);
    }
    compacted
}

#[cfg(any(target_os = "windows", test))]
fn encode_powershell_utf16le_base64(script: &str) -> String {
    const ALPHABET: &[u8; 64] =
        b"ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    let compacted = compact_powershell_script(script);
    let mut bytes = Vec::with_capacity(compacted.len().saturating_mul(2));
    for unit in compacted.encode_utf16() {
        bytes.extend_from_slice(&unit.to_le_bytes());
    }
    let mut out = Vec::with_capacity(bytes.len().div_ceil(3).saturating_mul(4));
    let (chunks, rem) = bytes.as_chunks::<3>();
    for &[b0, b1, b2] in chunks {
        let n = (u32::from(b0) << 16) | (u32::from(b1) << 8) | u32::from(b2);
        out.push(ALPHABET[((n >> 18) & 0x3F) as usize]);
        out.push(ALPHABET[((n >> 12) & 0x3F) as usize]);
        out.push(ALPHABET[((n >> 6) & 0x3F) as usize]);
        out.push(ALPHABET[(n & 0x3F) as usize]);
    }
    match rem {
        [b0] => {
            let n = u32::from(*b0) << 16;
            out.push(ALPHABET[((n >> 18) & 0x3F) as usize]);
            out.push(ALPHABET[((n >> 12) & 0x3F) as usize]);
            out.push(b'=');
            out.push(b'=');
        }
        [b0, b1] => {
            let n = (u32::from(*b0) << 16) | (u32::from(*b1) << 8);
            out.push(ALPHABET[((n >> 18) & 0x3F) as usize]);
            out.push(ALPHABET[((n >> 12) & 0x3F) as usize]);
            out.push(ALPHABET[((n >> 6) & 0x3F) as usize]);
            out.push(b'=');
        }
        _ => {}
    }
    String::from_utf8(out).unwrap_or_default()
}

// ============================================================================
// Worker persistant Windows SMTC (PowerShell 5.1 masqué CREATE_NO_WINDOW)
// ============================================================================

#[cfg(any(target_os = "windows", test))]
#[derive(Debug, Deserialize)]
struct SmtcWorkerMessage {
    available: bool,
    #[serde(default)]
    status: String,
    #[serde(default)]
    app_id: String,
    #[serde(default)]
    title: String,
    #[serde(default)]
    artist: String,
    #[serde(default)]
    album: String,
    #[serde(default)]
    position_ms: u64,
    #[serde(default)]
    duration_ms: u64,
    #[serde(default)]
    updated_at_ms: u64,
    #[serde(default)]
    cover_changed: bool,
    #[serde(default)]
    cover_data_url: Option<String>,
    #[serde(default)]
    forced_poll: bool,
}

#[cfg(target_os = "windows")]
const SMTC_WORKER_SCRIPT: &str = r#"
$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$u8 = New-Object System.Text.UTF8Encoding($false)
[Console]::InputEncoding = $u8
[Console]::OutputEncoding = $u8
$OutputEncoding = $u8

function Emit($o) {
    try {
        [Console]::Out.WriteLine(($o | ConvertTo-Json -Compress -Depth 4))
        [Console]::Out.Flush()
    } catch {}
}

function EmitIdle([bool]$av, [bool]$cc, [bool]$f, [int64]$ts) {
    Emit ([ordered]@{ available = $av; status = 'idle'; app_id = ''; title = ''; artist = ''; album = ''; position_ms = [int64]0; duration_ms = [int64]0; updated_at_ms = $ts; cover_changed = $cc; cover_data_url = $null; forced_poll = $f })
}

try {
    Add-Type -AssemblyName System.Runtime.WindowsRuntime
    $TMgr = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionManager, Windows.Media.Control, ContentType=WindowsRuntime]
    $TProps = [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionMediaProperties, Windows.Media.Control, ContentType=WindowsRuntime]
    [Windows.Media.Control.GlobalSystemMediaTransportControlsSessionPlaybackStatus, Windows.Media.Control, ContentType=WindowsRuntime] | Out-Null
    $TStrm = [Windows.Storage.Streams.IRandomAccessStreamWithContentType, Windows.Storage.Streams, ContentType=WindowsRuntime]
} catch {
    EmitIdle $false $false $false ([int64][DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds())
    exit 2
}

$asTask = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object {
    $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'
})[0]
$asRead = ([System.IO.WindowsRuntimeStreamExtensions].GetMethods() | Where-Object {
    $_.Name -eq 'AsStreamForRead' -and $_.GetParameters().Count -eq 1
})[0]

if ($null -eq $asTask -or $null -eq $asRead) {
    EmitIdle $false $false $false ([int64][DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds())
    exit 2
}

function AwaitRT($op, $t, [int]$ms = 2500) {
    if ($null -eq $op) { return $null }
    $nt = $asTask.MakeGenericMethod($t).Invoke($null, @($op))
    if (-not $nt.Wait($ms)) { return $null }
    return $nt.Result
}

function SrcKind([string]$id) {
    if ([string]::IsNullOrWhiteSpace($id)) { return 'none' }
    $l = $id.ToLowerInvariant()
    if ($l.Contains('spotify')) { return 'spotify' }
    if ($l.Contains('applemusic') -or $l.Contains('apple.music') -or $l.Contains('itunes')) { return 'apple_music' }
    return 'other'
}

function IsPref([string]$k) { return ($k -eq 'spotify' -or $k -eq 'apple_music') }

function ReadThumb($ref) {
    if ($null -eq $ref) { return $null }
    $rs = $null; $ms = $null
    try {
        $op = AwaitRT ($ref.OpenReadAsync()) $TStrm 2500
        if ($null -eq $op) { return $null }
        $rs = $asRead.Invoke($null, @($op))
        if ($null -eq $rs) { return $null }
        $ms = New-Object System.IO.MemoryStream
        $buf = New-Object byte[] 16384
        $cap = 262144; $tot = 0
        while ($tot -le $cap) {
            $n = $rs.Read($buf, 0, [Math]::Min($buf.Length, ($cap + 1) - $tot))
            if ($n -le 0) { break }
            $ms.Write($buf, 0, $n)
            $tot += $n
        }
        if ($tot -le 0 -or $tot -gt $cap) { return $null }
        $b = $ms.ToArray(); $m = $null
        if ($b.Length -ge 8 -and $b[0] -eq 0x89 -and $b[1] -eq 0x50 -and $b[2] -eq 0x4E -and $b[3] -eq 0x47 -and $b[4] -eq 0x0D -and $b[5] -eq 0x0A -and $b[6] -eq 0x1A -and $b[7] -eq 0x0A) { $m = 'image/png' }
        elseif ($b.Length -ge 3 -and $b[0] -eq 0xFF -and $b[1] -eq 0xD8 -and $b[2] -eq 0xFF) { $m = 'image/jpeg' }
        elseif ($b.Length -ge 12 -and $b[0] -eq 0x52 -and $b[1] -eq 0x49 -and $b[2] -eq 0x46 -and $b[3] -eq 0x46 -and $b[8] -eq 0x57 -and $b[9] -eq 0x45 -and $b[10] -eq 0x42 -and $b[11] -eq 0x50) { $m = 'image/webp' }
        if ($null -eq $m) { return $null }
        return ('data:' + $m + ';base64,' + [Convert]::ToBase64String($b))
    } catch { return $null }
    finally {
        if ($null -ne $ms) { try { $ms.Dispose() } catch {} }
        if ($null -ne $rs) { try { $rs.Dispose() } catch {} }
    }
}

function PickSess($m) {
    $cur = $null
    try { $cur = $m.GetCurrentSession() } catch {}
    $cid = if ($null -ne $cur) { [string]$cur.SourceAppUserModelId } else { '' }
    $all = @()
    try { $all = @($m.GetSessions()) } catch {}
    $best = $null; $br = -1
    foreach ($s in $all) {
        if ($null -eq $s) { continue }
        $aid = ''; try { $aid = [string]$s.SourceAppUserModelId } catch { continue }
        $k = SrcKind $aid
        $st = -1; try { $st = [int]$s.GetPlaybackInfo().PlaybackStatus } catch { continue }
        $ic = ($cid -ne '' -and $aid -eq $cid)
        $r = -1
        if (IsPref $k) {
            if ($st -eq 4) { $r = if ($ic) { 60 } else { 50 } }
            elseif ($st -eq 5) { $r = if ($ic) { 40 } else { 30 } }
            elseif ($ic) { $r = 20 } else { $r = 15 }
        } elseif ($k -ne 'none' -and $st -eq 4) {
            $r = if ($ic) { 10 } else { 5 }
        }
        if ($r -gt $br) { $br = $r; $best = $s }
    }
    if ($null -eq $best -and $null -ne $cur) {
        $ck = SrcKind $cid; $cs = -1
        try { $cs = [int]$cur.GetPlaybackInfo().PlaybackStatus } catch {}
        if ((IsPref $ck) -or ($ck -ne 'none' -and $cs -eq 4)) { $best = $cur }
    }
    return $best
}

function StName([int]$v) {
    if ($v -eq 4) { return 'playing' }
    if ($v -eq 5) { return 'paused' }
    if ($v -eq 3) { return 'stopped' }
    return 'idle'
}

$script:mgr = $null
try { $script:mgr = AwaitRT ($TMgr::RequestAsync()) $TMgr 4000 } catch { $script:mgr = $null }
if ($null -eq $script:mgr) {
    EmitIdle $false $false $false ([int64][DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds())
    exit 2
}

$script:lastKey = ''
$script:lastCovOk = $false

function Poll([bool]$forced) {
    if ($null -eq $script:mgr) {
        try { $script:mgr = AwaitRT ($TMgr::RequestAsync()) $TMgr 3000 } catch { $script:mgr = $null }
    }
    $now = [DateTimeOffset]::UtcNow
    $nowMs = [int64]$now.ToUnixTimeMilliseconds()
    if ($null -eq $script:mgr) {
        EmitIdle $false $false $forced $nowMs
        return
    }
    $s = $null
    try { $s = PickSess $script:mgr } catch { $script:mgr = $null; $s = $null }
    if ($null -eq $s) {
        $cc = ($script:lastKey -ne ''); $script:lastKey = ''; $script:lastCovOk = $false
        EmitIdle $true $cc $forced $nowMs
        return
    }
    $aid = ''; try { $aid = [string]$s.SourceAppUserModelId } catch {}
    $pi = $null; $st = 'idle'
    try { $pi = $s.GetPlaybackInfo(); if ($null -ne $pi) { $st = StName ([int]$pi.PlaybackStatus) } } catch {}
    $ti = ''; $ar = ''; $al = ''; $th = $null
    try {
        $pr = AwaitRT ($s.TryGetMediaPropertiesAsync()) $TProps 2000
        if ($null -ne $pr) {
            if ($null -ne $pr.Title) { $ti = [string]$pr.Title }
            if ($null -ne $pr.Artist) { $ar = [string]$pr.Artist }
            if ($null -ne $pr.AlbumTitle) { $al = [string]$pr.AlbumTitle }
            $th = $pr.Thumbnail
        }
    } catch {}
    $pos = [int64]0; $dur = [int64]0
    try {
        $tl = $s.GetTimelineProperties()
        if ($null -ne $tl) {
            $sm = [int64][Math]::Max(0, [Math]::Round($tl.StartTime.TotalMilliseconds))
            $em = [int64][Math]::Max(0, [Math]::Round($tl.EndTime.TotalMilliseconds))
            $rp = [int64][Math]::Max(0, [Math]::Round($tl.Position.TotalMilliseconds))
            if ($em -gt $sm) { $dur = $em - $sm; $pos = [int64][Math]::Max(0, $rp - $sm) } else { $dur = $em; $pos = $rp }
            if ($st -eq 'playing') {
                $lu = $tl.LastUpdatedTime
                if ($null -ne $lu -and $lu.Year -gt 1970) {
                    $dm = [int64][Math]::Round(($now - $lu).TotalMilliseconds)
                    if ($dm -gt 0 -and $dm -lt 43200000) {
                        $rt = 1.0
                        try { if ($null -ne $pi -and $null -ne $pi.PlaybackRate) { $rv = [double]$pi.PlaybackRate; if ($rv -gt 0.1 -and $rv -lt 4.0) { $rt = $rv } } } catch {}
                        $pos = $pos + [int64][Math]::Round($dm * $rt)
                    }
                }
            }
            if ($dur -gt 0 -and $pos -gt $dur) { $pos = $dur }
            if ($pos -lt 0) { $pos = 0 }
        }
    } catch {}
    $ck = ($aid + '|' + $ar + '|' + $ti + '|' + $al)
    $cc = $false; $cu = $null
    if ($ck -ne $script:lastKey) {
        $script:lastKey = $ck; $cc = $true
        $cu = ReadThumb $th
        $script:lastCovOk = ($null -ne $cu)
    } elseif (-not $script:lastCovOk -and $null -ne $th) {
        $mc = ReadThumb $th
        if ($null -ne $mc) { $cc = $true; $cu = $mc; $script:lastCovOk = $true }
    }
    Emit ([ordered]@{ available = $true; status = $st; app_id = $aid; title = $ti; artist = $ar; album = $al; position_ms = $pos; duration_ms = $dur; updated_at_ms = $nowMs; cover_changed = $cc; cover_data_url = $cu; forced_poll = $forced })
}

$iv = 1000
Poll $true
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$rt = [Console]::In.ReadLineAsync()
while ($true) {
    $wm = [Math]::Max(50, $iv - [int]$sw.ElapsedMilliseconds)
    if ($rt.Wait($wm)) {
        $ln = $rt.Result
        if ($null -eq $ln) { break }
        $c = $ln.Trim([char]0xFEFF, ' ', "`t", "`r", "`n").ToLowerInvariant()
        if ($c -eq 'quit') { break }
        if ($c -eq 'mode background') { $iv = 2000 }
        elseif ($c -eq 'mode active') { $iv = 1000; Poll $true; $sw.Restart() }
        elseif ($c -eq 'poll') { Poll $true; $sw.Restart() }
        elseif ($c -eq 'play_pause' -or $c -eq 'next' -or $c -eq 'previous') {
            try {
                $t = PickSess $script:mgr
                if ($null -ne $t) {
                    if ($c -eq 'play_pause') { AwaitRT ($t.TryTogglePlayPauseAsync()) ([bool]) 2000 | Out-Null }
                    elseif ($c -eq 'next') { AwaitRT ($t.TrySkipNextAsync()) ([bool]) 2000 | Out-Null }
                    elseif ($c -eq 'previous') { AwaitRT ($t.TrySkipPreviousAsync()) ([bool]) 2000 | Out-Null }
                    Start-Sleep -Milliseconds 140
                }
            } catch {}
            Poll $true; $sw.Restart()
        }
        $rt = [Console]::In.ReadLineAsync()
    } elseif ($sw.ElapsedMilliseconds -ge $iv) {
        Poll $false; $sw.Restart()
    }
}
"#;

// ============================================================================
// État partagé & Orchestrateur non-bloquant `MusicBridge`
// ============================================================================

struct LyricsJob {
    generation: u64,
    artist: String,
    title: String,
    album: String,
    duration_ms: u64,
    game_dir: PathBuf,
    force_refresh: bool,
}

struct SharedMusicState {
    snapshot: MusicStateSnapshot,
    track_key: String,
    generation: u64,
    has_emitted: bool,
    last_emit: Instant,
}

impl SharedMusicState {
    fn new(enabled: bool) -> Self {
        Self {
            snapshot: MusicStateSnapshot::idle(enabled, cfg!(target_os = "windows")),
            track_key: String::new(),
            generation: 0,
            has_emitted: false,
            last_emit: Instant::now(),
        }
    }

    #[cfg(any(target_os = "windows", test))]
    fn apply_worker_message(
        &mut self,
        msg: SmtcWorkerMessage,
        game_dir: &Path,
    ) -> (Option<MusicStateSnapshot>, Option<LyricsJob>) {
        if !self.snapshot.enabled {
            return (None, None);
        }

        let prev_available = self.snapshot.available;
        let prev_status = self.snapshot.status;
        let prev_source = self.snapshot.source;
        let prev_title = self.snapshot.title.clone();
        let prev_artist = self.snapshot.artist.clone();
        let prev_album = self.snapshot.album.clone();
        let prev_duration = self.snapshot.duration_ms;
        let prev_position = self.snapshot.position_ms;
        let prev_updated = self.snapshot.updated_at_ms;
        let prev_cover = self.snapshot.cover_data_url.clone();

        let status = if msg.available {
            MusicPlaybackStatus::from_worker_str(&msg.status)
        } else {
            MusicPlaybackStatus::Idle
        };
        let (source, source_label) = if msg.available && status != MusicPlaybackStatus::Idle {
            classify_source(&msg.app_id)
        } else {
            (MusicSource::None, String::new())
        };
        let (title, artist, album) = if source != MusicSource::None {
            normalize_track_metadata(source, &msg.title, &msg.artist, &msg.album)
        } else {
            (String::new(), String::new(), String::new())
        };

        let updated_at_ms = if msg.updated_at_ms > 0 {
            msg.updated_at_ms
        } else {
            epoch_millis_now()
        };
        let duration_ms = if source != MusicSource::None {
            msg.duration_ms
        } else {
            0
        };
        let position_ms = if source != MusicSource::None {
            if duration_ms > 0 {
                msg.position_ms.min(duration_ms)
            } else {
                msg.position_ms
            }
        } else {
            0
        };

        let new_track_key = if source != MusicSource::None && !title.is_empty() {
            canonical_track_key(&artist, &title)
        } else {
            String::new()
        };
        let track_changed = new_track_key != self.track_key;

        let valid_incoming_cover = msg
            .cover_data_url
            .filter(|u| is_valid_cover_data_url(u));

        let next_cover = if source == MusicSource::None || new_track_key.is_empty() {
            None
        } else if msg.cover_changed {
            valid_incoming_cover
        } else if track_changed {
            None
        } else {
            self.snapshot.cover_data_url.clone()
        };

        let mut lyrics_job: Option<LyricsJob> = None;
        if track_changed {
            self.generation = self.generation.wrapping_add(1);
            self.track_key = new_track_key.clone();
            self.snapshot.synced_lyrics.clear();
            self.snapshot.plain_lyrics.clear();
            if new_track_key.is_empty() {
                self.snapshot.lyrics_status = LyricsStatus::Idle;
            } else {
                self.snapshot.lyrics_status = LyricsStatus::Loading;
                lyrics_job = Some(LyricsJob {
                    generation: self.generation,
                    artist: artist.clone(),
                    title: title.clone(),
                    album: album.clone(),
                    duration_ms,
                    game_dir: game_dir.to_path_buf(),
                    force_refresh: false,
                });
            }
        }

        self.snapshot.available = msg.available;
        self.snapshot.playing = status == MusicPlaybackStatus::Playing && source != MusicSource::None;
        self.snapshot.status = if source == MusicSource::None {
            MusicPlaybackStatus::Idle
        } else {
            status
        };
        self.snapshot.source = source;
        self.snapshot.source_label = source_label;
        self.snapshot.title = title;
        self.snapshot.artist = artist;
        self.snapshot.album = album;
        self.snapshot.position_ms = position_ms;
        self.snapshot.duration_ms = duration_ms;
        self.snapshot.updated_at_ms = updated_at_ms;
        self.snapshot.cover_data_url = next_cover;

        let structural_change = !self.has_emitted
            || track_changed
            || msg.forced_poll
            || prev_available != self.snapshot.available
            || prev_status != self.snapshot.status
            || prev_source != self.snapshot.source
            || prev_title != self.snapshot.title
            || prev_artist != self.snapshot.artist
            || prev_album != self.snapshot.album
            || prev_duration != self.snapshot.duration_ms
            || prev_cover != self.snapshot.cover_data_url;

        let position_change = if self.snapshot.playing {
            let elapsed_ms = updated_at_ms.saturating_sub(prev_updated);
            let expected_pos = prev_position.saturating_add(elapsed_ms);
            let drift = position_ms.abs_diff(expected_pos);
            drift >= 1_000 || self.last_emit.elapsed() >= Duration::from_millis(1_900)
        } else {
            position_ms.abs_diff(prev_position) >= 250
        };

        let emit = if structural_change || position_change {
            self.has_emitted = true;
            self.last_emit = Instant::now();
            Some(self.snapshot.clone())
        } else {
            None
        };

        (emit, lyrics_job)
    }

    fn apply_lyrics_result(
        &mut self,
        generation: u64,
        parsed: ParsedLyrics,
    ) -> Option<MusicStateSnapshot> {
        if !self.snapshot.enabled || self.generation != generation {
            return None;
        }
        self.snapshot.lyrics_status = parsed.status;
        self.snapshot.synced_lyrics = parsed.synced_lyrics;
        self.snapshot.plain_lyrics = parsed.plain_lyrics;
        self.has_emitted = true;
        self.last_emit = Instant::now();
        Some(self.snapshot.clone())
    }
}

#[cfg(target_os = "windows")]
struct SmtcWorkerHandle {
    stop_flag: Arc<AtomicBool>,
    stdin: Arc<Mutex<Option<std::process::ChildStdin>>>,
    child: Arc<Mutex<Option<std::process::Child>>>,
}

#[cfg(target_os = "windows")]
impl SmtcWorkerHandle {
    fn send_line(&self, line: &str) {
        use std::io::Write;
        if let Ok(mut guard) = self.stdin.lock() {
            if let Some(ref mut stdin) = *guard {
                let _ = stdin.write_all(line.as_bytes());
                let _ = stdin.write_all(b"\n");
                let _ = stdin.flush();
            }
        }
    }

    fn stop(&self) {
        self.stop_flag.store(true, Ordering::Release);
        self.send_line("quit");
        if let Ok(mut guard) = self.stdin.lock() {
            let _ = guard.take();
        }
        if let Ok(mut child_guard) = self.child.lock() {
            if let Some(ref mut child) = *child_guard {
                let mut exited = false;
                for _ in 0..6 {
                    if matches!(child.try_wait(), Ok(Some(_))) {
                        exited = true;
                        break;
                    }
                    std::thread::sleep(Duration::from_millis(40));
                }
                if !exited {
                    let _ = child.kill();
                    let _ = child.wait();
                }
            }
            let _ = child_guard.take();
        }
    }
}

/// Contrôleur non-bloquant du module Musique (cycle de vie du worker SMTC + worker paroles LRCLIB).
pub struct MusicBridge {
    shared: Arc<Mutex<SharedMusicState>>,
    game_dir: Arc<Mutex<PathBuf>>,
    now_playing_io_lock: Arc<Mutex<()>>,
    proxy: EventLoopProxy<AppEvent>,
    lyrics_tx: Mutex<Option<mpsc::Sender<LyricsJob>>>,
    #[cfg(target_os = "windows")]
    worker: Mutex<Option<SmtcWorkerHandle>>,
    background_mode: Arc<AtomicBool>,
    stopped: AtomicBool,
}

impl MusicBridge {
    /// Crée un `MusicBridge` paresseux (ne lance aucun processus enfant avant `start_if_enabled` ou `set_enabled(true)`).
    pub fn new(proxy: EventLoopProxy<AppEvent>, game_dir: PathBuf, enabled: bool) -> Self {
        Self {
            shared: Arc::new(Mutex::new(SharedMusicState::new(enabled))),
            game_dir: Arc::new(Mutex::new(game_dir)),
            now_playing_io_lock: Arc::new(Mutex::new(())),
            proxy,
            lyrics_tx: Mutex::new(None),
            #[cfg(target_os = "windows")]
            worker: Mutex::new(None),
            background_mode: Arc::new(AtomicBool::new(false)),
            stopped: AtomicBool::new(false),
        }
    }

    /// Démarre paresseusement les workers si le module musique est activé.
    pub fn start_if_enabled(&self) {
        let enabled = self
            .shared
            .lock()
            .map(|s| s.snapshot.enabled)
            .unwrap_or(false);
        if enabled {
            self.stopped.store(false, Ordering::Release);
            self.ensure_started();
        }
        persist_latest_now_playing(&self.shared, &self.game_dir, &self.now_playing_io_lock);
    }

    /// Met à jour le dossier de jeu actif utilisé pour `<game_dir>/cache/lyrics/` et `<game_dir>/cache/now_playing.json`.
    pub fn set_game_dir(&self, game_dir: PathBuf) {
        let prev_dir = {
            let mut g = self.game_dir.lock().unwrap_or_else(|e| e.into_inner());
            if *g == game_dir {
                return;
            }
            std::mem::replace(&mut *g, game_dir)
        };
        if now_playing_path(&prev_dir).is_file() {
            let idle = MusicStateSnapshot::idle(false, cfg!(target_os = "windows"));
            let _io_guard = self
                .now_playing_io_lock
                .lock()
                .unwrap_or_else(|e| e.into_inner());
            let _ = write_now_playing_atomic(&prev_dir, &idle);
        }
        persist_latest_now_playing(&self.shared, &self.game_dir, &self.now_playing_io_lock);
    }

    /// Active ou désactive le module musique à chaud (arrêt propre du worker PowerShell si désactivé).
    pub fn set_enabled(&self, enabled: bool) -> MusicStateSnapshot {
        if !enabled {
            self.stop_workers();
            let snap = MusicStateSnapshot::idle(false, cfg!(target_os = "windows"));
            if let Ok(mut state) = self.shared.lock() {
                state.generation = state.generation.wrapping_add(1);
                state.track_key.clear();
                state.has_emitted = true;
                state.last_emit = Instant::now();
                state.snapshot = snap.clone();
            }
            persist_latest_now_playing(&self.shared, &self.game_dir, &self.now_playing_io_lock);
            return snap;
        }

        self.stopped.store(false, Ordering::Release);
        let snap = {
            let mut state = self.shared.lock().unwrap_or_else(|e| e.into_inner());
            if !state.snapshot.enabled {
                state.generation = state.generation.wrapping_add(1);
                state.track_key.clear();
                state.has_emitted = false;
                state.snapshot = MusicStateSnapshot::idle(true, cfg!(target_os = "windows"));
            }
            state.snapshot.clone()
        };
        persist_latest_now_playing(&self.shared, &self.game_dir, &self.now_playing_io_lock);
        self.ensure_started();
        snap
    }

    /// Réduit la fréquence de scrutation SMTC lorsque le launcher est masqué dans le System Tray.
    pub fn set_background_mode(&self, background: bool) {
        self.background_mode.store(background, Ordering::Release);
        #[cfg(target_os = "windows")]
        if let Ok(guard) = self.worker.lock() {
            if let Some(ref handle) = *guard {
                handle.send_line(if background {
                    "mode background"
                } else {
                    "mode active"
                });
            }
        }
    }

    /// Force une lecture fraîche immédiate auprès du worker SMTC (non-bloquant).
    pub fn request_poll(&self) {
        #[cfg(target_os = "windows")]
        if let Ok(guard) = self.worker.lock() {
            if let Some(ref handle) = *guard {
                handle.send_line("poll");
            }
        }
    }

    /// Retourne l'instantané courant sans bloquer.
    pub fn current_snapshot(&self) -> MusicStateSnapshot {
        self.shared
            .lock()
            .map(|s| s.snapshot.clone())
            .unwrap_or_else(|e| e.into_inner().snapshot.clone())
    }

    /// Exécute une action média (`play_pause`, `next`, `previous`) ou force un rafraîchissement des paroles.
    pub fn send_control(&self, action: MusicControlAction) {
        let enabled = self
            .shared
            .lock()
            .map(|s| s.snapshot.enabled)
            .unwrap_or(false);
        if !enabled {
            return;
        }

        match action {
            MusicControlAction::RefreshLyrics => {
                let job_and_snap = {
                    let mut state = self.shared.lock().unwrap_or_else(|e| e.into_inner());
                    if state.snapshot.title.trim().is_empty()
                        || state.snapshot.source == MusicSource::None
                    {
                        None
                    } else {
                        state.generation = state.generation.wrapping_add(1);
                        state.snapshot.lyrics_status = LyricsStatus::Loading;
                        state.snapshot.synced_lyrics.clear();
                        state.snapshot.plain_lyrics.clear();
                        state.has_emitted = true;
                        state.last_emit = Instant::now();
                        let dir = self
                            .game_dir
                            .lock()
                            .map(|g| g.clone())
                            .unwrap_or_else(|e| e.into_inner().clone());
                        Some((
                            state.snapshot.clone(),
                            LyricsJob {
                                generation: state.generation,
                                artist: state.snapshot.artist.clone(),
                                title: state.snapshot.title.clone(),
                                album: state.snapshot.album.clone(),
                                duration_ms: state.snapshot.duration_ms,
                                game_dir: dir,
                                force_refresh: true,
                            },
                        ))
                    }
                };
                if let Some((snap, job)) = job_and_snap {
                    persist_latest_now_playing(
                        &self.shared,
                        &self.game_dir,
                        &self.now_playing_io_lock,
                    );
                    let _ = self.proxy.send_event(AppEvent::MusicStateChanged(snap));
                    self.dispatch_lyrics_job(job);
                }
            }
            MusicControlAction::PlayPause
            | MusicControlAction::Next
            | MusicControlAction::Previous => {
                #[cfg(target_os = "windows")]
                if let Some(cmd) = action.as_worker_command() {
                    if let Ok(guard) = self.worker.lock() {
                        if let Some(ref handle) = *guard {
                            handle.send_line(cmd);
                        }
                    }
                }
            }
        }
    }

    /// Arrête proprement le worker SMTC et le thread paroles (idempotent, appelé au shutdown et au `Drop`)
    /// et réinitialise proprement `<game_dir>/cache/now_playing.json` en `playing: false, status: "idle"`.
    pub fn shutdown(&self) {
        self.stop_workers();
        let idle = MusicStateSnapshot::idle(false, cfg!(target_os = "windows"));
        if let Ok(mut state) = self.shared.lock() {
            state.generation = state.generation.wrapping_add(1);
            state.track_key.clear();
            state.has_emitted = true;
            state.last_emit = Instant::now();
            state.snapshot = idle;
        }
        if !self.stopped.swap(true, Ordering::AcqRel) {
            persist_latest_now_playing(&self.shared, &self.game_dir, &self.now_playing_io_lock);
        }
    }

    fn stop_workers(&self) {
        #[cfg(target_os = "windows")]
        if let Ok(mut guard) = self.worker.lock() {
            if let Some(handle) = guard.take() {
                handle.stop();
            }
        }
        if let Ok(mut guard) = self.lyrics_tx.lock() {
            let _ = guard.take();
        }
    }

    fn ensure_lyrics_worker(&self) -> Option<mpsc::Sender<LyricsJob>> {
        let mut guard = self.lyrics_tx.lock().ok()?;
        if let Some(ref tx) = *guard {
            return Some(tx.clone());
        }
        let (tx, rx) = mpsc::channel::<LyricsJob>();
        let shared = Arc::clone(&self.shared);
        let game_dir = Arc::clone(&self.game_dir);
        let now_playing_io_lock = Arc::clone(&self.now_playing_io_lock);
        let proxy = self.proxy.clone();
        std::thread::spawn(move || {
            run_lyrics_worker_loop(rx, shared, game_dir, now_playing_io_lock, proxy)
        });
        *guard = Some(tx.clone());
        Some(tx)
    }

    fn dispatch_lyrics_job(&self, job: LyricsJob) {
        if let Some(tx) = self.ensure_lyrics_worker() {
            let _ = tx.send(job);
        }
    }

    #[cfg(not(target_os = "windows"))]
    fn ensure_started(&self) {
        let snap = MusicStateSnapshot::idle(true, false);
        if let Ok(mut state) = self.shared.lock() {
            state.snapshot = snap.clone();
            state.has_emitted = true;
        }
        persist_latest_now_playing(&self.shared, &self.game_dir, &self.now_playing_io_lock);
        let _ = self.proxy.send_event(AppEvent::MusicStateChanged(snap));
    }

    #[cfg(target_os = "windows")]
    fn ensure_started(&self) {
        let Some(lyrics_tx) = self.ensure_lyrics_worker() else {
            return;
        };
        let mut guard = self.worker.lock().unwrap_or_else(|e| e.into_inner());
        if guard.is_some() {
            return;
        }

        let stop_flag = Arc::new(AtomicBool::new(false));
        let stdin_arc: Arc<Mutex<Option<std::process::ChildStdin>>> = Arc::new(Mutex::new(None));
        let child_arc: Arc<Mutex<Option<std::process::Child>>> = Arc::new(Mutex::new(None));

        let handle = SmtcWorkerHandle {
            stop_flag: Arc::clone(&stop_flag),
            stdin: Arc::clone(&stdin_arc),
            child: Arc::clone(&child_arc),
        };
        *guard = Some(handle);
        drop(guard);

        let shared = Arc::clone(&self.shared);
        let game_dir = Arc::clone(&self.game_dir);
        let now_playing_io_lock = Arc::clone(&self.now_playing_io_lock);
        let proxy = self.proxy.clone();
        let background_mode = Arc::clone(&self.background_mode);

        std::thread::spawn(move || {
            run_windows_smtc_supervisor(
                stop_flag,
                stdin_arc,
                child_arc,
                shared,
                game_dir,
                now_playing_io_lock,
                lyrics_tx,
                proxy,
                background_mode,
            );
        });
    }
}

impl Drop for MusicBridge {
    fn drop(&mut self) {
        self.shutdown();
    }
}

fn run_lyrics_worker_loop(
    rx: mpsc::Receiver<LyricsJob>,
    shared: Arc<Mutex<SharedMusicState>>,
    game_dir: Arc<Mutex<PathBuf>>,
    now_playing_io_lock: Arc<Mutex<()>>,
    proxy: EventLoopProxy<AppEvent>,
) {
    while let Ok(mut job) = rx.recv() {
        // Ne traiter que la requête la plus récente en cas de changement rapide de pistes
        while let Ok(newer) = rx.try_recv() {
            job = newer;
        }

        let still_current = shared
            .lock()
            .map(|s| s.snapshot.enabled && s.generation == job.generation)
            .unwrap_or(false);
        if !still_current {
            continue;
        }

        let now_secs = epoch_secs_now();
        let resolved = if !job.force_refresh {
            if let Some(cached) =
                load_cached_lyrics(&job.game_dir, &job.artist, &job.title, now_secs)
            {
                Ok(cached)
            } else {
                let fetched = fetch_lyrics_from_lrclib(
                    &job.artist,
                    &job.title,
                    &job.album,
                    job.duration_ms,
                );
                if let Ok(ref parsed) = fetched {
                    let _ = save_cached_lyrics(
                        &job.game_dir,
                        &job.artist,
                        &job.title,
                        parsed,
                        epoch_secs_now(),
                    );
                }
                fetched
            }
        } else {
            let fetched =
                fetch_lyrics_from_lrclib(&job.artist, &job.title, &job.album, job.duration_ms);
            if let Ok(ref parsed) = fetched {
                let _ = save_cached_lyrics(
                    &job.game_dir,
                    &job.artist,
                    &job.title,
                    parsed,
                    epoch_secs_now(),
                );
            }
            fetched
        };

        let parsed = resolved.unwrap_or_else(|_| ParsedLyrics::not_found());
        let maybe_snap = shared
            .lock()
            .ok()
            .and_then(|mut state| state.apply_lyrics_result(job.generation, parsed));
        if let Some(snap) = maybe_snap {
            persist_latest_now_playing(&shared, &game_dir, &now_playing_io_lock);
            let _ = proxy.send_event(AppEvent::MusicStateChanged(snap));
        }
    }
}

#[cfg(target_os = "windows")]
fn read_line_bounded<R: std::io::BufRead>(
    reader: &mut R,
    buf: &mut Vec<u8>,
    max_bytes: usize,
) -> std::io::Result<Option<bool>> {
    buf.clear();
    let mut overflowed = false;
    loop {
        let available = reader.fill_buf()?;
        if available.is_empty() {
            return if buf.is_empty() && !overflowed {
                Ok(None)
            } else {
                Ok(Some(!overflowed))
            };
        }
        if let Some(nl_pos) = available.iter().position(|&b| b == b'\n') {
            let to_consume = nl_pos + 1;
            if !overflowed && buf.len().saturating_add(to_consume) <= max_bytes {
                buf.extend_from_slice(&available[..to_consume]);
            } else {
                overflowed = true;
            }
            reader.consume(to_consume);
            return Ok(Some(!overflowed));
        }
        let len = available.len();
        if !overflowed && buf.len().saturating_add(len) <= max_bytes {
            buf.extend_from_slice(available);
        } else {
            overflowed = true;
        }
        reader.consume(len);
    }
}

#[cfg(target_os = "windows")]
#[allow(clippy::too_many_arguments)]
fn run_windows_smtc_supervisor(
    stop_flag: Arc<AtomicBool>,
    stdin_arc: Arc<Mutex<Option<std::process::ChildStdin>>>,
    child_arc: Arc<Mutex<Option<std::process::Child>>>,
    shared: Arc<Mutex<SharedMusicState>>,
    game_dir: Arc<Mutex<PathBuf>>,
    now_playing_io_lock: Arc<Mutex<()>>,
    lyrics_tx: mpsc::Sender<LyricsJob>,
    proxy: EventLoopProxy<AppEvent>,
    background_mode: Arc<AtomicBool>,
) {
    use std::io::{BufReader, Write};
    use std::os::windows::process::CommandExt;
    use std::process::{Command, Stdio};

    const MAX_WORKER_LINE_BYTES: usize = 512 * 1024;
    const BACKOFF_SECS: &[u64] = &[3, 6, 15];

    let ps_exe = crate::platform::windows_system_exe(r"System32\WindowsPowerShell\v1.0\powershell.exe");
    let encoded_cmd = encode_powershell_utf16le_base64(SMTC_WORKER_SCRIPT);
    let mut retries = 0usize;

    while !stop_flag.load(Ordering::Acquire) {
        let mut cmd = Command::new(&ps_exe);
        cmd.args([
            "-NoProfile",
            "-NonInteractive",
            "-NoLogo",
            "-ExecutionPolicy",
            "Bypass",
            "-EncodedCommand",
            &encoded_cmd,
        ])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .creation_flags(crate::platform::CREATE_NO_WINDOW);

        let Ok(mut child) = cmd.spawn() else {
            let unavailable = {
                let mut state = shared.lock().unwrap_or_else(|e| e.into_inner());
                state.snapshot = MusicStateSnapshot::idle(state.snapshot.enabled, false);
                state.has_emitted = true;
                state.snapshot.clone()
            };
            persist_latest_now_playing(&shared, &game_dir, &now_playing_io_lock);
            let _ = proxy.send_event(AppEvent::MusicStateChanged(unavailable));
            return;
        };

        let Some(mut child_stdin) = child.stdin.take() else {
            let _ = child.kill();
            let _ = child.wait();
            return;
        };
        let Some(child_stdout) = child.stdout.take() else {
            let _ = child.kill();
            let _ = child.wait();
            return;
        };

        if background_mode.load(Ordering::Acquire) {
            let _ = child_stdin.write_all(b"mode background\n");
            let _ = child_stdin.flush();
        }

        if let Ok(mut g) = stdin_arc.lock() {
            *g = Some(child_stdin);
        }
        if let Ok(mut g) = child_arc.lock() {
            *g = Some(child);
        }

        let mut reader = BufReader::new(child_stdout);
        let mut line_buf = Vec::with_capacity(4096);
        let mut received_valid_message = false;

        loop {
            if stop_flag.load(Ordering::Acquire) {
                break;
            }
            match read_line_bounded(&mut reader, &mut line_buf, MAX_WORKER_LINE_BYTES) {
                Ok(Some(true)) => {
                    let text = String::from_utf8_lossy(&line_buf);
                    let trimmed = text.trim().trim_start_matches('\u{FEFF}');
                    if trimmed.is_empty() {
                        continue;
                    }
                    if let Ok(msg) = serde_json::from_str::<SmtcWorkerMessage>(trimmed) {
                        received_valid_message = true;
                        let dir = game_dir
                            .lock()
                            .map(|g| g.clone())
                            .unwrap_or_else(|e| e.into_inner().clone());
                        let (emit_snap, lyrics_job) = {
                            let mut state = shared.lock().unwrap_or_else(|e| e.into_inner());
                            state.apply_worker_message(msg, &dir)
                        };
                        if let Some(snap) = emit_snap {
                            persist_latest_now_playing(&shared, &game_dir, &now_playing_io_lock);
                            let _ = proxy.send_event(AppEvent::MusicStateChanged(snap));
                        }
                        if let Some(job) = lyrics_job {
                            let _ = lyrics_tx.send(job);
                        }
                    }
                }
                Ok(Some(false)) => {
                    // Ligne dépassant 512 Ko ignorée sans allouer
                    continue;
                }
                Ok(None) | Err(_) => break,
            }
        }

        // Nettoyage de la session terminée
        if let Ok(mut g) = stdin_arc.lock() {
            let _ = g.take();
        }
        let exit_code = if let Ok(mut g) = child_arc.lock() {
            g.take().and_then(|mut c| c.wait().ok()).and_then(|s| s.code())
        } else {
            None
        };

        if stop_flag.load(Ordering::Acquire) {
            return;
        }
        // Code 2 = API WinRT SMTC indisponible sur cet OS -> ne pas boucler inutilement
        if exit_code == Some(2) {
            return;
        }
        if received_valid_message {
            retries = 0;
        }
        let Some(&delay_secs) = BACKOFF_SECS.get(retries) else {
            let unavailable = {
                let mut state = shared.lock().unwrap_or_else(|e| e.into_inner());
                state.snapshot = MusicStateSnapshot::idle(state.snapshot.enabled, false);
                state.has_emitted = true;
                state.snapshot.clone()
            };
            persist_latest_now_playing(&shared, &game_dir, &now_playing_io_lock);
            let _ = proxy.send_event(AppEvent::MusicStateChanged(unavailable));
            return;
        };
        retries += 1;

        for _ in 0..(delay_secs * 10) {
            if stop_flag.load(Ordering::Acquire) {
                return;
            }
            std::thread::sleep(Duration::from_millis(100));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_parse_lrc_centiseconds_millis_multi_timestamps_empty_and_sort() {
        let raw = "\
[ar:Daft Punk]
[ti:One More Time]
[offset:0]

[00:12.45]Line centiseconds
[00:05.123]Earlier milliseconds line
[00:20.5]Single fraction digit
[00:30]Whole seconds only
[00:45.00]
[00:46.00]   
[00:15.00][01:04.50]Repeated chorus line
[00:50:25]Colon subsecond format
Not a timestamp line
";

        let parsed = parse_lrc(raw);
        assert_eq!(
            parsed,
            vec![
                LyricLine {
                    time_ms: 5_123,
                    text: "Earlier milliseconds line".to_owned(),
                },
                LyricLine {
                    time_ms: 12_450,
                    text: "Line centiseconds".to_owned(),
                },
                LyricLine {
                    time_ms: 15_000,
                    text: "Repeated chorus line".to_owned(),
                },
                LyricLine {
                    time_ms: 20_500,
                    text: "Single fraction digit".to_owned(),
                },
                LyricLine {
                    time_ms: 30_000,
                    text: "Whole seconds only".to_owned(),
                },
                LyricLine {
                    time_ms: 50_250,
                    text: "Colon subsecond format".to_owned(),
                },
                LyricLine {
                    time_ms: 64_500,
                    text: "Repeated chorus line".to_owned(),
                },
            ]
        );
    }

    #[test]
    fn test_classify_source_spotify_apple_music_and_others() {
        assert_eq!(
            classify_source("Spotify.exe"),
            (MusicSource::Spotify, "Spotify".to_owned())
        );
        assert_eq!(
            classify_source("SpotifyAB.SpotifyMusic_zpdnekdrzrea0!Spotify"),
            (MusicSource::Spotify, "Spotify".to_owned())
        );
        assert_eq!(
            classify_source("AppleInc.AppleMusicWin_nzyj5cx40ttqa!App"),
            (MusicSource::AppleMusic, "Apple Music".to_owned())
        );
        assert_eq!(
            classify_source("com.apple.music.client"),
            (MusicSource::AppleMusic, "Apple Music".to_owned())
        );
        assert_eq!(
            classify_source("iTunes.exe"),
            (MusicSource::AppleMusic, "Apple Music".to_owned())
        );
        assert_eq!(
            classify_source("chrome.exe"),
            (MusicSource::Other, "Chrome".to_owned())
        );
        assert_eq!(classify_source("   "), (MusicSource::None, String::new()));

        // Apple Music "Artist — Album" split when AlbumTitle is blank
        let (t, a, alb) = normalize_track_metadata(
            MusicSource::AppleMusic,
            "Blinding Lights",
            "The Weeknd \u{2014} After Hours",
            "",
        );
        assert_eq!(t, "Blinding Lights");
        assert_eq!(a, "The Weeknd");
        assert_eq!(alb, "After Hours");
    }

    #[test]
    fn test_select_preferred_session_priority() {
        // 1. Playing Spotify beats Playing Chrome
        let list1 = vec![
            SessionCandidate {
                app_id: "chrome.exe".to_owned(),
                status: MusicPlaybackStatus::Playing,
                is_current: true,
            },
            SessionCandidate {
                app_id: "Spotify.exe".to_owned(),
                status: MusicPlaybackStatus::Playing,
                is_current: false,
            },
        ];
        assert_eq!(select_preferred_session_index(&list1), Some(1));

        // 2. Playing Apple Music beats Paused Spotify
        let list2 = vec![
            SessionCandidate {
                app_id: "Spotify.exe".to_owned(),
                status: MusicPlaybackStatus::Paused,
                is_current: true,
            },
            SessionCandidate {
                app_id: "AppleInc.AppleMusicWin_nzyj5cx40ttqa!App".to_owned(),
                status: MusicPlaybackStatus::Playing,
                is_current: false,
            },
        ];
        assert_eq!(select_preferred_session_index(&list2), Some(1));

        // 3. Paused Spotify beats Playing browser tab
        let list3 = vec![
            SessionCandidate {
                app_id: "msedge.exe".to_owned(),
                status: MusicPlaybackStatus::Playing,
                is_current: true,
            },
            SessionCandidate {
                app_id: "SpotifyAB.SpotifyMusic_zpdnekdrzrea0!Spotify".to_owned(),
                status: MusicPlaybackStatus::Paused,
                is_current: false,
            },
        ];
        assert_eq!(select_preferred_session_index(&list3), Some(1));

        // 4. Fallback to other app only if playing; paused non-music app stays idle
        let list4 = vec![SessionCandidate {
            app_id: "chrome.exe".to_owned(),
            status: MusicPlaybackStatus::Playing,
            is_current: true,
        }];
        assert_eq!(select_preferred_session_index(&list4), Some(0));

        let list5 = vec![SessionCandidate {
            app_id: "chrome.exe".to_owned(),
            status: MusicPlaybackStatus::Paused,
            is_current: true,
        }];
        assert_eq!(select_preferred_session_index(&list5), None);
    }

    #[test]
    fn test_parse_lrclib_json_synced_plain_instrumental_and_search() {
        let synced_json = br#"{
            "trackName": "Instant Crush",
            "artistName": "Daft Punk",
            "duration": 337.0,
            "instrumental": false,
            "plainLyrics": "I didn't want to be the one to forget\nI thought of everything I'd never regret",
            "syncedLyrics": "[00:18.20] I didn't want to be the one to forget\n[00:22.45] I thought of everything I'd never regret"
        }"#;
        let synced = parse_lrclib_track_json(synced_json).unwrap();
        assert_eq!(synced.status, LyricsStatus::Synced);
        assert_eq!(synced.synced_lyrics.len(), 2);
        assert_eq!(synced.synced_lyrics[0].time_ms, 18_200);
        assert!(synced.plain_lyrics.contains("never regret"));

        let plain_json = br#"{
            "trackName": "Demo",
            "artistName": "Artist",
            "instrumental": false,
            "plainLyrics": "Only plain text\nSecond line",
            "syncedLyrics": null
        }"#;
        let plain = parse_lrclib_track_json(plain_json).unwrap();
        assert_eq!(plain.status, LyricsStatus::Plain);
        assert!(plain.synced_lyrics.is_empty());
        assert_eq!(plain.plain_lyrics, "Only plain text\nSecond line");

        let inst_json = br#"{
            "trackName": "Veridis Quo",
            "artistName": "Daft Punk",
            "instrumental": true,
            "plainLyrics": null,
            "syncedLyrics": null
        }"#;
        let inst = parse_lrclib_track_json(inst_json).unwrap();
        assert_eq!(inst.status, LyricsStatus::Instrumental);
        assert!(inst.synced_lyrics.is_empty());
        assert!(inst.plain_lyrics.is_empty());

        let search_json = br#"[
            {
                "trackName": "Starboy",
                "artistName": "The Weeknd",
                "duration": 230.0,
                "instrumental": false,
                "plainLyrics": "Plain only",
                "syncedLyrics": null
            },
            {
                "trackName": "Starboy",
                "artistName": "The Weeknd",
                "duration": 230.0,
                "instrumental": false,
                "plainLyrics": "I'm tryna put you in the worst mood",
                "syncedLyrics": "[00:10.50] I'm tryna put you in the worst mood"
            }
        ]"#;
        let best = parse_lrclib_search_json(search_json, "The Weeknd", "Starboy", 230_000)
            .unwrap()
            .unwrap();
        assert_eq!(best.status, LyricsStatus::Synced);
        assert_eq!(best.synced_lyrics[0].time_ms, 10_500);
    }

    #[test]
    fn test_lyrics_disk_cache_roundtrip_ttl_and_collision_guard() {
        let tmp = std::env::temp_dir().join(format!(
            "mashclient_music_cache_test_{}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();

        let parsed = ParsedLyrics {
            status: LyricsStatus::Synced,
            synced_lyrics: vec![LyricLine {
                time_ms: 12_450,
                text: "Around the world".to_owned(),
            }],
            plain_lyrics: "Around the world".to_owned(),
        };

        let now = 1_750_000_000u64;
        save_cached_lyrics(&tmp, "Daft Punk", "Around the World", &parsed, now).unwrap();

        let cache_file = lyrics_cache_path(&tmp, "Daft Punk", "Around the World");
        assert!(cache_file.is_file());
        assert_eq!(
            cache_file.parent().unwrap().file_name().unwrap(),
            "lyrics"
        );

        // Fresh hit (case/whitespace insensitive)
        let loaded = load_cached_lyrics(&tmp, "  daft punk ", "AROUND THE WORLD", now + 3600)
            .expect("cache hit expected");
        assert_eq!(loaded, parsed);

        // Expired after 30 days + 1 second
        assert!(load_cached_lyrics(
            &tmp,
            "Daft Punk",
            "Around the World",
            now + LYRICS_CACHE_TTL_SECS + 1
        )
        .is_none());

        // URLs built for LRCLIB strictly pass `is_allowed_lyrics_url`
        let get_url = build_lrclib_get_url("Daft Punk", "Around the World", "Homework", 429_000);
        assert!(is_allowed_lyrics_url(&get_url));
        assert!(get_url.contains("duration=429"));

        let search_url = build_lrclib_search_url("Daft Punk", "Around the World");
        assert!(is_allowed_lyrics_url(&search_url));

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_cover_data_url_validation_and_state_snapshot_json_contract() {
        assert!(is_valid_cover_data_url("data:image/png;base64,iVBORw0KGgo="));
        assert!(is_valid_cover_data_url("data:image/jpeg;base64,/9j/4AAQ"));
        assert!(is_valid_cover_data_url("data:image/webp;base64,UklGRg=="));
        assert!(!is_valid_cover_data_url("data:image/svg+xml;base64,PHN2Zz4="));
        assert!(!is_valid_cover_data_url("https://evil.example/cover.png"));
        assert!(!is_valid_cover_data_url("data:image/png;base64,AAA');alert(1)//"));

        let snap = MusicStateSnapshot {
            enabled: true,
            available: true,
            playing: true,
            status: MusicPlaybackStatus::Playing,
            source: MusicSource::Spotify,
            source_label: "Spotify".to_owned(),
            title: "Song Title".to_owned(),
            artist: "Artist Name".to_owned(),
            album: "Album Name".to_owned(),
            position_ms: 42_500,
            duration_ms: 198_000,
            updated_at_ms: 1_735_570_000_000,
            cover_data_url: Some("data:image/png;base64,iVBORw0KGgo=".to_owned()),
            lyrics_status: LyricsStatus::Synced,
            synced_lyrics: vec![LyricLine {
                time_ms: 12_450,
                text: "Line 1".to_owned(),
            }],
            plain_lyrics: "Line 1\nLine 2".to_owned(),
        };
        let v = serde_json::to_value(&snap).unwrap();
        assert_eq!(v["enabled"], true);
        assert_eq!(v["available"], true);
        assert_eq!(v["playing"], true);
        assert_eq!(v["status"], "playing");
        assert_eq!(v["source"], "spotify");
        assert_eq!(v["source_label"], "Spotify");
        assert_eq!(v["lyrics_status"], "synced");
        assert_eq!(v["synced_lyrics"][0]["time_ms"], 12_450);
        assert_eq!(v["synced_lyrics"][0]["text"], "Line 1");
        assert_eq!(v["plain_lyrics"], "Line 1\nLine 2");

        // PowerShell UTF-16LE base64 helper sanity check ("Hi" -> 0x48,0x00,0x69,0x00 -> "SABpAA==")
        assert_eq!(encode_powershell_utf16le_base64("Hi"), "SABpAA==");
    }

    #[test]
    fn test_shared_state_track_change_generation_guard_and_stale_lyrics_rejection() {
        let mut st = SharedMusicState::new(true);
        let dir = PathBuf::from(".");

        let (emit1, job1) = st.apply_worker_message(
            SmtcWorkerMessage {
                available: true,
                status: "playing".to_owned(),
                app_id: "Spotify.exe".to_owned(),
                title: "Song A".to_owned(),
                artist: "Artist A".to_owned(),
                album: "Album A".to_owned(),
                position_ms: 1000,
                duration_ms: 200_000,
                updated_at_ms: 10_000,
                cover_changed: true,
                cover_data_url: Some("data:image/jpeg;base64,/9j/4AAQ".to_owned()),
                forced_poll: true,
            },
            &dir,
        );
        let s1 = emit1.expect("first track should emit immediately");
        assert_eq!(s1.lyrics_status, LyricsStatus::Loading);
        assert_eq!(s1.source, MusicSource::Spotify);
        let j1 = job1.expect("first track should enqueue lyrics job");

        // Skip to Song B before Song A lyrics return
        let (emit2, job2) = st.apply_worker_message(
            SmtcWorkerMessage {
                available: true,
                status: "playing".to_owned(),
                app_id: "AppleInc.AppleMusicWin_abc!App".to_owned(),
                title: "Song B".to_owned(),
                artist: "Artist B".to_owned(),
                album: "Album B".to_owned(),
                position_ms: 0,
                duration_ms: 180_000,
                updated_at_ms: 11_000,
                cover_changed: false,
                cover_data_url: None,
                forced_poll: false,
            },
            &dir,
        );
        let s2 = emit2.expect("second track should emit immediately");
        assert_eq!(s2.source, MusicSource::AppleMusic);
        assert!(s2.cover_data_url.is_none());
        let j2 = job2.expect("second track should enqueue lyrics job");
        assert_ne!(j1.generation, j2.generation);

        // Stale lyrics for Song A must be rejected
        let stale = st.apply_lyrics_result(
            j1.generation,
            ParsedLyrics {
                status: LyricsStatus::Plain,
                synced_lyrics: Vec::new(),
                plain_lyrics: "Stale Song A".to_owned(),
            },
        );
        assert!(stale.is_none());
        assert_eq!(st.snapshot.lyrics_status, LyricsStatus::Loading);

        // Fresh lyrics for Song B must be accepted
        let fresh = st
            .apply_lyrics_result(
                j2.generation,
                ParsedLyrics {
                    status: LyricsStatus::Instrumental,
                    synced_lyrics: Vec::new(),
                    plain_lyrics: String::new(),
                },
            )
            .expect("fresh lyrics should emit");
        assert_eq!(fresh.lyrics_status, LyricsStatus::Instrumental);
    }

    #[test]
    fn test_clean_title_and_primary_artist_fallbacks() {
        assert_eq!(
            clean_track_title_for_search("Starboy (feat. Daft Punk)"),
            "Starboy"
        );
        assert_eq!(
            clean_track_title_for_search("Blinding Lights - Remastered 2020"),
            "Blinding Lights"
        );
        assert_eq!(
            clean_track_title_for_search("Get Lucky [Radio Edit]"),
            "Get Lucky"
        );
        assert_eq!(
            primary_artist_for_search("The Weeknd, Daft Punk"),
            "The Weeknd"
        );
        assert_eq!(
            primary_artist_for_search("Daft Punk & Pharrell Williams"),
            "Daft Punk"
        );
    }

    #[test]
    fn test_now_playing_bridge_atomic_write_omits_cover_and_resets_idle() {
        let tmp = std::env::temp_dir().join(format!(
            "mashclient_now_playing_bridge_test_{}",
            std::process::id()
        ));
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();

        let snap = MusicStateSnapshot {
            enabled: true,
            available: true,
            playing: true,
            status: MusicPlaybackStatus::Playing,
            source: MusicSource::Spotify,
            source_label: "Spotify".to_owned(),
            title: "Track Title".to_owned(),
            artist: "Artist Name".to_owned(),
            album: "Album Name".to_owned(),
            position_ms: 42_500,
            duration_ms: 198_000,
            updated_at_ms: 1_735_570_000_000,
            cover_data_url: Some("data:image/png;base64,iVBORw0KGgo=".to_owned()),
            lyrics_status: LyricsStatus::Synced,
            synced_lyrics: vec![LyricLine {
                time_ms: 12_450,
                text: "Line 1".to_owned(),
            }],
            plain_lyrics: "First line...".to_owned(),
        };

        write_now_playing_atomic(&tmp, &snap).unwrap();
        let bridge_file = now_playing_path(&tmp);
        assert!(is_regular_file(&bridge_file));
        assert_eq!(bridge_file, tmp.join("cache").join("now_playing.json"));

        // Aucun fichier temporaire résiduel dans `<game_dir>/cache/`
        let cache_entries: Vec<_> = std::fs::read_dir(tmp.join("cache"))
            .unwrap()
            .filter_map(Result::ok)
            .map(|e| e.file_name().to_string_lossy().into_owned())
            .collect();
        assert_eq!(cache_entries, vec!["now_playing.json".to_owned()]);

        let raw = std::fs::read_to_string(&bridge_file).unwrap();
        assert!(raw.len() < 5 * 1024, "now_playing.json should stay lightweight");
        let parsed: serde_json::Value = serde_json::from_str(&raw).unwrap();
        let obj = parsed.as_object().unwrap();
        assert_eq!(obj.len(), 14);
        assert!(!obj.contains_key("cover_data_url"));
        assert!(!obj.contains_key("available"));
        assert_eq!(parsed["enabled"], true);
        assert_eq!(parsed["playing"], true);
        assert_eq!(parsed["status"], "playing");
        assert_eq!(parsed["source"], "spotify");
        assert_eq!(parsed["source_label"], "Spotify");
        assert_eq!(parsed["title"], "Track Title");
        assert_eq!(parsed["artist"], "Artist Name");
        assert_eq!(parsed["album"], "Album Name");
        assert_eq!(parsed["position_ms"], 42_500);
        assert_eq!(parsed["duration_ms"], 198_000);
        assert_eq!(parsed["updated_at_ms"], 1_735_570_000_000u64);
        assert_eq!(parsed["lyrics_status"], "synced");
        assert_eq!(parsed["synced_lyrics"][0]["time_ms"], 12_450);
        assert_eq!(parsed["synced_lyrics"][0]["text"], "Line 1");
        assert_eq!(parsed["plain_lyrics"], "First line...");

        // Écriture atomique d'un état idle / désactivé (ex. Drop ou `enabled == false`)
        let shared = Mutex::new(SharedMusicState::new(false));
        let dir_mutex = Mutex::new(tmp.clone());
        let io_lock = Mutex::new(());
        persist_latest_now_playing(&shared, &dir_mutex, &io_lock);

        let idle_raw = std::fs::read_to_string(&bridge_file).unwrap();
        let idle_val: serde_json::Value = serde_json::from_str(&idle_raw).unwrap();
        assert_eq!(idle_val["enabled"], false);
        assert_eq!(idle_val["playing"], false);
        assert_eq!(idle_val["status"], "idle");
        assert_eq!(idle_val["source"], "none");
        assert_eq!(idle_val["synced_lyrics"], serde_json::json!([]));

        // Dossier inexistant : aucun panic et aucune création parasite
        let missing = tmp.join("does_not_exist_dir");
        let missing_mutex = Mutex::new(missing.clone());
        persist_latest_now_playing(&shared, &missing_mutex, &io_lock);
        assert!(!missing.exists());

        #[cfg(target_os = "windows")]
        {
            assert!(SMTC_WORKER_SCRIPT.contains("mode background"));
            assert!(SMTC_WORKER_SCRIPT.contains("$iv = 2000"));
        }

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[cfg(target_os = "windows")]
    #[test]
    fn test_windows_smtc_worker_script_starts_polls_and_exits_cleanly() {
        use std::io::{BufReader, Write};
        use std::os::windows::process::CommandExt;
        use std::process::{Command, Stdio};

        // 1. Bounded line reader handles normal & oversized lines cleanly
        let sample = b"ok1\n12345678901234567890\nok2\n";
        let mut cursor = BufReader::new(&sample[..]);
        let mut buf = Vec::new();
        assert_eq!(read_line_bounded(&mut cursor, &mut buf, 10).unwrap(), Some(true));
        assert_eq!(buf, b"ok1\n");
        assert_eq!(read_line_bounded(&mut cursor, &mut buf, 10).unwrap(), Some(false));
        assert_eq!(read_line_bounded(&mut cursor, &mut buf, 10).unwrap(), Some(true));
        assert_eq!(buf, b"ok2\n");
        assert_eq!(read_line_bounded(&mut cursor, &mut buf, 10).unwrap(), None);

        // 2. Spawn the real embedded SMTC PowerShell worker and verify JSON-lines + clean quit
        let ps_exe = crate::platform::windows_system_exe(
            r"System32\WindowsPowerShell\v1.0\powershell.exe",
        );
        let encoded = encode_powershell_utf16le_base64(SMTC_WORKER_SCRIPT);
        assert!(
            encoded.len() < 26_000,
            "EncodedCommand too long for CreateProcessW: {} chars",
            encoded.len()
        );
        let mut child = Command::new(&ps_exe)
            .args([
                "-NoProfile",
                "-NonInteractive",
                "-NoLogo",
                "-ExecutionPolicy",
                "Bypass",
                "-EncodedCommand",
                &encoded,
            ])
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .creation_flags(crate::platform::CREATE_NO_WINDOW)
            .spawn()
            .expect("spawn powershell SMTC worker");

        let mut stdin = child.stdin.take().expect("worker stdin");
        let stdout = child.stdout.take().expect("worker stdout");
        let mut reader = BufReader::new(stdout);
        let mut line = Vec::new();

        // First emitted line must parse cleanly into SmtcWorkerMessage
        assert_eq!(
            read_line_bounded(&mut reader, &mut line, 512 * 1024).unwrap(),
            Some(true)
        );
        let text1 = String::from_utf8_lossy(&line);
        let msg1: SmtcWorkerMessage = serde_json::from_str(text1.trim().trim_start_matches('\u{FEFF}'))
            .expect("valid initial SMTC JSON line");
        assert!(msg1.updated_at_ms > 0);

        // Send explicit poll + mode switch + quit
        writeln!(stdin, "poll").unwrap();
        stdin.flush().unwrap();
        assert_eq!(
            read_line_bounded(&mut reader, &mut line, 512 * 1024).unwrap(),
            Some(true)
        );
        let text2 = String::from_utf8_lossy(&line);
        let msg2: SmtcWorkerMessage = serde_json::from_str(text2.trim().trim_start_matches('\u{FEFF}'))
            .expect("valid polled SMTC JSON line");
        assert!(msg2.forced_poll);

        writeln!(stdin, "quit").unwrap();
        stdin.flush().unwrap();
        drop(stdin);

        let status = child.wait().expect("worker exit");
        assert!(status.success(), "SMTC worker exited with non-zero status: {status}");
    }
}
