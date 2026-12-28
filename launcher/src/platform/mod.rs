//! Couche d'intégration OS / Windows & Linux unifiée pour MashClient :
//! - Contrats extensibles (`PlatformBackend`, `WindowPlatformBackend`, `SystemPlatformBackend`, `PlatformUiBackend`)
//!   avec façade statique zéro-coût (`NativePlatform` / `native_platform()`) préservant 100 % des fonctions publiques
//! - Constantes processus (`CREATE_NO_WINDOW`, `ABOVE_NORMAL_PRIORITY_CLASS`) & helpers UTF-16 sécurisés
//!   (`encode_wide_null`, `encode_wide_filter`, `encode_path_wide_null`, `copy_utf16_bounded`, `utf16_slice_to_string`)
//! - Résolution sécurisée des exécutables système (`windows_system_exe`, `strip_windows_verbatim_prefix`, `is_unc_or_control_path`)
//! - Compatibilité Windows 10/11 : `RtlGetVersion`, DPI Per-Monitor V2, DWM dark mode / coins arrondis Win11, détection WebView2
//! - Presse-papiers Unicode (`CF_UNICODETEXT` / `wl-copy` / `xclip` / `xsel`), fenêtres Launcher/LWJGL, collecte matérielle
//! - Sous-modules natifs : `ui` (dialogues fichiers `comdlg32` / `zenity` / `kdialog` + System Tray + instance unique)
//!   et `webview2_gnu_shim` (cross-build GNU).

pub mod ui;
#[cfg(all(target_os = "windows", not(target_env = "msvc")))]
mod webview2_gnu_shim;

pub use ui::{PlatformUiBackend, SingleInstanceGuard, SystemTray};

use serde::Serialize;
use std::path::{Component, Path, PathBuf};
use tao::window::Window;

#[cfg(windows)]
pub const CREATE_NO_WINDOW: u32 = 0x0800_0000;
#[cfg(windows)]
pub const ABOVE_NORMAL_PRIORITY_CLASS: u32 = 0x0000_8000;

/// Encode une chaîne UTF-8 en tampon UTF-16 terminé par `\0` pour les API Win32 `*W`,
/// en filtrant tout caractère NUL embarqué afin d'empêcher toute troncature silencieuse.
#[cfg_attr(not(windows), allow(dead_code))]
pub fn encode_wide_null(s: &str) -> Vec<u16> {
    let mut v = Vec::with_capacity(s.len().saturating_add(1));
    v.extend(s.encode_utf16().filter(|&u| u != 0));
    v.push(0);
    v
}

/// Encode des paires `(libellé, motif)` en filtre Win32 `OPENFILENAMEW.lpstrFilter`
/// garanti terminé par double `\0\0` et exempt de tout NUL embarqué.
#[cfg_attr(not(windows), allow(dead_code))]
pub fn encode_wide_filter(filters: &[(&str, &str)]) -> Vec<u16> {
    let mut out = Vec::new();
    for (label, pattern) in filters {
        if label.is_empty() || pattern.is_empty() {
            continue;
        }
        out.extend(label.encode_utf16().filter(|&u| u != 0));
        out.push(0);
        out.extend(pattern.encode_utf16().filter(|&u| u != 0));
        out.push(0);
    }
    if out.is_empty() {
        out.push(0);
    }
    out.push(0);
    out
}

/// Encode un `Path` en tampon UTF-16 nul-terminé en rejetant les chemins vides ou contenant un `\0` embarqué.
/// Préserve fidèlement WTF-16 sous Windows sans perte de surrogates.
#[cfg_attr(
    not(all(target_os = "windows", not(target_env = "msvc"))),
    allow(dead_code)
)]
pub fn encode_path_wide_null(path: &Path) -> Option<Vec<u16>> {
    #[cfg(windows)]
    {
        use std::os::windows::ffi::OsStrExt;
        let mut wide: Vec<u16> = path.as_os_str().encode_wide().collect();
        if wide.is_empty() || wide.contains(&0) {
            return None;
        }
        wide.push(0);
        Some(wide)
    }
    #[cfg(not(windows))]
    {
        let s = path.to_str()?;
        if s.is_empty() || s.contains('\0') {
            return None;
        }
        let mut wide: Vec<u16> = s.encode_utf16().collect();
        wide.push(0);
        Some(wide)
    }
}

/// Copie une chaîne UTF-8 dans un tampon UTF-16 nul-terminé sans jamais couper une paire de surrogates
/// ni inclure de caractère NUL embarqué.
#[cfg_attr(not(windows), allow(dead_code))]
pub fn copy_utf16_bounded(dst: &mut [u16], text: &str, max_units: usize) {
    let limit = max_units.min(dst.len().saturating_sub(1));
    let mut pos = 0usize;
    let mut tmp = [0u16; 2];
    for ch in text.chars() {
        if ch == '\0' {
            continue;
        }
        let encoded = ch.encode_utf16(&mut tmp);
        if pos + encoded.len() > limit {
            break;
        }
        dst[pos..pos + encoded.len()].copy_from_slice(encoded);
        pos += encoded.len();
    }
    if pos < dst.len() {
        dst[pos] = 0;
    }
}

/// Décode un tampon UTF-16 jusqu'au premier `\0` et supprime les espaces superflus.
#[cfg_attr(not(windows), allow(dead_code))]
pub fn utf16_slice_to_string(buf: &[u16]) -> String {
    let len = buf.iter().position(|&c| c == 0).unwrap_or(buf.len());
    String::from_utf16_lossy(&buf[..len]).trim().to_owned()
}

/// Hash FNV-1a 64 bits déterministe (utilisé pour l'extraction versionnée de `WebView2Loader.dll`).
#[cfg_attr(
    not(all(target_os = "windows", not(target_env = "msvc"))),
    allow(dead_code)
)]
pub fn fnv1a64(bytes: &[u8]) -> u64 {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for &b in bytes {
        hash ^= u64::from(b);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    hash
}

/// Détecte les chemins UNC (`\\server`, `//server`, `\/`, `/\`) et caractères de contrôle (ASCII et Unicode C1).
pub fn is_unc_or_control_path(raw: &str) -> bool {
    let bytes = raw.as_bytes();
    let starts_with_two_seps = bytes.len() >= 2
        && matches!(bytes[0], b'\\' | b'/')
        && matches!(bytes[1], b'\\' | b'/');
    starts_with_two_seps || raw.chars().any(char::is_control)
}

#[cfg_attr(not(windows), allow(dead_code))]
fn is_windows_drive_absolute(s: &str) -> bool {
    let bytes = s.as_bytes();
    bytes.len() >= 3
        && bytes[0].is_ascii_alphabetic()
        && bytes[1] == b':'
        && matches!(bytes[2], b'\\' | b'/')
}

/// Valide une racine système Windows (`%SystemRoot%` / `%WINDIR%`) et retombe sur `C:\Windows` en cas d'anomalie.
#[cfg_attr(not(windows), allow(dead_code))]
pub fn sanitize_windows_root(raw: Option<&str>) -> String {
    raw.map(str::trim)
        .filter(|s| {
            !s.is_empty()
                && !is_unc_or_control_path(s)
                && (Path::new(s).is_absolute() || is_windows_drive_absolute(s))
                && !Path::new(s)
                    .components()
                    .any(|c| matches!(c, Component::ParentDir))
                && !s.split(['\\', '/']).any(|seg| seg == "..")
        })
        .map(str::to_owned)
        .unwrap_or_else(|| r"C:\Windows".to_owned())
}

/// Résout un exécutable système Windows par chemin absolu depuis `%SystemRoot%` (empêche le détournement via PATH/CWD
/// ainsi que toute traversée `..` ou injection de chemin absolu dans `relative`).
#[cfg_attr(not(windows), allow(dead_code))]
pub fn windows_system_exe(relative: &str) -> PathBuf {
    let env_root = std::env::var("SystemRoot")
        .or_else(|_| std::env::var("WINDIR"))
        .ok();
    let root = sanitize_windows_root(env_root.as_deref());
    let mut out = PathBuf::from(&root);
    let trimmed = relative.trim_start_matches(['\\', '/']);
    if !is_unc_or_control_path(trimmed) {
        for seg in trimmed.split(['\\', '/']) {
            if seg.is_empty() || seg == "." || seg == ".." || seg.contains(':') {
                continue;
            }
            out.push(seg);
        }
    }
    out
}

/// Retire le préfixe verbatim Windows `\\?\` uniquement pour un lecteur local (`\\?\C:\...`),
/// jamais pour `\\?\UNC\...`, afin que `explorer.exe /select,` et `notepad.exe` acceptent le chemin.
/// Préserve les chemins non-UTF-8 sans remplacement lossy `U+FFFD`.
#[cfg_attr(not(windows), allow(dead_code))]
pub fn strip_windows_verbatim_prefix(path: &Path) -> PathBuf {
    if let Some(raw) = path.to_str() {
        if let Some(rest) = raw.strip_prefix(r"\\?\") {
            let bytes = rest.as_bytes();
            if bytes.len() >= 3
                && bytes[0].is_ascii_alphabetic()
                && bytes[1] == b':'
                && bytes[2] == b'\\'
            {
                return PathBuf::from(rest);
            }
        }
        return path.to_path_buf();
    }

    #[cfg(windows)]
    {
        use std::ffi::OsString;
        use std::os::windows::ffi::{OsStrExt, OsStringExt};
        const VERBATIM_PREFIX: [u16; 4] = [b'\\' as u16, b'\\' as u16, b'?' as u16, b'\\' as u16];
        let wide: Vec<u16> = path.as_os_str().encode_wide().collect();
        if wide.len() >= 7
            && wide[..4] == VERBATIM_PREFIX
            && u8::try_from(wide[4]).is_ok_and(|b| b.is_ascii_alphabetic())
            && wide[5] == b':' as u16
            && wide[6] == b'\\' as u16
        {
            return PathBuf::from(OsString::from_wide(&wide[4..]));
        }
    }

    path.to_path_buf()
}

/// Convertit un DPI système Win32 (`48..=576`) en pourcentage d'échelle arrondi (base 96 DPI = 100 %).
#[cfg_attr(not(windows), allow(dead_code))]
pub fn dpi_to_scale_pct(dpi: u32) -> Option<u32> {
    (48..=576).contains(&dpi).then_some((dpi * 100 + 48) / 96)
}

/// Parse `/proc/meminfo` Linux et retourne `(total_ram_mb, avail_ram_mb)` en MiB.
#[cfg_attr(windows, allow(dead_code))]
pub fn parse_proc_meminfo_mb(content: &str) -> (u64, u64) {
    let mut total_kb: Option<u64> = None;
    let mut avail_kb: Option<u64> = None;
    let mut free_kb: Option<u64> = None;

    for line in content.lines() {
        let Some((key, rest)) = line.split_once(':') else {
            continue;
        };
        let value = rest
            .split_whitespace()
            .next()
            .and_then(|num| num.parse::<u64>().ok());
        match (key.trim(), value) {
            ("MemTotal", Some(v)) => total_kb = Some(v),
            ("MemAvailable", Some(v)) => avail_kb = Some(v),
            ("MemFree", Some(v)) => free_kb = Some(v),
            _ => {}
        }
    }

    let total_mb = total_kb.unwrap_or(0) / 1024;
    let avail_mb = (avail_kb.or(free_kb).unwrap_or(0) / 1024).min(total_mb);
    (total_mb, avail_mb)
}

/// Extrait et assainit `PRETTY_NAME` depuis le contenu de `/etc/os-release`.
#[cfg_attr(windows, allow(dead_code))]
pub fn parse_os_release_pretty_name(content: &str) -> Option<String> {
    for line in content.lines() {
        let trimmed = line.trim();
        let Some(raw) = trimmed.strip_prefix("PRETTY_NAME=") else {
            continue;
        };
        let unquoted = if (raw.starts_with('"') && raw.ends_with('"') && raw.len() >= 2)
            || (raw.starts_with('\'') && raw.ends_with('\'') && raw.len() >= 2)
        {
            &raw[1..raw.len() - 1]
        } else {
            raw
        };
        let mut cleaned = String::with_capacity(unquoted.len().min(128));
        let mut escaped = false;
        let mut chars_written = 0usize;
        for ch in unquoted.chars() {
            if chars_written >= 128 {
                break;
            }
            if escaped {
                escaped = false;
                if !ch.is_control() {
                    cleaned.push(ch);
                    chars_written += 1;
                }
                continue;
            }
            if ch == '\\' {
                escaped = true;
                continue;
            }
            if !ch.is_control() {
                cleaned.push(ch);
                chars_written += 1;
            }
        }
        let cleaned = cleaned.trim();
        if !cleaned.is_empty() {
            return Some(cleaned.to_owned());
        }
    }
    None
}

/// Assainit un texte destiné à une boîte de dialogue CLI (`zenity`/`kdialog`) :
/// normalise les fins de ligne, retire les caractères de contrôle dangereux et borne la longueur.
#[cfg_attr(windows, allow(dead_code))]
pub fn sanitize_dialog_text(raw: &str, max_chars: usize, single_line: bool) -> String {
    let normalized = raw.replace("\r\n", "\n").replace('\r', "\n");
    let mut out = String::with_capacity(normalized.len().min(max_chars));
    let mut count = 0usize;
    for ch in normalized.chars() {
        if count >= max_chars {
            break;
        }
        if ch == '\n' {
            out.push(if single_line { ' ' } else { '\n' });
            count += 1;
        } else if ch == '\t' {
            out.push(' ');
            count += 1;
        } else if !ch.is_control() {
            out.push(ch);
            count += 1;
        }
    }
    out.trim().to_owned()
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct WindowsVersionInfo {
    pub major: u32,
    pub minor: u32,
    pub build: u32,
    pub is_windows_11: bool,
    pub is_windows_10: bool,
    pub display_name: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct SystemHardwareInfo {
    pub os_label: String,
    pub os_build: u32,
    pub is_windows_11: bool,
    pub total_ram_mb: u64,
    pub avail_ram_mb: u64,
    pub cpu_threads: usize,
    pub gpu_name: String,
    pub dpi_scale_pct: u32,
    pub webview2_detected: bool,
}

/// Formate un libellé Windows lisible et précis à partir du numéro `(major, minor, build)` retourné par `RtlGetVersion`.
pub fn classify_windows_build(major: u32, minor: u32, build: u32) -> WindowsVersionInfo {
    let is_windows_11 = major > 10 || (major == 10 && build >= 22000);
    let is_windows_10 = major == 10 && build < 22000;

    let display_name = if is_windows_11 {
        let release = match build {
            26100.. => "24H2+",
            22631..=26099 => "23H2",
            22621..=22630 => "22H2",
            _ => "21H2",
        };
        format!("Windows 11 {release} (Build {build})")
    } else if is_windows_10 {
        let release = match build {
            19045.. => "22H2",
            19044 => "21H2",
            19043 => "21H1",
            19042 => "20H2",
            19041 => "2004",
            18363 => "1909",
            18362 => "1903",
            17763 => "1809",
            _ => "10",
        };
        if release == "10" {
            format!("Windows 10 (Build {build})")
        } else {
            format!("Windows 10 {release} (Build {build})")
        }
    } else if major == 6 && minor == 3 {
        format!("Windows 8.1 (Build {build})")
    } else if major == 6 && minor == 2 {
        format!("Windows 8 (Build {build})")
    } else if major == 6 && minor == 1 {
        format!("Windows 7 (Build {build})")
    } else if major == 0 {
        std::env::consts::OS.to_owned()
    } else {
        format!("Windows {major}.{minor} (Build {build})")
    };

    WindowsVersionInfo {
        major,
        minor,
        build,
        is_windows_11,
        is_windows_10,
        display_name,
    }
}

/// Contrat extensible pour le fenêtrage, le focus non-bloquant et la détection LWJGL.
pub trait WindowPlatformBackend: Send + Sync {
    fn allow_any_foreground_window(&self);
    fn hide_window_to_tray(&self, window: &Window);
    fn restore_window_from_tray(&self, window: &Window);
    fn window_hwnd_bits(&self, window: &Window) -> usize;
    fn apply_window_win10_11_styling(&self, hwnd_bits: usize, fullscreen: bool);
    fn is_hwnd_hung(&self, hwnd_bits: usize) -> bool;
    fn is_hwnd_valid(&self, hwnd_bits: usize) -> bool;
    fn find_visible_window_for_pid(&self, target_pid: u32) -> Option<usize>;
    fn query_virtual_screen_metrics(&self) -> (i32, i32, i32, i32);
    fn query_primary_screen_size(&self) -> (u32, u32);
    fn detect_new_lwjgl_window(&self, existing_hwnd: usize) -> Option<usize>;
    fn current_visible_lwjgl_hwnd(&self) -> usize;
    fn has_visible_lwjgl_window(&self) -> bool {
        self.current_visible_lwjgl_hwnd() != 0
    }
    fn focus_visible_lwjgl_window(&self);
}

/// Contrat extensible pour les informations système, le presse-papiers, les alertes et la gestion de processus.
pub trait SystemPlatformBackend: Send + Sync {
    fn detect_windows_version(&self) -> WindowsVersionInfo;
    fn enable_process_dpi_awareness(&self);
    fn is_webview2_runtime_installed(&self) -> bool;
    fn set_clipboard_unicode(&self, text: &str) -> bool;
    fn show_native_error_box(&self, title: &str, message: &str);
    fn terminate_pid_forcefully(&self, pid: u32) -> bool;
    fn prefer_high_performance_gpu(&self, exe: &Path) -> bool;
    fn collect_system_hardware_info(&self) -> SystemHardwareInfo;
}

/// Contrat plateforme complet combinant fenêtrage, intégration système et dialogues natifs.
pub trait PlatformBackend:
    WindowPlatformBackend + SystemPlatformBackend + PlatformUiBackend + Send + Sync
{
}

impl<T> PlatformBackend for T where
    T: WindowPlatformBackend + SystemPlatformBackend + PlatformUiBackend + Send + Sync
{
}

/// Backend plateforme natif (zéro-coût) résolu à la compilation selon l'OS cible.
pub struct NativePlatform;

static NATIVE_PLATFORM: NativePlatform = NativePlatform;

/// Retourne l'instance statique du backend natif via le contrat `PlatformBackend`.
#[inline]
pub fn native_platform() -> &'static impl PlatformBackend {
    &NATIVE_PLATFORM
}

#[cfg(windows)]
#[allow(clippy::upper_case_acronyms)]
mod imp {
    use super::{
        classify_windows_build, dpi_to_scale_pct, encode_wide_null, utf16_slice_to_string,
        is_unc_or_control_path, strip_windows_verbatim_prefix, SystemHardwareInfo, WindowsVersionInfo,
    };
    use std::path::Path;
    use core::ffi::{c_char, c_void, CStr};
    use std::ptr::{null, null_mut};
    use tao::platform::windows::WindowExtWindows;
    use tao::window::Window;

    type HWND = *mut c_void;
    type HMODULE = *mut c_void;
    type HANDLE = *mut c_void;
    type HKEY = *mut c_void;

    const GMEM_MOVEABLE: u32 = 0x0002;
    const CF_UNICODETEXT: u32 = 13;
    const MB_OK: u32 = 0x0000_0000;
    const MB_ICONERROR: u32 = 0x0000_0010;
    const MB_TOPMOST: u32 = 0x0004_0000;
    const PROCESS_TERMINATE: u32 = 0x0001;
    const DISPLAY_DEVICE_PRIMARY_DEVICE: u32 = 0x0000_0004;
    const DISPLAY_DEVICE_ACTIVE: u32 = 0x0000_0001;

    const HKEY_CURRENT_USER: HKEY = 0x8000_0001usize as HKEY;
    const HKEY_LOCAL_MACHINE: HKEY = 0x8000_0002usize as HKEY;
    const KEY_READ: u32 = 0x0002_0019;
    const REG_SZ: u32 = 1;

    const DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1: u32 = 19;
    const DWMWA_USE_IMMERSIVE_DARK_MODE: u32 = 20;
    const DWMWA_WINDOW_CORNER_PREFERENCE: u32 = 33;
    const DWMWA_BORDER_COLOR: u32 = 34;
    const DWMWCP_DONOTROUND: u32 = 1;
    const DWMWCP_ROUND: u32 = 2;

    const HWND_TOPMOST: HWND = -1isize as HWND;
    const HWND_NOTOPMOST: HWND = -2isize as HWND;
    const SWP_NOSIZE: u32 = 0x0001;
    const SWP_NOMOVE: u32 = 0x0002;
    const SWP_NOACTIVATE: u32 = 0x0010;
    const SWP_SHOWWINDOW: u32 = 0x0040;
    const SWP_ASYNCWINDOWPOS: u32 = 0x4000;
    const GCLP_HBRBACKGROUND: i32 = -10;
    const LOAD_LIBRARY_SEARCH_SYSTEM32: u32 = 0x0000_0800;

    const SW_HIDE: i32 = 0;
    const SW_SHOW: i32 = 5;
    const SW_RESTORE: i32 = 9;
    const GWL_EXSTYLE: i32 = -20;
    const WS_EX_APPWINDOW: isize = 0x0004_0000;
    const WS_EX_TOOLWINDOW: isize = 0x0000_0080;

    const LWJGL_UTF16: [u16; 5] = [b'L' as u16, b'W' as u16, b'J' as u16, b'G' as u16, b'L' as u16];
    const LWJGL_CLASS_W: [u16; 6] = [
        b'L' as u16,
        b'W' as u16,
        b'J' as u16,
        b'G' as u16,
        b'L' as u16,
        0,
    ];

    #[repr(C)]
    struct OsVersionInfoExW {
        dw_os_version_info_size: u32,
        dw_major_version: u32,
        dw_minor_version: u32,
        dw_build_number: u32,
        dw_platform_id: u32,
        sz_csd_version: [u16; 128],
        w_service_pack_major: u16,
        w_service_pack_minor: u16,
        w_suite_mask: u16,
        w_product_type: u8,
        w_reserved: u8,
    }

    #[repr(C)]
    struct MemoryStatusEx {
        dw_length: u32,
        dw_memory_load: u32,
        ull_total_phys: u64,
        ull_avail_phys: u64,
        ull_total_page_file: u64,
        ull_avail_page_file: u64,
        ull_total_virtual: u64,
        ull_avail_virtual: u64,
        ull_avail_extended_virtual: u64,
    }

    #[repr(C)]
    struct DisplayDeviceW {
        cb: u32,
        device_name: [u16; 32],
        device_string: [u16; 128],
        state_flags: u32,
        device_id: [u16; 128],
        device_key: [u16; 128],
    }

    #[link(name = "kernel32")]
    extern "system" {
        fn GetModuleHandleW(lpModuleName: *const u16) -> HMODULE;
        fn LoadLibraryExW(
            lpLibFileName: *const u16,
            hFile: HANDLE,
            dwFlags: u32,
        ) -> HMODULE;
        fn FreeLibrary(hLibModule: HMODULE) -> i32;
        fn GetProcAddress(hModule: HMODULE, lpProcName: *const c_char) -> *const c_void;
        fn GlobalMemoryStatusEx(lpBuffer: *mut MemoryStatusEx) -> i32;
        fn GlobalAlloc(uFlags: u32, dwBytes: usize) -> HANDLE;
        fn GlobalLock(hMem: HANDLE) -> *mut c_void;
        fn GlobalUnlock(hMem: HANDLE) -> i32;
        fn GlobalFree(hMem: HANDLE) -> HANDLE;
        fn OpenProcess(dwDesiredAccess: u32, bInheritHandle: i32, dwProcessId: u32) -> HANDLE;
        fn TerminateProcess(hProcess: HANDLE, uExitCode: u32) -> i32;
        fn CloseHandle(hObject: HANDLE) -> i32;
    }

    #[link(name = "user32")]
    extern "system" {
        fn OpenClipboard(hWndNewOwner: HWND) -> i32;
        fn EmptyClipboard() -> i32;
        fn SetClipboardData(uFormat: u32, hMem: HANDLE) -> HANDLE;
        fn CloseClipboard() -> i32;
        fn MessageBoxW(
            hWnd: HWND,
            lpText: *const u16,
            lpCaption: *const u16,
            uType: u32,
        ) -> i32;
        fn EnumDisplayDevicesW(
            lpDevice: *const u16,
            iDevNum: u32,
            lpDisplayDevice: *mut DisplayDeviceW,
            dwFlags: u32,
        ) -> i32;
        fn GetSystemMetrics(nIndex: i32) -> i32;
        fn FindWindowW(lpClassName: *const u16, lpWindowName: *const u16) -> HWND;
        fn FindWindowExW(
            hWndParent: HWND,
            hWndChildAfter: HWND,
            lpszClass: *const u16,
            lpszWindow: *const u16,
        ) -> HWND;
        fn IsHungAppWindow(hWnd: HWND) -> i32;
        fn IsWindow(hWnd: HWND) -> i32;
        fn IsWindowVisible(hWnd: HWND) -> i32;
        fn IsIconic(hWnd: HWND) -> i32;
        fn ShowWindow(hWnd: HWND, nCmdShow: i32) -> i32;
        fn GetWindowLongPtrW(hWnd: HWND, nIndex: i32) -> isize;
        fn SetWindowLongPtrW(hWnd: HWND, nIndex: i32, dwNewLong: isize) -> isize;
        fn BringWindowToTop(hWnd: HWND) -> i32;
        fn EnumWindows(
            lpEnumFunc: unsafe extern "system" fn(HWND, isize) -> i32,
            lParam: isize,
        ) -> i32;
        fn GetWindowThreadProcessId(hWnd: HWND, lpdwProcessId: *mut u32) -> u32;
        fn GetClassNameW(hWnd: HWND, lpClassName: *mut u16, nMaxCount: i32) -> i32;
        fn AllowSetForegroundWindow(dwProcessId: u32) -> i32;
        fn SetWindowPos(
            hWnd: HWND,
            hWndInsertAfter: HWND,
            X: i32,
            Y: i32,
            cx: i32,
            cy: i32,
            uFlags: u32,
        ) -> i32;
        fn SetForegroundWindow(hWnd: HWND) -> i32;
        fn SetClassLongPtrW(hWnd: HWND, nIndex: i32, dwNewLong: isize) -> usize;
    }

    #[link(name = "gdi32")]
    extern "system" {
        fn GetStockObject(i: i32) -> *mut c_void;
    }

    #[link(name = "advapi32")]
    extern "system" {
        fn RegOpenKeyExW(
            hKey: HKEY,
            lpSubKey: *const u16,
            ulOptions: u32,
            samDesired: u32,
            phkResult: *mut HKEY,
        ) -> i32;
        fn RegQueryValueExW(
            hKey: HKEY,
            lpValueName: *const u16,
            lpReserved: *mut u32,
            lpType: *mut u32,
            lpData: *mut u8,
            lpcbData: *mut u32,
        ) -> i32;
        fn RegCreateKeyExW(
            hKey: HKEY,
            lpSubKey: *const u16,
            Reserved: u32,
            lpClass: *mut u16,
            dwOptions: u32,
            samDesired: u32,
            lpSecurityAttributes: *mut c_void,
            phkResult: *mut HKEY,
            lpdwDisposition: *mut u32,
        ) -> i32;
        fn RegSetValueExW(
            hKey: HKEY,
            lpValueName: *const u16,
            Reserved: u32,
            dwType: u32,
            lpData: *const u8,
            cbData: u32,
        ) -> i32;
        fn RegCloseKey(hKey: HKEY) -> i32;
    }

    unsafe fn get_loaded_proc(module: &str, proc: &CStr) -> Option<*const c_void> {
        let mod_w = encode_wide_null(module);
        let hmod = GetModuleHandleW(mod_w.as_ptr());
        if hmod.is_null() {
            return None;
        }
        let ptr = GetProcAddress(hmod, proc.as_ptr());
        (!ptr.is_null()).then_some(ptr)
    }

    /// Charge exclusivement une DLL système depuis `System32` et la libère automatiquement (RAII).
    struct SystemDll(HMODULE);

    impl SystemDll {
        unsafe fn load_system32(name: &str) -> Option<Self> {
            let wide = encode_wide_null(name);
            let h = LoadLibraryExW(wide.as_ptr(), null_mut(), LOAD_LIBRARY_SEARCH_SYSTEM32);
            (!h.is_null()).then_some(Self(h))
        }

        unsafe fn proc(&self, name: &CStr) -> Option<*const c_void> {
            let ptr = GetProcAddress(self.0, name.as_ptr());
            (!ptr.is_null()).then_some(ptr)
        }
    }

    impl Drop for SystemDll {
        fn drop(&mut self) {
            unsafe {
                let _ = FreeLibrary(self.0);
            }
        }
    }

    struct ClipboardGuard;

    impl Drop for ClipboardGuard {
        fn drop(&mut self) {
            unsafe {
                let _ = CloseClipboard();
            }
        }
    }

    struct RegKeyGuard(HKEY);

    impl Drop for RegKeyGuard {
        fn drop(&mut self) {
            unsafe {
                let _ = RegCloseKey(self.0);
            }
        }
    }

    unsafe fn read_reg_sz(root: HKEY, subkey: &str, value_name: &str) -> Option<String> {
        let wide = encode_wide_null(subkey);
        let value_name_w = encode_wide_null(value_name);
        let mut hkey: HKEY = null_mut();
        if RegOpenKeyExW(root, wide.as_ptr(), 0, KEY_READ, &mut hkey) != 0 {
            return None;
        }
        let _guard = RegKeyGuard(hkey);
        let mut val_type: u32 = 0;
        let mut buf = [0u16; 128];
        let mut byte_len = core::mem::size_of_val(&buf) as u32;
        let qres = RegQueryValueExW(
            hkey,
            value_name_w.as_ptr(),
            null_mut(),
            &mut val_type,
            buf.as_mut_ptr().cast::<u8>(),
            &mut byte_len,
        );
        if qres == 0 && val_type == REG_SZ && byte_len >= 2 {
            let units = (byte_len as usize / core::mem::size_of::<u16>()).min(buf.len());
            Some(utf16_slice_to_string(&buf[..units]))
        } else {
            None
        }
    }

    /// Demande à Windows 10/11 d'utiliser la carte graphique dédiée pour `exe` (équivaut à
    /// Paramètres > Affichage > Graphiques > Hautes performances). Vaut pour OpenGL comme pour Vulkan.
    /// Un choix déjà fait par l'utilisateur pour ce programme est toujours respecté.
    pub fn prefer_high_performance_gpu(exe: &Path) -> bool {
        const SUBKEY: &str = r"Software\Microsoft\DirectX\UserGpuPreferences";
        const KEY_SET_VALUE: u32 = 0x0002;
        let exe_str = strip_windows_verbatim_prefix(exe).to_string_lossy().into_owned();
        if !exe.is_absolute() || is_unc_or_control_path(&exe_str) {
            return false;
        }
        unsafe {
            let current = read_reg_sz(HKEY_CURRENT_USER, SUBKEY, &exe_str);
            if current.is_some_and(|v| v.contains("GpuPreference=")) {
                return false;
            }
            let subkey_w = encode_wide_null(SUBKEY);
            let mut hkey: HKEY = null_mut();
            if RegCreateKeyExW(
                HKEY_CURRENT_USER,
                subkey_w.as_ptr(),
                0,
                null_mut(),
                0,
                KEY_SET_VALUE,
                null_mut(),
                &mut hkey,
                null_mut(),
            ) != 0
            {
                return false;
            }
            let _guard = RegKeyGuard(hkey);
            let name_w = encode_wide_null(&exe_str);
            let data_w = encode_wide_null("GpuPreference=2;");
            RegSetValueExW(
                hkey,
                name_w.as_ptr(),
                0,
                REG_SZ,
                data_w.as_ptr().cast::<u8>(),
                core::mem::size_of_val(data_w.as_slice()) as u32,
            ) == 0
        }
    }

    pub fn allow_any_foreground_window() {
        unsafe {
            let _ = AllowSetForegroundWindow(0xFFFF_FFFF);
        }
    }

    /// Masque instantanément le HWND sous Windows SANS quitter le plein écran au préalable
    /// (évite à 100% le flash/rétrécissement vers 1240×780) et retire le bouton de la barre des tâches
    /// pour ne laisser que l'icône MashClient dans la zone de notification en bas à droite (System Tray).
    pub fn hide_window_to_tray(window: &Window) {
        let hwnd = window.hwnd() as HWND;
        if !hwnd.is_null() {
            unsafe {
                let _ = ShowWindow(hwnd, SW_HIDE);
                let ex = GetWindowLongPtrW(hwnd, GWL_EXSTYLE);
                let _ = SetWindowLongPtrW(
                    hwnd,
                    GWL_EXSTYLE,
                    (ex & !WS_EX_APPWINDOW) | WS_EX_TOOLWINDOW,
                );
                let _ = ShowWindow(hwnd, SW_HIDE);
            }
        }
        let _ = window.set_skip_taskbar(true);
        window.set_visible(false);
    }

    pub fn restore_window_from_tray(window: &Window) {
        let _ = window.set_skip_taskbar(false);
        window.set_fullscreen(None);
        let hwnd = window.hwnd() as HWND;
        if !hwnd.is_null() {
            unsafe {
                let was_hidden = IsWindowVisible(hwnd) == 0;
                let ex = GetWindowLongPtrW(hwnd, GWL_EXSTYLE);
                let _ = SetWindowLongPtrW(
                    hwnd,
                    GWL_EXSTYLE,
                    (ex & !WS_EX_TOOLWINDOW) | WS_EX_APPWINDOW,
                );
                if was_hidden || IsIconic(hwnd) != 0 {
                    let _ = ShowWindow(hwnd, SW_RESTORE);
                }
                let _ = ShowWindow(hwnd, SW_SHOW);
                let _ = BringWindowToTop(hwnd);
                let _ = SetForegroundWindow(hwnd);
            }
        }
        window.set_visible(true);
        window.set_minimized(false);
        window.set_focus();
    }

    pub fn window_hwnd_bits(window: &Window) -> usize {
        window.hwnd() as usize
    }

    pub fn detect_windows_version() -> WindowsVersionInfo {
        unsafe {
            if let Some(proc_ptr) = get_loaded_proc("ntdll.dll", c"RtlGetVersion") {
                type RtlGetVersionFn = unsafe extern "system" fn(*mut OsVersionInfoExW) -> i32;
                let rtl_get_version: RtlGetVersionFn = core::mem::transmute(proc_ptr);
                let mut info: OsVersionInfoExW = core::mem::zeroed();
                info.dw_os_version_info_size = core::mem::size_of::<OsVersionInfoExW>() as u32;
                if rtl_get_version(&mut info) == 0 {
                    return classify_windows_build(
                        info.dw_major_version,
                        info.dw_minor_version,
                        info.dw_build_number,
                    );
                }
            }
        }
        classify_windows_build(10, 0, 19045)
    }

    pub fn enable_process_dpi_awareness() {
        unsafe {
            if let Some(p) = get_loaded_proc("user32.dll", c"SetProcessDpiAwarenessContext") {
                type SetDpiCtxFn = unsafe extern "system" fn(isize) -> i32;
                let func: SetDpiCtxFn = core::mem::transmute(p);
                // DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2 (-4), puis PER_MONITOR_AWARE (-3)
                if func(-4) != 0 || func(-3) != 0 {
                    return;
                }
            }
            if let Some(shcore) = SystemDll::load_system32("shcore.dll") {
                if let Some(p) = shcore.proc(c"SetProcessDpiAwareness") {
                    type SetDpiAwareFn = unsafe extern "system" fn(i32) -> i32;
                    let func: SetDpiAwareFn = core::mem::transmute(p);
                    // PROCESS_PER_MONITOR_DPI_AWARE = 2
                    let _ = func(2);
                }
            }
        }
    }

    pub fn apply_window_win10_11_styling(hwnd_bits: usize, fullscreen: bool) {
        if hwnd_bits == 0 {
            return;
        }
        let hwnd = hwnd_bits as HWND;
        let ver = detect_windows_version();
        unsafe {
            // Fond noir natif Win32 (BLACK_BRUSH = 4) : zéro flash blanc au démarrage ou redimensionnement
            let black_brush = GetStockObject(4);
            if !black_brush.is_null() {
                let _ = SetClassLongPtrW(hwnd, GCLP_HBRBACKGROUND, black_brush as isize);
            }

            let Some(dwm) = SystemDll::load_system32("dwmapi.dll") else {
                return;
            };
            let Some(p) = dwm.proc(c"DwmSetWindowAttribute") else {
                return;
            };
            type DwmSetAttrFn = unsafe extern "system" fn(HWND, u32, *const c_void, u32) -> i32;
            let dwm_set: DwmSetAttrFn = core::mem::transmute(p);
            let set_attr = |attr: u32, val: &u32| -> i32 {
                dwm_set(
                    hwnd,
                    attr,
                    (val as *const u32).cast(),
                    core::mem::size_of::<u32>() as u32,
                )
            };

            let dark_mode: u32 = 1;
            if set_attr(DWMWA_USE_IMMERSIVE_DARK_MODE, &dark_mode) != 0 {
                let _ = set_attr(DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1, &dark_mode);
            }

            if ver.is_windows_11 {
                let corner_pref = if fullscreen {
                    DWMWCP_DONOTROUND
                } else {
                    DWMWCP_ROUND
                };
                let _ = set_attr(DWMWA_WINDOW_CORNER_PREFERENCE, &corner_pref);
                let border_col = if fullscreen { 0xFFFF_FFFE } else { 0x001E_1A16 };
                let _ = set_attr(DWMWA_BORDER_COLOR, &border_col);
            }
        }
    }

    pub fn is_webview2_runtime_installed() -> bool {
        let subkeys = [
            (
                HKEY_LOCAL_MACHINE,
                r"SOFTWARE\WOW6432Node\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}",
            ),
            (
                HKEY_LOCAL_MACHINE,
                r"SOFTWARE\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}",
            ),
            (
                HKEY_CURRENT_USER,
                r"Software\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}",
            ),
        ];
        unsafe {
            subkeys.into_iter().any(|(root, path)| {
                read_reg_sz(root, path, "pv").is_some_and(|pv| !pv.is_empty() && pv != "0.0.0.0")
            })
        }
    }

    pub fn set_clipboard_unicode(text: &str) -> bool {
        let utf16 = encode_wide_null(text);
        let Some(bytes) = utf16.len().checked_mul(core::mem::size_of::<u16>()) else {
            return false;
        };
        unsafe {
            let opened = (0..5).any(|attempt| {
                if OpenClipboard(null_mut()) != 0 {
                    return true;
                }
                if attempt < 4 {
                    std::thread::sleep(std::time::Duration::from_millis(15));
                }
                false
            });
            if !opened {
                return false;
            }
            let _clip = ClipboardGuard;
            if EmptyClipboard() == 0 {
                return false;
            }
            let hmem = GlobalAlloc(GMEM_MOVEABLE, bytes);
            if hmem.is_null() {
                return false;
            }
            let dst = GlobalLock(hmem) as *mut u16;
            if dst.is_null() {
                let _ = GlobalFree(hmem);
                return false;
            }
            core::ptr::copy_nonoverlapping(utf16.as_ptr(), dst, utf16.len());
            let _ = GlobalUnlock(hmem);
            if SetClipboardData(CF_UNICODETEXT, hmem).is_null() {
                let _ = GlobalFree(hmem);
                return false;
            }
            true
        }
    }

    pub fn show_native_error_box(title: &str, message: &str) {
        let t = encode_wide_null(title);
        let m = encode_wide_null(message);
        unsafe {
            let _ = MessageBoxW(
                null_mut(),
                m.as_ptr(),
                t.as_ptr(),
                MB_OK | MB_ICONERROR | MB_TOPMOST,
            );
        }
    }

    pub fn is_hwnd_hung(hwnd_bits: usize) -> bool {
        hwnd_bits != 0 && unsafe { IsHungAppWindow(hwnd_bits as HWND) != 0 }
    }

    pub fn is_hwnd_valid(hwnd_bits: usize) -> bool {
        hwnd_bits != 0
            && unsafe { IsWindow(hwnd_bits as HWND) != 0 && IsWindowVisible(hwnd_bits as HWND) != 0 }
    }

    struct EnumPidCtx {
        target_pid: u32,
        lwjgl_hwnd: usize,
        fallback_hwnd: usize,
    }

    unsafe extern "system" fn enum_pid_window_proc(hwnd: HWND, lparam: isize) -> i32 {
        if lparam == 0 {
            return 0;
        }
        let ctx = &mut *(lparam as *mut EnumPidCtx);
        let mut pid: u32 = 0;
        let _ = GetWindowThreadProcessId(hwnd, &mut pid);
        if pid != ctx.target_pid || IsWindowVisible(hwnd) == 0 {
            return 1;
        }
        let mut class_buf = [0u16; 64];
        let n = GetClassNameW(hwnd, class_buf.as_mut_ptr(), class_buf.len() as i32);
        if n > 0 {
            let len = (n as usize).min(class_buf.len());
            if class_buf[..len] == LWJGL_UTF16 {
                ctx.lwjgl_hwnd = hwnd as usize;
                return 0;
            }
        }
        if ctx.fallback_hwnd == 0 {
            ctx.fallback_hwnd = hwnd as usize;
        }
        1
    }

    pub fn find_visible_window_for_pid(target_pid: u32) -> Option<usize> {
        if target_pid == 0 {
            return None;
        }
        let mut ctx = EnumPidCtx {
            target_pid,
            lwjgl_hwnd: 0,
            fallback_hwnd: 0,
        };
        unsafe {
            let _ = EnumWindows(enum_pid_window_proc, (&mut ctx as *mut EnumPidCtx) as isize);
        }
        (ctx.lwjgl_hwnd != 0)
            .then_some(ctx.lwjgl_hwnd)
            .or_else(|| (ctx.fallback_hwnd != 0).then_some(ctx.fallback_hwnd))
    }

    pub fn query_virtual_screen_metrics() -> (i32, i32, i32, i32) {
        unsafe {
            (
                GetSystemMetrics(76),
                GetSystemMetrics(77),
                GetSystemMetrics(78),
                GetSystemMetrics(79),
            )
        }
    }

    pub fn query_primary_screen_size() -> (u32, u32) {
        unsafe {
            let w = GetSystemMetrics(0);
            let h = GetSystemMetrics(1);
            if w > 0 && h > 0 {
                (w as u32, h as u32)
            } else {
                (1920, 1080)
            }
        }
    }

    pub fn detect_new_lwjgl_window(existing_hwnd: usize) -> Option<usize> {
        unsafe {
            let mut cur: HWND = null_mut();
            loop {
                cur = FindWindowExW(null_mut(), cur, LWJGL_CLASS_W.as_ptr(), null());
                if cur.is_null() {
                    break;
                }
                let addr = cur as usize;
                if addr != existing_hwnd && IsWindowVisible(cur) != 0 {
                    return Some(addr);
                }
            }
        }
        None
    }

    pub fn current_visible_lwjgl_hwnd() -> usize {
        unsafe {
            let hwnd = FindWindowW(LWJGL_CLASS_W.as_ptr(), null());
            if !hwnd.is_null() && IsWindowVisible(hwnd) != 0 {
                hwnd as usize
            } else {
                0
            }
        }
    }

    pub fn focus_visible_lwjgl_window() {
        if let Some(hwnd) = detect_new_lwjgl_window(0) {
            let _ = focus_window_nonblocking(hwnd);
        }
    }

    /// Active une fenêtre LWJGL de manière 100 % non-bloquante :
    /// - N'appelle JAMAIS `AttachThreadInput` ni `SetWindowPos` synchrone (cause classique du freeze "Not Responding"
    ///   de `MashClient.exe` lorsque `javaw.exe` ne pompe pas encore sa file de messages Win32).
    /// - Refuse immédiatement d'interagir si la fenêtre cible est déjà marquée `IsHungAppWindow`.
    pub fn focus_window_nonblocking(hwnd_bits: usize) -> bool {
        if hwnd_bits == 0 {
            return false;
        }
        let hwnd = hwnd_bits as HWND;
        unsafe {
            if IsWindow(hwnd) == 0 || IsWindowVisible(hwnd) == 0 || IsHungAppWindow(hwnd) != 0 {
                return false;
            }
            let mut pid: u32 = 0;
            let _ = GetWindowThreadProcessId(hwnd, &mut pid);
            if pid != 0 {
                let _ = AllowSetForegroundWindow(pid);
            }
            let base_flags = SWP_ASYNCWINDOWPOS | SWP_NOMOVE | SWP_NOSIZE | SWP_SHOWWINDOW;
            let _ = SetWindowPos(hwnd, HWND_TOPMOST, 0, 0, 0, 0, base_flags | SWP_NOACTIVATE);
            let _ = SetWindowPos(hwnd, HWND_NOTOPMOST, 0, 0, 0, 0, base_flags);
            let _ = SetForegroundWindow(hwnd);
            true
        }
    }

    pub fn terminate_pid_forcefully(pid: u32) -> bool {
        if pid == 0 || pid == std::process::id() {
            return false;
        }
        unsafe {
            let handle = OpenProcess(PROCESS_TERMINATE, 0, pid);
            if handle.is_null() {
                return false;
            }
            let ok = TerminateProcess(handle, 1) != 0;
            let _ = CloseHandle(handle);
            ok
        }
    }

    fn detect_primary_gpu_name() -> String {
        unsafe {
            let mut fallback = String::new();
            for dev_idx in 0..32u32 {
                let mut dd: DisplayDeviceW = core::mem::zeroed();
                dd.cb = core::mem::size_of::<DisplayDeviceW>() as u32;
                if EnumDisplayDevicesW(null(), dev_idx, &mut dd, 0) == 0 {
                    break;
                }
                let name = utf16_slice_to_string(&dd.device_string);
                if name.is_empty() {
                    continue;
                }
                if (dd.state_flags & DISPLAY_DEVICE_PRIMARY_DEVICE) != 0 {
                    return name;
                }
                if fallback.is_empty() && (dd.state_flags & DISPLAY_DEVICE_ACTIVE) != 0 {
                    fallback = name;
                }
            }
            if fallback.is_empty() {
                "GPU Windows inconnu".to_owned()
            } else {
                fallback
            }
        }
    }

    fn detect_system_dpi_scale_pct() -> u32 {
        unsafe {
            if let Some(p) = get_loaded_proc("user32.dll", c"GetDpiForSystem") {
                type GetDpiFn = unsafe extern "system" fn() -> u32;
                let func: GetDpiFn = core::mem::transmute(p);
                if let Some(pct) = dpi_to_scale_pct(func()) {
                    return pct;
                }
            }
        }
        100
    }

    pub fn collect_system_hardware_info() -> SystemHardwareInfo {
        let ver = detect_windows_version();
        let mut total_ram_mb = 0u64;
        let mut avail_ram_mb = 0u64;
        unsafe {
            let mut mem: MemoryStatusEx = core::mem::zeroed();
            mem.dw_length = core::mem::size_of::<MemoryStatusEx>() as u32;
            if GlobalMemoryStatusEx(&mut mem) != 0 {
                total_ram_mb = mem.ull_total_phys / (1024 * 1024);
                avail_ram_mb = mem.ull_avail_phys / (1024 * 1024);
            }
        }
        let cpu_threads = std::thread::available_parallelism()
            .map(|n| n.get())
            .unwrap_or(4);

        SystemHardwareInfo {
            os_label: ver.display_name,
            os_build: ver.build,
            is_windows_11: ver.is_windows_11,
            total_ram_mb,
            avail_ram_mb,
            cpu_threads,
            gpu_name: detect_primary_gpu_name(),
            dpi_scale_pct: detect_system_dpi_scale_pct(),
            webview2_detected: is_webview2_runtime_installed(),
        }
    }
}

#[cfg(not(windows))]
mod imp {
    use super::{
        classify_windows_build, parse_os_release_pretty_name, parse_proc_meminfo_mb,
        sanitize_dialog_text, SystemHardwareInfo, WindowsVersionInfo,
    };
    use std::io::Write;
    use std::path::Path;
    use std::process::{Child, Command, Stdio};
    use std::time::{Duration, Instant};
    use tao::window::Window;

    fn has_env_non_empty(var: &str) -> bool {
        std::env::var_os(var).is_some_and(|v| !v.is_empty())
    }

    fn wait_child_bounded(child: &mut Child, timeout: Duration) -> bool {
        let deadline = Instant::now() + timeout;
        loop {
            match child.try_wait() {
                Ok(Some(status)) => return status.success(),
                Ok(None) => {
                    if Instant::now() >= deadline {
                        let _ = child.kill();
                        let _ = child.wait();
                        return false;
                    }
                    std::thread::sleep(Duration::from_millis(15));
                }
                Err(_) => {
                    let _ = child.kill();
                    let _ = child.wait();
                    return false;
                }
            }
        }
    }

    /// Exécute un utilitaire presse-papiers sans aucun argument issu de l'utilisateur :
    /// le texte est transmis exclusivement via `stdin`, éliminant toute injection d'arguments.
    fn pipe_to_clipboard_tool(program: &str, args: &[&str], text: &str) -> bool {
        let Ok(mut child) = Command::new(program)
            .args(args)
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
        else {
            return false;
        };

        let write_ok = if let Some(mut stdin) = child.stdin.take() {
            stdin.write_all(text.as_bytes()).is_ok() && stdin.flush().is_ok()
        } else {
            false
        };
        if !write_ok {
            let _ = child.kill();
            let _ = child.wait();
            return false;
        }
        wait_child_bounded(&mut child, Duration::from_millis(1500))
    }

    pub fn allow_any_foreground_window() {}

    pub fn hide_window_to_tray(window: &Window) {
        window.set_visible(false);
    }

    pub fn restore_window_from_tray(window: &Window) {
        window.set_fullscreen(None);
        window.set_visible(true);
        window.set_minimized(false);
        window.set_focus();
    }

    pub fn window_hwnd_bits(_window: &Window) -> usize {
        0
    }

    pub fn detect_windows_version() -> WindowsVersionInfo {
        classify_windows_build(0, 0, 0)
    }

    pub fn enable_process_dpi_awareness() {}

    pub fn apply_window_win10_11_styling(_hwnd_bits: usize, _fullscreen: bool) {}

    pub fn is_webview2_runtime_installed() -> bool {
        true
    }

    pub fn set_clipboard_unicode(text: &str) -> bool {
        #[cfg(target_os = "macos")]
        {
            if pipe_to_clipboard_tool("pbcopy", &[], text) {
                return true;
            }
        }
        if has_env_non_empty("WAYLAND_DISPLAY")
            && pipe_to_clipboard_tool("wl-copy", &["--type", "text/plain;charset=utf-8"], text)
        {
            return true;
        }
        if has_env_non_empty("DISPLAY") {
            if pipe_to_clipboard_tool("xclip", &["-selection", "clipboard", "-in"], text) {
                return true;
            }
            if pipe_to_clipboard_tool("xsel", &["--clipboard", "--input"], text) {
                return true;
            }
        }
        false
    }

    pub fn show_native_error_box(title: &str, message: &str) {
        eprintln!("[{title}] {message}");
        if !has_env_non_empty("WAYLAND_DISPLAY") && !has_env_non_empty("DISPLAY") {
            return;
        }
        let safe_title = sanitize_dialog_text(title, 200, true);
        let safe_msg = sanitize_dialog_text(message, 2048, false);
        let title_arg = format!("--title={safe_title}");
        let text_arg = format!("--text={safe_msg}");

        let zenity_ok = Command::new("zenity")
            .args(["--error", "--no-markup", &title_arg, &text_arg])
            .stdin(Stdio::null())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status()
            .is_ok();
        if !zenity_ok {
            let err_arg = format!("--error={safe_msg}");
            let _ = Command::new("kdialog")
                .args([&title_arg, &err_arg])
                .stdin(Stdio::null())
                .stdout(Stdio::null())
                .stderr(Stdio::null())
                .status();
        }
    }

    pub fn is_hwnd_hung(_hwnd_bits: usize) -> bool {
        false
    }

    pub fn is_hwnd_valid(_hwnd_bits: usize) -> bool {
        false
    }

    pub fn find_visible_window_for_pid(_target_pid: u32) -> Option<usize> {
        None
    }

    pub fn query_virtual_screen_metrics() -> (i32, i32, i32, i32) {
        (0, 0, 0, 0)
    }

    pub fn query_primary_screen_size() -> (u32, u32) {
        (1920, 1080)
    }

    pub fn detect_new_lwjgl_window(_existing_hwnd: usize) -> Option<usize> {
        None
    }

    pub fn current_visible_lwjgl_hwnd() -> usize {
        0
    }

    pub fn focus_visible_lwjgl_window() {}

    pub fn prefer_high_performance_gpu(_exe: &Path) -> bool {
        false
    }

    pub fn terminate_pid_forcefully(pid: u32) -> bool {
        #[cfg(unix)]
        {
            if pid == 0 || pid == std::process::id() {
                return false;
            }
            let Ok(raw_pid) = i32::try_from(pid) else {
                return false;
            };
            if raw_pid <= 0 {
                return false;
            }
            const SIGKILL: i32 = 9;
            extern "C" {
                fn kill(pid: i32, sig: i32) -> i32;
            }
            unsafe { kill(raw_pid, SIGKILL) == 0 }
        }
        #[cfg(not(unix))]
        {
            let _ = pid;
            false
        }
    }

    pub fn collect_system_hardware_info() -> SystemHardwareInfo {
        let cpu_threads = std::thread::available_parallelism()
            .map(|n| n.get())
            .unwrap_or(4);
        let (total_ram_mb, avail_ram_mb) = std::fs::read_to_string("/proc/meminfo")
            .ok()
            .map(|raw| parse_proc_meminfo_mb(&raw))
            .unwrap_or((0, 0));
        let os_label = std::fs::read_to_string("/etc/os-release")
            .ok()
            .and_then(|raw| parse_os_release_pretty_name(&raw))
            .unwrap_or_else(|| std::env::consts::OS.to_owned());

        SystemHardwareInfo {
            os_label,
            os_build: 0,
            is_windows_11: false,
            total_ram_mb,
            avail_ram_mb,
            cpu_threads,
            gpu_name: "N/A".to_owned(),
            dpi_scale_pct: 100,
            webview2_detected: true,
        }
    }
}

impl WindowPlatformBackend for NativePlatform {
    fn allow_any_foreground_window(&self) {
        imp::allow_any_foreground_window();
    }

    fn hide_window_to_tray(&self, window: &Window) {
        imp::hide_window_to_tray(window);
    }

    fn restore_window_from_tray(&self, window: &Window) {
        imp::restore_window_from_tray(window);
    }

    fn window_hwnd_bits(&self, window: &Window) -> usize {
        imp::window_hwnd_bits(window)
    }

    fn apply_window_win10_11_styling(&self, hwnd_bits: usize, fullscreen: bool) {
        imp::apply_window_win10_11_styling(hwnd_bits, fullscreen);
    }

    fn is_hwnd_hung(&self, hwnd_bits: usize) -> bool {
        imp::is_hwnd_hung(hwnd_bits)
    }

    fn is_hwnd_valid(&self, hwnd_bits: usize) -> bool {
        imp::is_hwnd_valid(hwnd_bits)
    }

    fn find_visible_window_for_pid(&self, target_pid: u32) -> Option<usize> {
        imp::find_visible_window_for_pid(target_pid)
    }

    fn query_virtual_screen_metrics(&self) -> (i32, i32, i32, i32) {
        imp::query_virtual_screen_metrics()
    }

    fn query_primary_screen_size(&self) -> (u32, u32) {
        imp::query_primary_screen_size()
    }

    fn detect_new_lwjgl_window(&self, existing_hwnd: usize) -> Option<usize> {
        imp::detect_new_lwjgl_window(existing_hwnd)
    }

    fn current_visible_lwjgl_hwnd(&self) -> usize {
        imp::current_visible_lwjgl_hwnd()
    }

    fn focus_visible_lwjgl_window(&self) {
        imp::focus_visible_lwjgl_window();
    }
}

impl SystemPlatformBackend for NativePlatform {
    fn detect_windows_version(&self) -> WindowsVersionInfo {
        imp::detect_windows_version()
    }

    fn enable_process_dpi_awareness(&self) {
        imp::enable_process_dpi_awareness();
    }

    fn is_webview2_runtime_installed(&self) -> bool {
        imp::is_webview2_runtime_installed()
    }

    fn set_clipboard_unicode(&self, text: &str) -> bool {
        imp::set_clipboard_unicode(text)
    }

    fn show_native_error_box(&self, title: &str, message: &str) {
        imp::show_native_error_box(title, message);
    }

    fn terminate_pid_forcefully(&self, pid: u32) -> bool {
        imp::terminate_pid_forcefully(pid)
    }

    fn prefer_high_performance_gpu(&self, exe: &Path) -> bool {
        imp::prefer_high_performance_gpu(exe)
    }

    fn collect_system_hardware_info(&self) -> SystemHardwareInfo {
        imp::collect_system_hardware_info()
    }
}

impl PlatformUiBackend for NativePlatform {
    fn pick_jar_files_dialog(&self) -> Vec<PathBuf> {
        ui::pick_jar_files_dialog()
    }

    fn pick_open_json_dialog(&self) -> Option<PathBuf> {
        ui::pick_open_json_dialog()
    }

    fn pick_save_json_dialog(&self, default_name: &str) -> Option<PathBuf> {
        ui::pick_save_json_dialog(default_name)
    }
}

// --- Façades publiques stables (délèguent intégralement au contrat `PlatformBackend`) ---

pub fn pick_jar_files_dialog() -> Vec<PathBuf> {
    native_platform().pick_jar_files_dialog()
}

pub fn pick_open_json_dialog() -> Option<PathBuf> {
    native_platform().pick_open_json_dialog()
}

pub fn pick_save_json_dialog(default_name: &str) -> Option<PathBuf> {
    native_platform().pick_save_json_dialog(default_name)
}

pub fn allow_any_foreground_window() {
    native_platform().allow_any_foreground_window();
}

pub fn hide_window_to_tray(window: &Window) {
    native_platform().hide_window_to_tray(window);
}

pub fn restore_window_from_tray(window: &Window) {
    native_platform().restore_window_from_tray(window);
}

pub fn window_hwnd_bits(window: &Window) -> usize {
    native_platform().window_hwnd_bits(window)
}

pub fn detect_windows_version() -> WindowsVersionInfo {
    native_platform().detect_windows_version()
}

pub fn enable_process_dpi_awareness() {
    native_platform().enable_process_dpi_awareness();
}

pub fn apply_window_win10_11_styling(hwnd_bits: usize, fullscreen: bool) {
    native_platform().apply_window_win10_11_styling(hwnd_bits, fullscreen);
}

pub fn is_webview2_runtime_installed() -> bool {
    native_platform().is_webview2_runtime_installed()
}

pub fn set_clipboard_unicode(text: &str) -> bool {
    native_platform().set_clipboard_unicode(text)
}

pub fn show_native_error_box(title: &str, message: &str) {
    native_platform().show_native_error_box(title, message);
}

pub fn is_hwnd_hung(hwnd_bits: usize) -> bool {
    native_platform().is_hwnd_hung(hwnd_bits)
}

pub fn is_hwnd_valid(hwnd_bits: usize) -> bool {
    native_platform().is_hwnd_valid(hwnd_bits)
}

pub fn find_visible_window_for_pid(target_pid: u32) -> Option<usize> {
    native_platform().find_visible_window_for_pid(target_pid)
}

pub fn query_virtual_screen_metrics() -> (i32, i32, i32, i32) {
    native_platform().query_virtual_screen_metrics()
}

pub fn query_primary_screen_size() -> (u32, u32) {
    native_platform().query_primary_screen_size()
}

pub fn detect_new_lwjgl_window(existing_hwnd: usize) -> Option<usize> {
    native_platform().detect_new_lwjgl_window(existing_hwnd)
}

pub fn current_visible_lwjgl_hwnd() -> usize {
    native_platform().current_visible_lwjgl_hwnd()
}

pub fn has_visible_lwjgl_window() -> bool {
    native_platform().has_visible_lwjgl_window()
}

pub fn focus_visible_lwjgl_window() {
    native_platform().focus_visible_lwjgl_window();
}

pub fn terminate_pid_forcefully(pid: u32) -> bool {
    native_platform().terminate_pid_forcefully(pid)
}

pub fn prefer_high_performance_gpu(exe: &Path) -> bool {
    native_platform().prefer_high_performance_gpu(exe)
}

pub fn collect_system_hardware_info() -> SystemHardwareInfo {
    native_platform().collect_system_hardware_info()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn test_classify_windows_10_and_11_builds() {
        let w10 = classify_windows_build(10, 0, 19045);
        assert!(w10.is_windows_10);
        assert!(!w10.is_windows_11);
        assert_eq!(w10.display_name, "Windows 10 22H2 (Build 19045)");

        let w11_23h2 = classify_windows_build(10, 0, 22631);
        assert!(w11_23h2.is_windows_11);
        assert!(!w11_23h2.is_windows_10);
        assert_eq!(w11_23h2.display_name, "Windows 11 23H2 (Build 22631)");

        let w11_24h2 = classify_windows_build(10, 0, 26100);
        assert!(w11_24h2.is_windows_11);
        assert_eq!(w11_24h2.display_name, "Windows 11 24H2+ (Build 26100)");

        let w81 = classify_windows_build(6, 3, 9600);
        assert_eq!(w81.display_name, "Windows 8.1 (Build 9600)");
    }

    #[test]
    fn test_windows_10_11_manifest_xml_contains_required_settings() {
        let manifest = include_str!("../../assets/mashclient.manifest");
        assert!(manifest.contains("{8e0f7a12-bfb3-4fe8-b9a5-48fd50a15a9a}"));
        assert!(manifest.contains("PerMonitorV2"));
        assert!(manifest.contains("longPathAware"));
        assert!(manifest.contains("Microsoft.Windows.Common-Controls"));
        assert!(manifest.contains("asInvoker"));
    }

    #[test]
    fn test_utf16_helpers_and_windows_path_sanitization() {
        let wide = encode_wide_null("MashClient");
        assert_eq!(wide.last(), Some(&0));
        assert_eq!(utf16_slice_to_string(&wide), "MashClient");

        // Les NUL embarqués sont filtrés pour empêcher la troncature Win32
        let sanitized = encode_wide_null("Mash\0Client\0");
        assert_eq!(sanitized.iter().filter(|&&u| u == 0).count(), 1);
        assert_eq!(utf16_slice_to_string(&sanitized), "MashClient");

        // Filtres OPENFILENAMEW double-NUL
        let filt = encode_wide_filter(&[("Mods\0 (*.jar)", "*.jar\0"), ("All", "*.*")]);
        assert!(filt.ends_with(&[0, 0]));
        assert_eq!(encode_wide_filter(&[]), vec![0, 0]);

        // Chemins UTF-16 nul-terminés sécurisés
        assert!(encode_path_wide_null(Path::new("")).is_none());
        assert!(encode_path_wide_null(Path::new("bad\0path")).is_none());
        let ok_path = encode_path_wide_null(Path::new("/tmp/loader.dll"));
        assert!(ok_path.as_ref().is_some_and(|v| v.last() == Some(&0)));

        // Bornes copy_utf16_bounded : tampon vide, taille 1, paire surrogate à la frontière
        let mut empty: [u16; 0] = [];
        copy_utf16_bounded(&mut empty, "abc", 10);
        let mut one = [99u16; 1];
        copy_utf16_bounded(&mut one, "abc", 10);
        assert_eq!(one, [0]);

        let mut buf = vec![0u16; 8];
        // "aaa😀": 3 unités BMP + 2 unités surrogate = 5 unités ; avec limite 4, seul "aaa" doit être écrit
        copy_utf16_bounded(&mut buf, "aaa\u{1F600}", 4);
        assert_eq!(utf16_slice_to_string(&buf), "aaa");

        assert!(is_unc_or_control_path(r"\\server\share"));
        assert!(is_unc_or_control_path("//server/share"));
        assert!(is_unc_or_control_path(r"\/server\share"));
        assert!(is_unc_or_control_path(r"/\server\share"));
        assert!(is_unc_or_control_path("C:\\test\nfoo"));
        assert!(is_unc_or_control_path("C:\\test\x7f"));
        assert!(is_unc_or_control_path("C:\\test\u{0085}foo"));
        assert!(!is_unc_or_control_path(r"C:\Users\Player\.PureFPS"));
        assert!(!is_unc_or_control_path("/home/player/.PureFPS"));

        assert_eq!(
            strip_windows_verbatim_prefix(Path::new(r"\\?\C:\Users\Test\crash.txt")),
            PathBuf::from(r"C:\Users\Test\crash.txt")
        );
        assert_eq!(
            strip_windows_verbatim_prefix(Path::new(r"\\?\UNC\server\share\crash.txt")),
            PathBuf::from(r"\\?\UNC\server\share\crash.txt")
        );
        assert_eq!(
            strip_windows_verbatim_prefix(Path::new("/tmp/crash.txt")),
            PathBuf::from("/tmp/crash.txt")
        );
    }

    #[test]
    fn test_sanitize_windows_root_and_system_exe_hardening() {
        assert_eq!(sanitize_windows_root(Some(r"D:\Windows")), r"D:\Windows");
        assert_eq!(sanitize_windows_root(Some(r"\\evil\share")), r"C:\Windows");
        assert_eq!(
            sanitize_windows_root(Some(r"C:\Windows\..\Evil")),
            r"C:\Windows"
        );
        assert_eq!(sanitize_windows_root(Some("relative/path")), r"C:\Windows");
        assert_eq!(sanitize_windows_root(None), r"C:\Windows");

        let exe = windows_system_exe(r"..\..\System32\notepad.exe");
        assert!(!exe
            .components()
            .any(|c| matches!(c, Component::ParentDir)));
        assert_eq!(
            exe.file_name().and_then(|n| n.to_str()),
            Some("notepad.exe")
        );
    }

    #[test]
    fn test_system_parsing_helpers_and_dpi() {
        assert_eq!(dpi_to_scale_pct(96), Some(100));
        assert_eq!(dpi_to_scale_pct(144), Some(150));
        assert_eq!(dpi_to_scale_pct(192), Some(200));
        assert_eq!(dpi_to_scale_pct(0), None);
        assert_eq!(dpi_to_scale_pct(1000), None);

        let meminfo = "\
MemTotal:       16384000 kB\n\
MemFree:         2048000 kB\n\
MemAvailable:    8192000 kB\n";
        assert_eq!(parse_proc_meminfo_mb(meminfo), (16000, 8000));

        // Repli MemFree si MemAvailable absent, et bornage avail <= total
        let legacy_meminfo = "MemTotal: 4096 kB\nMemFree: 8192 kB\n";
        assert_eq!(parse_proc_meminfo_mb(legacy_meminfo), (4, 4));
        assert_eq!(parse_proc_meminfo_mb("garbage"), (0, 0));

        let os_rel = "\
NAME=\"Ubuntu\"\n\
PRETTY_NAME=\"Ubuntu 24.04.1 LTS\"\n";
        assert_eq!(
            parse_os_release_pretty_name(os_rel).as_deref(),
            Some("Ubuntu 24.04.1 LTS")
        );
        assert_eq!(
            parse_os_release_pretty_name("PRETTY_NAME='Arch Linux\x07'\n").as_deref(),
            Some("Arch Linux")
        );
        assert_eq!(parse_os_release_pretty_name("ID=linux\n"), None);

        assert_eq!(
            sanitize_dialog_text("Err\r\nLine2\x00\x1b", 64, false),
            "Err\nLine2"
        );
        assert_eq!(
            sanitize_dialog_text("Title\nInjected\tTab", 64, true),
            "Title Injected Tab"
        );
    }

    #[test]
    fn test_fnv1a64_standard_vectors() {
        assert_eq!(fnv1a64(b""), 0xcbf2_9ce4_8422_2325);
        assert_eq!(fnv1a64(b"foobar"), 0x8594_4171_f739_67e8);
    }

    #[test]
    fn test_native_platform_contract_smoke() {
        let p = native_platform();
        assert!(!p.terminate_pid_forcefully(0));
        assert!(!p.terminate_pid_forcefully(std::process::id()));
        assert!(!p.is_hwnd_hung(0));
        assert!(!p.is_hwnd_valid(0));
        let hw = p.collect_system_hardware_info();
        assert!(hw.cpu_threads >= 1);
        assert!(!hw.os_label.is_empty());
    }
}
