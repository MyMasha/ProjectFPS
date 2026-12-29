//! Interfaces système natives pour MashClient :
//! 1. Contrats extensibles (`PlatformUiBackend`, `TrayController`, `InstanceLock`) découplant les dialogues
//!    natifs, la zone de notification et le verrou d'instance unique des façades publiques.
//! 2. Boîtes de dialogue fichiers natives :
//!    - Windows : `comdlg32.dll` (`GetOpenFileNameW` / `GetSaveFileNameW`)
//!    - Linux/Unix : `zenity` puis repli `kdialog` (sans shell, arguments protégés par `--` / `--clé=valeur`)
//! 3. Icône de la zone de notification (`Shell_NotifyIconW` System Tray) et garde d'instance unique
//!    (`Local\MashClient_SingleInstance_Mutex`), avec menu contextuel natif et nettoyage garanti `NIM_DELETE`.

use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};

static UI_LANGUAGE_FR: AtomicBool = AtomicBool::new(false);

/// Définit la langue active (`"fr"` ou `"en"`) pour les dialogues fichiers natifs et le System Tray.
pub fn set_ui_language(language: &str) {
    let is_fr = crate::config::normalize_language(language) == "fr";
    UI_LANGUAGE_FR.store(is_fr, Ordering::Release);
}

/// Retourne `true` si la langue active de l'interface native est le français (`"fr"`).
pub fn is_ui_language_fr() -> bool {
    UI_LANGUAGE_FR.load(Ordering::Acquire)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct DialogLabels {
    pub jar_title: &'static str,
    pub jar_filter_label: &'static str,
    pub all_files_label: &'static str,
    pub open_profile_title: &'static str,
    pub save_profile_title: &'static str,
    pub profile_filter_label: &'static str,
    pub default_profile_filename: &'static str,
}

pub fn dialog_labels(is_fr: bool) -> DialogLabels {
    if is_fr {
        DialogLabels {
            jar_title: "Importer des mods Minecraft 1.8.9 (.jar)",
            jar_filter_label: "Mods Minecraft 1.8.9 (*.jar)",
            all_files_label: "Tous les fichiers (*.*)",
            open_profile_title: "Importer un profil MashClient (.json)",
            save_profile_title: "Exporter le profil MashClient (.json)",
            profile_filter_label: "Profil MashClient (*.json)",
            default_profile_filename: "MashClient_Profil.json",
        }
    } else {
        DialogLabels {
            jar_title: "Import Minecraft 1.8.9 mods (.jar)",
            jar_filter_label: "Minecraft 1.8.9 Mods (*.jar)",
            all_files_label: "All files (*.*)",
            open_profile_title: "Import MashClient profile (.json)",
            save_profile_title: "Export MashClient profile (.json)",
            profile_filter_label: "MashClient Profile (*.json)",
            default_profile_filename: "MashClient_Profile.json",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TrayLabels {
    pub tip_idle: &'static str,
    pub tip_running: &'static str,
    pub menu_open: &'static str,
    pub menu_quit: &'static str,
}

pub fn tray_labels(is_fr: bool) -> TrayLabels {
    if is_fr {
        TrayLabels {
            tip_idle: "MashClient",
            tip_running: "MashClient — En jeu (clic pour ouvrir)",
            menu_open: "Ouvrir MashClient",
            menu_quit: "Quitter MashClient",
        }
    } else {
        TrayLabels {
            tip_idle: "MashClient",
            tip_running: "MashClient — In game (click to open)",
            menu_open: "Open MashClient",
            menu_quit: "Quit MashClient",
        }
    }
}

/// Contrat extensible pour les boîtes de dialogue fichiers natives de la plateforme.
pub trait PlatformUiBackend: Send + Sync {
    fn pick_jar_files_dialog(&self) -> Vec<PathBuf>;
    fn pick_open_json_dialog(&self) -> Option<PathBuf>;
    fn pick_save_json_dialog(&self, default_name: &str) -> Option<PathBuf>;
}

/// Contrat extensible pour le contrôle de l'icône de zone de notification (System Tray).
pub trait TrayController {
    fn set_game_running_mode(&self, running: bool);
    fn set_language(&self, _language: &str) {}
    fn shutdown(&mut self);
}

/// Contrat extensible pour un verrou d'instance unique libérable explicitement (ex. avant auto-redémarrage).
pub trait InstanceLock {
    fn release(&mut self);
}

/// Implémentation native du backend UI (Win32 sous Windows, `zenity`/`kdialog` sous Linux/Unix).
pub struct NativeUiBackend;

static NATIVE_UI_BACKEND: NativeUiBackend = NativeUiBackend;

/// Retourne l'instance statique du backend UI natif via son contrat `PlatformUiBackend`.
#[inline]
pub fn native_ui_backend() -> &'static impl PlatformUiBackend {
    &NATIVE_UI_BACKEND
}

#[cfg_attr(not(windows), allow(dead_code))]
fn utf16_to_path_buf(units: &[u16]) -> PathBuf {
    #[cfg(windows)]
    {
        use std::ffi::OsString;
        use std::os::windows::ffi::OsStringExt;
        PathBuf::from(OsString::from_wide(units))
    }
    #[cfg(not(windows))]
    {
        PathBuf::from(String::from_utf16_lossy(units))
    }
}

/// Décode un tampon UTF-16 `OPENFILENAMEW` en mode fichier unique (s'arrête au premier `\0`),
/// évitant toute lecture de résidus du nom par défaut pré-rempli si l'utilisateur choisit un chemin plus court.
#[cfg_attr(not(windows), allow(dead_code))]
pub fn parse_ofn_single_buffer(buf: &[u16]) -> Option<PathBuf> {
    let end = buf.iter().position(|&c| c == 0).unwrap_or(buf.len());
    if end == 0 {
        return None;
    }
    Some(utf16_to_path_buf(&buf[..end]))
}

/// Décode un tampon UTF-16 `OPENFILENAMEW` (`OFN_EXPLORER | OFN_ALLOWMULTISELECT`) :
/// - Sélection simple : `"C:\\dossier\\fichier.jar\0\0"`
/// - Sélection multiple : `"C:\\dossier\0mod1.jar\0mod2.jar\0\0"`
#[cfg_attr(not(windows), allow(dead_code))]
pub fn parse_ofn_multiselect_buffer(buf: &[u16]) -> Vec<PathBuf> {
    let mut slices = buf.split(|&c| c == 0).take_while(|s| !s.is_empty());
    let Some(first) = slices.next() else {
        return Vec::new();
    };
    let first_path = utf16_to_path_buf(first);
    let mut rest = slices.peekable();
    if rest.peek().is_none() {
        return vec![first_path];
    }
    rest.map(|name| first_path.join(utf16_to_path_buf(name)))
        .collect()
}

/// Assainit un nom de fichier proposé pour une boîte de dialogue "Enregistrer sous" :
/// retire tout caractère de contrôle, séparateur de chemin, caractère interdit Windows ou préfixe `-`/`.`
/// susceptible d'être interprété comme option CLI ou traversée de répertoire.
pub fn sanitize_dialog_filename(raw: &str, fallback: &str) -> String {
    let mut out = String::with_capacity(raw.len().min(180));
    let mut char_count = 0usize;
    for ch in raw.chars() {
        if ch.is_control()
            || matches!(
                ch,
                '/' | '\\' | ':' | '*' | '?' | '"' | '<' | '>' | '|'
            )
        {
            continue;
        }
        if char_count >= 180 {
            break;
        }
        out.push(ch);
        char_count += 1;
    }
    let cleaned = out.trim().trim_start_matches(['.', '-']).trim();
    if cleaned.is_empty() {
        fallback.to_owned()
    } else {
        cleaned.to_owned()
    }
}

/// Parse une sortie texte d'un dialogue natif Unix (`zenity`/`kdialog`) en chemin unique sécurisé.
#[cfg_attr(windows, allow(dead_code))]
pub fn parse_single_dialog_path(stdout: &str) -> Option<PathBuf> {
    stdout
        .lines()
        .map(|l| l.trim_end_matches('\r'))
        .find(|l| !l.is_empty())
        .filter(|l| !l.chars().any(char::is_control))
        .map(PathBuf::from)
}

/// Parse une sortie texte multi-lignes d'un dialogue natif Unix (`zenity`/`kdialog`) en liste de chemins.
#[cfg_attr(windows, allow(dead_code))]
pub fn parse_line_delimited_paths(stdout: &str) -> Vec<PathBuf> {
    stdout
        .lines()
        .map(|l| l.trim_end_matches('\r'))
        .filter(|l| !l.is_empty() && !l.chars().any(char::is_control))
        .map(PathBuf::from)
        .collect()
}

/// Sélectionne dans un buffer `.ico` valide l'entrée correspondant idéalement à `preferred_dim` (ex. 32 px),
/// ou à défaut la première entrée valide, en vérifiant l'en-tête ICO et les bornes sans overflow.
#[cfg_attr(not(windows), allow(dead_code))]
pub fn select_ico_entry(ico: &[u8], preferred_dim: u8) -> Option<(usize, usize)> {
    if ico.len() < 22 {
        return None;
    }
    // En-tête ICONDIR : idReserved == 0, idType == 1 (icône)
    if ico[0] != 0 || ico[1] != 0 || u16::from_le_bytes([ico[2], ico[3]]) != 1 {
        return None;
    }
    let count = u16::from_le_bytes([ico[4], ico[5]]) as usize;
    let mut chosen: Option<(usize, usize)> = None;
    for entry in ico[6..].as_chunks::<16>().0.iter().take(count) {
        let size = u32::from_le_bytes([entry[8], entry[9], entry[10], entry[11]]) as usize;
        let offset = u32::from_le_bytes([entry[12], entry[13], entry[14], entry[15]]) as usize;
        if size > 0 && offset.checked_add(size).is_some_and(|end| end <= ico.len()) {
            if entry[0] == preferred_dim {
                return Some((offset, size));
            }
            if chosen.is_none() {
                chosen = Some((offset, size));
            }
        }
    }
    chosen
}

#[cfg(windows)]
#[allow(clippy::upper_case_acronyms)]
mod win32_dlg {
    use super::{
        dialog_labels, is_ui_language_fr, parse_ofn_multiselect_buffer, parse_ofn_single_buffer,
        sanitize_dialog_filename,
    };
    use crate::platform::{copy_utf16_bounded, encode_wide_filter, encode_wide_null};
    use core::ffi::c_void;
    use std::path::PathBuf;

    const OFN_NOCHANGEDIR: u32 = 0x0000_0008;
    const OFN_OVERWRITEPROMPT: u32 = 0x0000_0002;
    const OFN_ALLOWMULTISELECT: u32 = 0x0000_0200;
    const OFN_PATHMUSTEXIST: u32 = 0x0000_0800;
    const OFN_FILEMUSTEXIST: u32 = 0x0000_1000;
    const OFN_EXPLORER: u32 = 0x0008_0000;

    #[repr(C)]
    struct OPENFILENAMEW {
        l_struct_size: u32,
        hwnd_owner: *mut c_void,
        h_instance: *mut c_void,
        lpstr_filter: *const u16,
        lpstr_custom_filter: *mut u16,
        n_max_cust_filter: u32,
        n_filter_index: u32,
        lpstr_file: *mut u16,
        n_max_file: u32,
        lpstr_file_title: *mut u16,
        n_max_file_title: u32,
        lpstr_initial_dir: *const u16,
        lpstr_title: *const u16,
        flags: u32,
        n_file_offset: u16,
        n_file_extension: u16,
        lpstr_def_ext: *const u16,
        l_cust_data: isize,
        lpfn_hook: *const c_void,
        lp_template_name: *const u16,
        pv_reserved: *mut c_void,
        dw_reserved: u32,
        flags_ex: u32,
    }

    #[link(name = "comdlg32")]
    extern "system" {
        fn GetOpenFileNameW(lpofn: *mut OPENFILENAMEW) -> i32;
        fn GetSaveFileNameW(lpofn: *mut OPENFILENAMEW) -> i32;
    }

    #[link(name = "ole32")]
    extern "system" {
        fn CoInitializeEx(pvReserved: *mut c_void, dwCoInit: u32) -> i32;
        fn CoUninitialize();
    }

    struct ComStaGuard {
        should_uninit: bool,
    }

    impl ComStaGuard {
        fn enter() -> Self {
            const COINIT_APARTMENTTHREADED: u32 = 0x2;
            const COINIT_DISABLE_OLE1DDE: u32 = 0x4;
            let hr = unsafe {
                CoInitializeEx(
                    core::ptr::null_mut(),
                    COINIT_APARTMENTTHREADED | COINIT_DISABLE_OLE1DDE,
                )
            };
            // S_OK (0) ou S_FALSE (1) exigent tous deux un appel correspondant à CoUninitialize().
            Self {
                should_uninit: hr >= 0,
            }
        }
    }

    impl Drop for ComStaGuard {
        fn drop(&mut self) {
            if self.should_uninit {
                unsafe {
                    CoUninitialize();
                }
            }
        }
    }

    fn run_file_dialog(
        save: bool,
        filters: &[(&str, &str)],
        title: &str,
        def_ext: Option<&str>,
        initial_file: Option<&str>,
        buf_len: usize,
        flags: u32,
    ) -> Option<Vec<u16>> {
        if buf_len < 2 {
            return None;
        }
        let max_file = u32::try_from(buf_len).ok()?;
        let _com = ComStaGuard::enter();
        let filter = encode_wide_filter(filters);
        let title_w = encode_wide_null(title);
        let def_ext_w = def_ext.map(encode_wide_null);
        let mut file_buf = vec![0u16; buf_len];
        if let Some(name) = initial_file {
            copy_utf16_bounded(&mut file_buf, name, 240);
        }

        unsafe {
            let mut ofn: OPENFILENAMEW = core::mem::zeroed();
            ofn.l_struct_size = core::mem::size_of::<OPENFILENAMEW>() as u32;
            // Toujours null depuis un thread de travail pour éviter tout deadlock Win32 cross-thread.
            ofn.hwnd_owner = core::ptr::null_mut();
            ofn.lpstr_filter = filter.as_ptr();
            ofn.n_filter_index = 1;
            ofn.lpstr_file = file_buf.as_mut_ptr();
            ofn.n_max_file = max_file;
            ofn.lpstr_title = title_w.as_ptr();
            if let Some(ref ext) = def_ext_w {
                ofn.lpstr_def_ext = ext.as_ptr();
            }
            ofn.flags = flags;

            let ok = if save {
                GetSaveFileNameW(&mut ofn)
            } else {
                GetOpenFileNameW(&mut ofn)
            };
            (ok != 0).then_some(file_buf)
        }
    }

    pub fn open_jar_files() -> Vec<PathBuf> {
        let labels = dialog_labels(is_ui_language_fr());
        run_file_dialog(
            false,
            &[
                (labels.jar_filter_label, "*.jar"),
                (labels.all_files_label, "*.*"),
            ],
            labels.jar_title,
            None,
            None,
            32_768,
            OFN_EXPLORER
                | OFN_FILEMUSTEXIST
                | OFN_PATHMUSTEXIST
                | OFN_ALLOWMULTISELECT
                | OFN_NOCHANGEDIR,
        )
        .map(|buf| parse_ofn_multiselect_buffer(&buf))
        .unwrap_or_default()
    }

    pub fn open_json_profile() -> Option<PathBuf> {
        let labels = dialog_labels(is_ui_language_fr());
        run_file_dialog(
            false,
            &[
                (labels.profile_filter_label, "*.json"),
                (labels.all_files_label, "*.*"),
            ],
            labels.open_profile_title,
            None,
            None,
            4096,
            OFN_EXPLORER | OFN_FILEMUSTEXIST | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR,
        )
        .and_then(|buf| parse_ofn_single_buffer(&buf))
    }

    pub fn save_json_profile(default_name: &str) -> Option<PathBuf> {
        let labels = dialog_labels(is_ui_language_fr());
        let safe_name = sanitize_dialog_filename(default_name, labels.default_profile_filename);
        run_file_dialog(
            true,
            &[(labels.profile_filter_label, "*.json")],
            labels.save_profile_title,
            Some("json"),
            Some(&safe_name),
            4096,
            OFN_EXPLORER | OFN_OVERWRITEPROMPT | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR,
        )
        .and_then(|buf| parse_ofn_single_buffer(&buf))
    }
}

#[cfg(not(windows))]
mod unix_dlg {
    use super::{
        dialog_labels, is_ui_language_fr, parse_line_delimited_paths, parse_single_dialog_path,
        sanitize_dialog_filename,
    };
    use std::path::PathBuf;
    use std::process::{Command, Stdio};

    enum DialogExec {
        Selected(String),
        Cancelled,
        Unavailable,
    }

    fn has_graphical_session() -> bool {
        ["WAYLAND_DISPLAY", "DISPLAY"].into_iter().any(|var| {
            std::env::var_os(var).is_some_and(|val| !val.is_empty())
        })
    }

    fn run_dialog_tool(program: &str, args: &[&str]) -> DialogExec {
        match Command::new(program)
            .args(args)
            .stdin(Stdio::null())
            .stderr(Stdio::null())
            .output()
        {
            Ok(out) if out.status.success() => {
                DialogExec::Selected(String::from_utf8_lossy(&out.stdout).into_owned())
            }
            Ok(_) => DialogExec::Cancelled,
            Err(_) => DialogExec::Unavailable,
        }
    }

    pub fn open_jar_files() -> Vec<PathBuf> {
        if !has_graphical_session() {
            return Vec::new();
        }
        let labels = dialog_labels(is_ui_language_fr());
        let title_arg = format!("--title={}", labels.jar_title);
        let jar_filter_arg = format!("--file-filter={} | *.jar", labels.jar_filter_label);
        let all_filter_arg = format!("--file-filter={} | *", labels.all_files_label);
        match run_dialog_tool(
            "zenity",
            &[
                "--file-selection",
                "--multiple",
                "--separator=\n",
                &title_arg,
                &jar_filter_arg,
                &all_filter_arg,
            ],
        ) {
            DialogExec::Selected(out) => return parse_line_delimited_paths(&out),
            DialogExec::Cancelled => return Vec::new(),
            DialogExec::Unavailable => {}
        }

        let kdialog_filter = format!("*.jar|{}", labels.jar_filter_label);
        match run_dialog_tool(
            "kdialog",
            &[
                &title_arg,
                "--getopenfilename",
                "--multiple",
                "--separate-output",
                "--",
                ".",
                &kdialog_filter,
            ],
        ) {
            DialogExec::Selected(out) => parse_line_delimited_paths(&out),
            DialogExec::Cancelled | DialogExec::Unavailable => Vec::new(),
        }
    }

    pub fn open_json_profile() -> Option<PathBuf> {
        if !has_graphical_session() {
            return None;
        }
        let labels = dialog_labels(is_ui_language_fr());
        let title_arg = format!("--title={}", labels.open_profile_title);
        let json_filter_arg = format!("--file-filter={} | *.json", labels.profile_filter_label);
        let all_filter_arg = format!("--file-filter={} | *", labels.all_files_label);
        match run_dialog_tool(
            "zenity",
            &[
                "--file-selection",
                &title_arg,
                &json_filter_arg,
                &all_filter_arg,
            ],
        ) {
            DialogExec::Selected(out) => return parse_single_dialog_path(&out),
            DialogExec::Cancelled => return None,
            DialogExec::Unavailable => {}
        }

        let kdialog_filter = format!("*.json|{}", labels.profile_filter_label);
        match run_dialog_tool(
            "kdialog",
            &[
                &title_arg,
                "--getopenfilename",
                "--",
                ".",
                &kdialog_filter,
            ],
        ) {
            DialogExec::Selected(out) => parse_single_dialog_path(&out),
            DialogExec::Cancelled | DialogExec::Unavailable => None,
        }
    }

    pub fn save_json_profile(default_name: &str) -> Option<PathBuf> {
        if !has_graphical_session() {
            return None;
        }
        let labels = dialog_labels(is_ui_language_fr());
        let safe_name = sanitize_dialog_filename(default_name, labels.default_profile_filename);
        let title_arg = format!("--title={}", labels.save_profile_title);
        let filename_arg = format!("--filename={safe_name}");
        let json_filter_arg = format!("--file-filter={} | *.json", labels.profile_filter_label);
        match run_dialog_tool(
            "zenity",
            &[
                "--file-selection",
                "--save",
                "--confirm-overwrite",
                &title_arg,
                &filename_arg,
                &json_filter_arg,
            ],
        ) {
            DialogExec::Selected(out) => return parse_single_dialog_path(&out),
            DialogExec::Cancelled => return None,
            DialogExec::Unavailable => {}
        }

        let start_path = format!("./{safe_name}");
        let kdialog_filter = format!("*.json|{}", labels.profile_filter_label);
        match run_dialog_tool(
            "kdialog",
            &[
                &title_arg,
                "--getsavefilename",
                "--",
                &start_path,
                &kdialog_filter,
            ],
        ) {
            DialogExec::Selected(out) => parse_single_dialog_path(&out),
            DialogExec::Cancelled | DialogExec::Unavailable => None,
        }
    }
}

impl PlatformUiBackend for NativeUiBackend {
    fn pick_jar_files_dialog(&self) -> Vec<PathBuf> {
        #[cfg(windows)]
        {
            win32_dlg::open_jar_files()
        }
        #[cfg(not(windows))]
        {
            unix_dlg::open_jar_files()
        }
    }

    fn pick_open_json_dialog(&self) -> Option<PathBuf> {
        #[cfg(windows)]
        {
            win32_dlg::open_json_profile()
        }
        #[cfg(not(windows))]
        {
            unix_dlg::open_json_profile()
        }
    }

    fn pick_save_json_dialog(&self, default_name: &str) -> Option<PathBuf> {
        #[cfg(windows)]
        {
            win32_dlg::save_json_profile(default_name)
        }
        #[cfg(not(windows))]
        {
            unix_dlg::save_json_profile(default_name)
        }
    }
}

pub fn pick_jar_files_dialog() -> Vec<PathBuf> {
    native_ui_backend().pick_jar_files_dialog()
}

pub fn pick_open_json_dialog() -> Option<PathBuf> {
    native_ui_backend().pick_open_json_dialog()
}

pub fn pick_save_json_dialog(default_name: &str) -> Option<PathBuf> {
    native_ui_backend().pick_save_json_dialog(default_name)
}

#[cfg(windows)]
#[allow(clippy::upper_case_acronyms)]
mod tray_imp {
    use super::{
        is_ui_language_fr, select_ico_entry, set_ui_language, tray_labels, InstanceLock,
        TrayController,
    };
    use crate::platform::{copy_utf16_bounded, encode_wide_null};
    use crate::AppEvent;
    use core::ffi::c_void;
    use std::ptr::{null, null_mut};
    use std::sync::mpsc;
    use std::thread::JoinHandle;
    use std::time::Duration;
    use tao::event_loop::EventLoopProxy;

    type HWND = *mut c_void;
    type HANDLE = *mut c_void;
    type HINSTANCE = *mut c_void;
    type HICON = *mut c_void;
    type HCURSOR = *mut c_void;
    type HBRUSH = *mut c_void;
    type HMENU = *mut c_void;

    const ERROR_ALREADY_EXISTS: u32 = 183;

    const WM_DESTROY: u32 = 0x0002;
    const WM_NULL: u32 = 0x0000;
    const WM_LBUTTONUP: u32 = 0x0202;
    const WM_LBUTTONDBLCLK: u32 = 0x0203;
    const WM_RBUTTONUP: u32 = 0x0205;
    const WM_CONTEXTMENU: u32 = 0x007B;
    const WM_USER: u32 = 0x0400;
    const WM_APP: u32 = 0x8000;

    const WM_TRAY_CALLBACK: u32 = WM_USER + 42;
    const WM_TRAY_SET_GAME_RUNNING: u32 = WM_APP + 1;
    const WM_TRAY_SET_IDLE: u32 = WM_APP + 2;
    const WM_TRAY_WAKE_EXISTING: u32 = WM_APP + 3;
    const WM_TRAY_SET_LANG_EN: u32 = WM_APP + 4;
    const WM_TRAY_SET_LANG_FR: u32 = WM_APP + 5;
    const WM_TRAY_SHUTDOWN: u32 = WM_APP + 9;
    const NIN_BALLOONUSERCLICK: u32 = WM_USER + 5;

    const NIM_ADD: u32 = 0x0000_0000;
    const NIM_MODIFY: u32 = 0x0000_0001;
    const NIM_DELETE: u32 = 0x0000_0002;

    const NIF_MESSAGE: u32 = 0x0000_0001;
    const NIF_ICON: u32 = 0x0000_0002;
    const NIF_TIP: u32 = 0x0000_0004;

    const IMAGE_ICON: u32 = 1;
    const LR_DEFAULTSIZE: u32 = 0x0000_0040;

    const MF_STRING: u32 = 0x0000_0000;
    const MF_SEPARATOR: u32 = 0x0000_0800;
    const TPM_RIGHTBUTTON: u32 = 0x0002;
    const TPM_NONOTIFY: u32 = 0x0080;
    const TPM_RETURNCMD: u32 = 0x0100;
    const TPM_BOTTOMALIGN: u32 = 0x0020;

    const CMD_RESTORE: usize = 1001;
    const CMD_QUIT: usize = 1002;
    const TRAY_ICON_ID: u32 = 1;

    const TRAY_HOST_CLASS: &str = "MashClientTrayHiddenClass";
    const TRAY_HOST_TITLE: &str = "MashClientTrayHost";
    const SINGLE_INSTANCE_MUTEX: &str = "Local\\MashClient_SingleInstance_Mutex";

    static EMBEDDED_ICO: &[u8] = include_bytes!("../../assets/mashclient.ico");

    #[repr(C)]
    #[derive(Copy, Clone)]
    struct GUID {
        data1: u32,
        data2: u16,
        data3: u16,
        data4: [u8; 8],
    }

    #[repr(C)]
    struct NOTIFYICONDATAW {
        cb_size: u32,
        h_wnd: HWND,
        u_id: u32,
        u_flags: u32,
        u_callback_message: u32,
        h_icon: HICON,
        sz_tip: [u16; 128],
        dw_state: u32,
        dw_state_mask: u32,
        sz_info: [u16; 256],
        u_timeout_or_version: u32,
        sz_info_title: [u16; 64],
        dw_info_flags: u32,
        guid_item: GUID,
        h_balloon_icon: HICON,
    }

    #[repr(C)]
    struct WNDCLASSEXW {
        cb_size: u32,
        style: u32,
        lpfn_wnd_proc: Option<unsafe extern "system" fn(HWND, u32, usize, isize) -> isize>,
        cb_cls_extra: i32,
        cb_wnd_extra: i32,
        h_instance: HINSTANCE,
        h_icon: HICON,
        h_cursor: HCURSOR,
        hbr_background: HBRUSH,
        lpsz_menu_name: *const u16,
        lpsz_class_name: *const u16,
        h_icon_sm: HICON,
    }

    #[repr(C)]
    #[derive(Copy, Clone)]
    struct POINT {
        x: i32,
        y: i32,
    }

    #[repr(C)]
    struct MSG {
        hwnd: HWND,
        message: u32,
        w_param: usize,
        l_param: isize,
        time: u32,
        pt: POINT,
    }

    #[link(name = "kernel32")]
    extern "system" {
        fn GetModuleHandleW(lpModuleName: *const u16) -> HINSTANCE;
        fn CreateMutexW(
            lpMutexAttributes: *mut c_void,
            bInitialOwner: i32,
            lpName: *const u16,
        ) -> HANDLE;
        fn GetLastError() -> u32;
        fn CloseHandle(hObject: HANDLE) -> i32;
    }

    #[link(name = "user32")]
    extern "system" {
        fn RegisterClassExW(lpWndClass: *const WNDCLASSEXW) -> u16;
        fn CreateWindowExW(
            dwExStyle: u32,
            lpClassName: *const u16,
            lpWindowName: *const u16,
            dwStyle: u32,
            X: i32,
            Y: i32,
            nWidth: i32,
            nHeight: i32,
            hWndParent: HWND,
            hMenu: HMENU,
            hInstance: HINSTANCE,
            lpParam: *mut c_void,
        ) -> HWND;
        fn FindWindowW(lpClassName: *const u16, lpWindowName: *const u16) -> HWND;
        fn GetWindowThreadProcessId(hWnd: HWND, lpdwProcessId: *mut u32) -> u32;
        fn AllowSetForegroundWindow(dwProcessId: u32) -> i32;
        fn DefWindowProcW(hWnd: HWND, Msg: u32, wParam: usize, lParam: isize) -> isize;
        fn GetMessageW(lpMsg: *mut MSG, hWnd: HWND, wMsgFilterMin: u32, wMsgFilterMax: u32) -> i32;
        fn TranslateMessage(lpMsg: *const MSG) -> i32;
        fn DispatchMessageW(lpMsg: *const MSG) -> isize;
        fn PostMessageW(hWnd: HWND, Msg: u32, wParam: usize, lParam: isize) -> i32;
        fn PostQuitMessage(nExitCode: i32);
        fn DestroyWindow(hWnd: HWND) -> i32;
        fn SetWindowLongPtrW(hWnd: HWND, nIndex: i32, dwNewLong: isize) -> isize;
        fn GetWindowLongPtrW(hWnd: HWND, nIndex: i32) -> isize;
        fn LoadImageW(
            hInst: HINSTANCE,
            name: *const u16,
            type_: u32,
            cx: i32,
            cy: i32,
            fuLoad: u32,
        ) -> HICON;
        fn CreateIconFromResourceEx(
            presbits: *const u8,
            dwResSize: u32,
            fIcon: i32,
            dwVer: u32,
            cxDesired: i32,
            cyDesired: i32,
            Flags: u32,
        ) -> HICON;
        fn LoadIconW(hInstance: HINSTANCE, lpIconName: *const u16) -> HICON;
        fn DestroyIcon(hIcon: HICON) -> i32;
        fn CreatePopupMenu() -> HMENU;
        fn AppendMenuW(hMenu: HMENU, uFlags: u32, uIDNewItem: usize, lpNewItem: *const u16) -> i32;
        fn DestroyMenu(hMenu: HMENU) -> i32;
        fn GetCursorPos(lpPoint: *mut POINT) -> i32;
        fn SetForegroundWindow(hWnd: HWND) -> i32;
        fn TrackPopupMenu(
            hMenu: HMENU,
            uFlags: u32,
            x: i32,
            y: i32,
            nReserved: i32,
            hWnd: HWND,
            prcRect: *const c_void,
        ) -> i32;
        fn EndMenu() -> i32;
        fn RegisterWindowMessageW(lpString: *const u16) -> u32;
    }

    #[link(name = "shell32")]
    extern "system" {
        fn Shell_NotifyIconW(dwMessage: u32, lpData: *mut NOTIFYICONDATAW) -> i32;
    }

    const GWLP_USERDATA: i32 = -21;
    const WM_CANCELMODE: u32 = 0x001F;

    struct TrayWndState {
        proxy: EventLoopProxy<AppEvent>,
        h_icon: HICON,
        owns_icon: bool,
        taskbar_created_msg: u32,
        game_running: bool,
        is_fr: bool,
        menu_open: bool,
        pending_destroy: bool,
        shutting_down: bool,
    }

    impl TrayWndState {
        fn current_tip(&self) -> &'static str {
            let labels = tray_labels(self.is_fr);
            if self.game_running {
                labels.tip_running
            } else {
                labels.tip_idle
            }
        }
    }

    fn write_tip(dst: &mut [u16; 128], text: &str) {
        dst.fill(0);
        copy_utf16_bounded(dst, text, 127);
    }

    /// Réveille l'instance MashClient déjà ouverte (même masquée dans le System Tray en bas à droite),
    /// lui transfère le droit de premier plan Windows (`AllowSetForegroundWindow`) et lui demande de s'afficher.
    unsafe fn wake_existing_instance() {
        let class_name = encode_wide_null(TRAY_HOST_CLASS);
        let win_title = encode_wide_null(TRAY_HOST_TITLE);

        for _ in 0..16 {
            let hwnd = FindWindowW(class_name.as_ptr(), win_title.as_ptr());
            if !hwnd.is_null() {
                let mut pid: u32 = 0;
                let _ = GetWindowThreadProcessId(hwnd, &mut pid);
                if pid != 0 {
                    let _ = AllowSetForegroundWindow(pid);
                }
                let _ = PostMessageW(hwnd, WM_TRAY_WAKE_EXISTING, 0, 0);
                return;
            }
            std::thread::sleep(Duration::from_millis(50));
        }
    }

    /// Garde d'instance unique basée sur un Mutex nommé Windows (`Local\MashClient_SingleInstance_Mutex`).
    pub struct SingleInstanceGuard {
        handle_bits: usize,
    }

    impl SingleInstanceGuard {
        /// Tente d'acquérir le verrou d'instance unique.
        /// Retourne `None` si une instance de `MashClient.exe` tourne déjà (après l'avoir réveillée).
        pub fn acquire(wait_for_restart: bool) -> Option<Self> {
            let mutex_name = encode_wide_null(SINGLE_INSTANCE_MUTEX);
            let attempts = if wait_for_restart { 80 } else { 1 };

            for attempt in 0..attempts {
                let handle = unsafe { CreateMutexW(null_mut(), 0, mutex_name.as_ptr()) };
                let last_err = unsafe { GetLastError() };

                if handle.is_null() {
                    return Some(Self { handle_bits: 0 });
                }

                if last_err != ERROR_ALREADY_EXISTS {
                    return Some(Self {
                        handle_bits: handle as usize,
                    });
                }

                unsafe {
                    let _ = CloseHandle(handle);
                }

                if wait_for_restart && attempt + 1 < attempts {
                    std::thread::sleep(Duration::from_millis(50));
                    continue;
                }

                unsafe {
                    wake_existing_instance();
                }
                return None;
            }

            None
        }

        /// Libère explicitement le mutex juste avant un auto-redémarrage suite à une mise à jour.
        pub fn release(&mut self) {
            <Self as InstanceLock>::release(self);
        }
    }

    impl InstanceLock for SingleInstanceGuard {
        fn release(&mut self) {
            if self.handle_bits != 0 {
                unsafe {
                    let _ = CloseHandle(self.handle_bits as HANDLE);
                }
                self.handle_bits = 0;
            }
        }
    }

    impl Drop for SingleInstanceGuard {
        fn drop(&mut self) {
            <Self as InstanceLock>::release(self);
        }
    }

    unsafe fn load_mash_tray_icon(h_instance: HINSTANCE) -> (HICON, bool) {
        let embedded_res = LoadImageW(
            h_instance,
            std::ptr::without_provenance::<u16>(1),
            IMAGE_ICON,
            0,
            0,
            LR_DEFAULTSIZE,
        );
        if !embedded_res.is_null() {
            return (embedded_res, true);
        }

        if let Some((offset, size)) = select_ico_entry(EMBEDDED_ICO, 32) {
            if let Ok(res_size) = u32::try_from(size) {
                let icon = CreateIconFromResourceEx(
                    EMBEDDED_ICO[offset..].as_ptr(),
                    res_size,
                    1,
                    0x0003_0000,
                    32,
                    32,
                    0,
                );
                if !icon.is_null() {
                    return (icon, true);
                }
            }
        }

        (
            LoadIconW(null_mut(), std::ptr::without_provenance::<u16>(32512)),
            false,
        )
    }

    unsafe fn notify_tray(action: u32, hwnd: HWND, h_icon: HICON, tip: &str) {
        let mut nid: NOTIFYICONDATAW = core::mem::zeroed();
        nid.cb_size = core::mem::size_of::<NOTIFYICONDATAW>() as u32;
        nid.h_wnd = hwnd;
        nid.u_id = TRAY_ICON_ID;
        nid.u_flags = NIF_MESSAGE | NIF_ICON | NIF_TIP;
        nid.u_callback_message = WM_TRAY_CALLBACK;
        nid.h_icon = h_icon;
        write_tip(&mut nid.sz_tip, tip);
        let _ = Shell_NotifyIconW(action, &mut nid);
    }

    unsafe fn show_tray_context_menu(hwnd: HWND, proxy: &EventLoopProxy<AppEvent>, is_fr: bool) {
        let h_menu = CreatePopupMenu();
        if h_menu.is_null() {
            return;
        }
        let labels = tray_labels(is_fr);
        let open_lbl = encode_wide_null(labels.menu_open);
        let quit_lbl = encode_wide_null(labels.menu_quit);
        let _ = AppendMenuW(h_menu, MF_STRING, CMD_RESTORE, open_lbl.as_ptr());
        let _ = AppendMenuW(h_menu, MF_SEPARATOR, 0, null());
        let _ = AppendMenuW(h_menu, MF_STRING, CMD_QUIT, quit_lbl.as_ptr());

        let mut pt = POINT { x: 0, y: 0 };
        let _ = GetCursorPos(&mut pt);
        let _ = SetForegroundWindow(hwnd);
        let selected = TrackPopupMenu(
            h_menu,
            TPM_RIGHTBUTTON | TPM_BOTTOMALIGN | TPM_NONOTIFY | TPM_RETURNCMD,
            pt.x,
            pt.y,
            0,
            hwnd,
            null(),
        ) as usize;
        let _ = PostMessageW(hwnd, WM_NULL, 0, 0);
        let _ = DestroyMenu(h_menu);

        match selected {
            CMD_RESTORE => {
                let _ = proxy.send_event(AppEvent::TrayRestore);
            }
            CMD_QUIT => {
                let _ = proxy.send_event(AppEvent::TrayQuit);
            }
            _ => {}
        }
    }

    unsafe extern "system" fn tray_wnd_proc(
        hwnd: HWND,
        msg: u32,
        w_param: usize,
        l_param: isize,
    ) -> isize {
        let state_ptr = GetWindowLongPtrW(hwnd, GWLP_USERDATA) as *mut TrayWndState;
        if !state_ptr.is_null() {
            match msg {
                WM_TRAY_CALLBACK => {
                    match (l_param as u32) & 0xFFFF {
                        WM_LBUTTONUP | WM_LBUTTONDBLCLK | NIN_BALLOONUSERCLICK => {
                            let st = &*state_ptr;
                            if !st.shutting_down {
                                let _ = st.proxy.send_event(AppEvent::TrayRestore);
                            }
                        }
                        WM_RBUTTONUP | WM_CONTEXTMENU => {
                            let (proxy, is_fr) = {
                                let st = &mut *state_ptr;
                                if st.menu_open || st.shutting_down {
                                    return 0;
                                }
                                st.menu_open = true;
                                (st.proxy.clone(), st.is_fr)
                            };
                            // Emprunt de `TrayWndState` entièrement relâché avant la boucle modale TrackPopupMenu
                            // afin d'éviter tout aliasing `&mut` si Windows ré-entre dans `tray_wnd_proc`.
                            show_tray_context_menu(hwnd, &proxy, is_fr);
                            let post_ptr =
                                GetWindowLongPtrW(hwnd, GWLP_USERDATA) as *mut TrayWndState;
                            if !post_ptr.is_null() {
                                let should_destroy = {
                                    let st = &mut *post_ptr;
                                    st.menu_open = false;
                                    core::mem::take(&mut st.pending_destroy)
                                };
                                if should_destroy {
                                    let _ = DestroyWindow(hwnd);
                                }
                            }
                        }
                        _ => {}
                    }
                    return 0;
                }
                WM_TRAY_WAKE_EXISTING => {
                    let st = &*state_ptr;
                    if !st.shutting_down {
                        let _ = st.proxy.send_event(AppEvent::TrayRestore);
                    }
                    return 0;
                }
                WM_TRAY_SET_GAME_RUNNING | WM_TRAY_SET_IDLE => {
                    let st = &mut *state_ptr;
                    if !st.shutting_down {
                        st.game_running = msg == WM_TRAY_SET_GAME_RUNNING;
                        notify_tray(NIM_MODIFY, hwnd, st.h_icon, st.current_tip());
                    }
                    return 0;
                }
                WM_TRAY_SET_LANG_FR | WM_TRAY_SET_LANG_EN => {
                    let st = &mut *state_ptr;
                    if !st.shutting_down {
                        st.is_fr = msg == WM_TRAY_SET_LANG_FR;
                        notify_tray(NIM_MODIFY, hwnd, st.h_icon, st.current_tip());
                    }
                    return 0;
                }
                WM_TRAY_SHUTDOWN => {
                    let (h_icon, menu_open) = {
                        let st = &mut *state_ptr;
                        st.shutting_down = true;
                        if st.menu_open {
                            st.pending_destroy = true;
                        }
                        (st.h_icon, st.menu_open)
                    };
                    notify_tray(NIM_DELETE, hwnd, h_icon, "");
                    if menu_open {
                        let _ = EndMenu();
                        let _ = PostMessageW(hwnd, WM_CANCELMODE, 0, 0);
                    } else {
                        let _ = DestroyWindow(hwnd);
                    }
                    return 0;
                }
                WM_DESTROY => {
                    let h_icon = {
                        let st = &mut *state_ptr;
                        st.shutting_down = true;
                        st.h_icon
                    };
                    notify_tray(NIM_DELETE, hwnd, h_icon, "");
                    PostQuitMessage(0);
                    return 0;
                }
                _ => {
                    let st = &*state_ptr;
                    if st.taskbar_created_msg != 0 && msg == st.taskbar_created_msg {
                        if !st.shutting_down {
                            notify_tray(NIM_ADD, hwnd, st.h_icon, st.current_tip());
                        }
                        return 0;
                    }
                }
            }
        }
        DefWindowProcW(hwnd, msg, w_param, l_param)
    }

    pub struct SystemTray {
        hwnd_bits: usize,
        worker: Option<JoinHandle<()>>,
    }

    impl SystemTray {
        pub fn new(proxy: EventLoopProxy<AppEvent>) -> Self {
            let (tx, rx) = mpsc::channel::<usize>();
            let worker = match std::thread::Builder::new()
                .name("mashclient-tray".to_owned())
                .spawn(move || unsafe {
                let h_instance = GetModuleHandleW(null());
                let class_name = encode_wide_null(TRAY_HOST_CLASS);
                let win_title = encode_wide_null(TRAY_HOST_TITLE);
                let taskbar_msg_name = encode_wide_null("TaskbarCreated");
                let taskbar_created_msg = RegisterWindowMessageW(taskbar_msg_name.as_ptr());

                let mut wc: WNDCLASSEXW = core::mem::zeroed();
                wc.cb_size = core::mem::size_of::<WNDCLASSEXW>() as u32;
                wc.lpfn_wnd_proc = Some(tray_wnd_proc);
                wc.h_instance = h_instance;
                wc.lpsz_class_name = class_name.as_ptr();
                let _ = RegisterClassExW(&wc);

                let hwnd = CreateWindowExW(
                    0,
                    class_name.as_ptr(),
                    win_title.as_ptr(),
                    0,
                    0,
                    0,
                    0,
                    0,
                    null_mut(),
                    null_mut(),
                    h_instance,
                    null_mut(),
                );
                if hwnd.is_null() {
                    let _ = tx.send(0);
                    return;
                }

                let (h_icon, owns_icon) = load_mash_tray_icon(h_instance);
                let initial_is_fr = is_ui_language_fr();
                let state = Box::new(TrayWndState {
                    proxy,
                    h_icon,
                    owns_icon,
                    taskbar_created_msg,
                    game_running: false,
                    is_fr: initial_is_fr,
                    menu_open: false,
                    pending_destroy: false,
                    shutting_down: false,
                });
                let initial_tip = state.current_tip();
                let state_raw = Box::into_raw(state);
                let _ = SetWindowLongPtrW(hwnd, GWLP_USERDATA, state_raw as isize);

                notify_tray(NIM_ADD, hwnd, h_icon, initial_tip);
                let _ = tx.send(hwnd as usize);

                let mut msg: MSG = core::mem::zeroed();
                let mut loop_error = false;
                loop {
                    let ret = GetMessageW(&mut msg, null_mut(), 0, 0);
                    if ret == 0 {
                        break;
                    }
                    if ret < 0 {
                        loop_error = true;
                        break;
                    }
                    let _ = TranslateMessage(&msg);
                    let _ = DispatchMessageW(&msg);
                }

                notify_tray(NIM_DELETE, hwnd, h_icon, "");
                let _ = SetWindowLongPtrW(hwnd, GWLP_USERDATA, 0);
                if loop_error {
                    let _ = DestroyWindow(hwnd);
                }
                let boxed = Box::from_raw(state_raw);
                if boxed.owns_icon && !boxed.h_icon.is_null() {
                    let _ = DestroyIcon(boxed.h_icon);
                }
            }) {
                Ok(handle) => handle,
                Err(_) => {
                    return Self {
                        hwnd_bits: 0,
                        worker: None,
                    };
                }
            };

            let hwnd_bits = rx.recv_timeout(Duration::from_secs(5)).unwrap_or(0);
            Self {
                hwnd_bits,
                worker: Some(worker),
            }
        }

        pub fn set_game_running_mode(&self, running: bool) {
            <Self as TrayController>::set_game_running_mode(self, running);
        }

        pub fn set_language(&self, language: &str) {
            <Self as TrayController>::set_language(self, language);
        }

        /// Retire immédiatement l'icône de la zone de notification et ferme le thread Win32 associé.
        /// Idempotent : peut être appelé depuis `Event::LoopDestroyed` puis `Drop`.
        pub fn shutdown(&mut self) {
            <Self as TrayController>::shutdown(self);
        }
    }

    impl TrayController for SystemTray {
        fn set_game_running_mode(&self, running: bool) {
            if self.hwnd_bits != 0 {
                let msg = if running {
                    WM_TRAY_SET_GAME_RUNNING
                } else {
                    WM_TRAY_SET_IDLE
                };
                unsafe {
                    let _ = PostMessageW(self.hwnd_bits as HWND, msg, 0, 0);
                }
            }
        }

        fn set_language(&self, language: &str) {
            set_ui_language(language);
            if self.hwnd_bits != 0 {
                let msg = if is_ui_language_fr() {
                    WM_TRAY_SET_LANG_FR
                } else {
                    WM_TRAY_SET_LANG_EN
                };
                unsafe {
                    let _ = PostMessageW(self.hwnd_bits as HWND, msg, 0, 0);
                }
            }
        }

        fn shutdown(&mut self) {
            if self.hwnd_bits != 0 {
                unsafe {
                    let _ = PostMessageW(self.hwnd_bits as HWND, WM_TRAY_SHUTDOWN, 0, 0);
                }
                self.hwnd_bits = 0;
            }
            if let Some(handle) = self.worker.take() {
                let _ = handle.join();
            }
        }
    }

    impl Drop for SystemTray {
        fn drop(&mut self) {
            <Self as TrayController>::shutdown(self);
        }
    }
}

#[cfg(not(windows))]
mod tray_imp {
    use super::{set_ui_language, InstanceLock, TrayController};
    use crate::AppEvent;
    use tao::event_loop::EventLoopProxy;

    pub struct SingleInstanceGuard;

    impl SingleInstanceGuard {
        pub fn acquire(_wait_for_restart: bool) -> Option<Self> {
            Some(Self)
        }

        pub fn release(&mut self) {
            <Self as InstanceLock>::release(self);
        }
    }

    impl InstanceLock for SingleInstanceGuard {
        fn release(&mut self) {}
    }

    pub struct SystemTray;

    impl SystemTray {
        pub fn new(_proxy: EventLoopProxy<AppEvent>) -> Self {
            Self
        }

        pub fn set_game_running_mode(&self, running: bool) {
            <Self as TrayController>::set_game_running_mode(self, running);
        }

        pub fn set_language(&self, language: &str) {
            <Self as TrayController>::set_language(self, language);
        }

        pub fn shutdown(&mut self) {
            <Self as TrayController>::shutdown(self);
        }
    }

    impl TrayController for SystemTray {
        fn set_game_running_mode(&self, _running: bool) {}

        fn set_language(&self, language: &str) {
            set_ui_language(language);
        }

        fn shutdown(&mut self) {}
    }
}

pub use tray_imp::{SingleInstanceGuard, SystemTray};

#[cfg(test)]
mod tests {
    use super::*;
    use crate::platform::copy_utf16_bounded;

    fn encode_multi(parts: &[&str]) -> Vec<u16> {
        let mut out = Vec::new();
        for p in parts {
            out.extend(p.encode_utf16());
            out.push(0);
        }
        out.push(0);
        out
    }

    #[test]
    fn test_parse_ofn_single_and_multiselect() {
        let single = encode_multi(&[r"C:\Mods\OptiFine_1.8.9.jar"]);
        let res_single = parse_ofn_multiselect_buffer(&single);
        assert_eq!(res_single, vec![PathBuf::from(r"C:\Mods\OptiFine_1.8.9.jar")]);

        let multi = encode_multi(&[r"C:\Mods", "Patcher-1.8.9.jar", "ReplayMod.jar"]);
        let res_multi = parse_ofn_multiselect_buffer(&multi);
        assert_eq!(
            res_multi,
            vec![
                PathBuf::from(r"C:\Mods").join("Patcher-1.8.9.jar"),
                PathBuf::from(r"C:\Mods").join("ReplayMod.jar"),
            ]
        );

        assert!(parse_ofn_multiselect_buffer(&[]).is_empty());
        assert!(parse_ofn_multiselect_buffer(&[0, 0]).is_empty());
        assert_eq!(parse_ofn_single_buffer(&[]), None);
        assert_eq!(parse_ofn_single_buffer(&[0, b'a' as u16]), None);
    }

    #[test]
    fn test_parse_ofn_single_ignores_leftover_default_name_bytes() {
        let mut buf = vec![0u16; 64];
        copy_utf16_bounded(&mut buf, "VeryLongDefaultProfileName_1234567890.json", 60);
        let chosen: Vec<u16> = r"C:\a.json".encode_utf16().chain(core::iter::once(0)).collect();
        buf[..chosen.len()].copy_from_slice(&chosen);

        assert_eq!(
            parse_ofn_single_buffer(&buf),
            Some(PathBuf::from(r"C:\a.json"))
        );
    }

    #[test]
    fn test_copy_utf16_bounded_does_not_split_surrogate_pair() {
        let mut buf = vec![0u16; 8];
        copy_utf16_bounded(&mut buf, "aaa\u{1F600}", 4);
        assert_eq!(parse_ofn_single_buffer(&buf), Some(PathBuf::from("aaa")));
    }

    #[test]
    fn test_sanitize_dialog_filename_blocks_injection_and_traversal() {
        assert_eq!(
            sanitize_dialog_filename("--exec=evil.json", "fallback.json"),
            "exec=evil.json"
        );
        assert_eq!(
            sanitize_dialog_filename("../../etc/passwd", "fallback.json"),
            "etcpasswd"
        );
        assert_eq!(
            sanitize_dialog_filename("..---///\0\n\r", "fallback.json"),
            "fallback.json"
        );
        assert_eq!(
            sanitize_dialog_filename("PvP:Pro*Profile?.json", "fallback.json"),
            "PvPProProfile.json"
        );
        let long_name = format!("{}.json", "é".repeat(250));
        let sanitized = sanitize_dialog_filename(&long_name, "fallback.json");
        assert!(sanitized.chars().count() <= 180);
    }

    #[test]
    fn test_parse_unix_dialog_outputs() {
        assert_eq!(
            parse_single_dialog_path("/home/player/profile.json\r\n"),
            Some(PathBuf::from("/home/player/profile.json"))
        );
        assert_eq!(parse_single_dialog_path("\n\r\n"), None);
        assert_eq!(parse_single_dialog_path("/tmp/bad\x07file.json\n"), None);

        let paths = parse_line_delimited_paths(
            "/mods/a.jar\n\n/mods/b.jar\r\n/mods/bad\x1b.jar\n/mods/c.jar\n",
        );
        assert_eq!(
            paths,
            vec![
                PathBuf::from("/mods/a.jar"),
                PathBuf::from("/mods/b.jar"),
                PathBuf::from("/mods/c.jar"),
            ]
        );
    }

    #[test]
    fn test_select_ico_entry_valid_and_malformed() {
        // En-tête ICO minimal valide avec 2 entrées : 16x16 (offset 38, size 4) et 32x32 (offset 42, size 6)
        let mut ico = Vec::new();
        ico.extend_from_slice(&[0, 0, 1, 0, 2, 0]);
        // Entrée 0 : 16x16
        ico.extend_from_slice(&[16, 16, 0, 0, 1, 0, 32, 0]);
        ico.extend_from_slice(&4u32.to_le_bytes());
        ico.extend_from_slice(&38u32.to_le_bytes());
        // Entrée 1 : 32x32
        ico.extend_from_slice(&[32, 32, 0, 0, 1, 0, 32, 0]);
        ico.extend_from_slice(&6u32.to_le_bytes());
        ico.extend_from_slice(&42u32.to_le_bytes());
        ico.extend_from_slice(&[0u8; 10]);

        assert_eq!(select_ico_entry(&ico, 32), Some((42, 6)));
        assert_eq!(select_ico_entry(&ico, 48), Some((38, 4)));

        // Type invalide (curseur = 2 au lieu d'icône = 1)
        let mut bad_type = ico.clone();
        bad_type[2] = 2;
        assert_eq!(select_ico_entry(&bad_type, 32), None);

        // Overflow offset + size
        let mut overflow = vec![0, 0, 1, 0, 1, 0];
        overflow.extend_from_slice(&[32, 32, 0, 0, 1, 0, 32, 0]);
        overflow.extend_from_slice(&u32::MAX.to_le_bytes());
        overflow.extend_from_slice(&u32::MAX.to_le_bytes());
        assert_eq!(select_ico_entry(&overflow, 32), None);
        assert_eq!(select_ico_entry(&[0u8; 10], 32), None);
    }

    #[test]
    fn test_platform_ui_backend_trait_extensibility() {
        struct MockUiBackend;
        impl PlatformUiBackend for MockUiBackend {
            fn pick_jar_files_dialog(&self) -> Vec<PathBuf> {
                vec![PathBuf::from("mock.jar")]
            }
            fn pick_open_json_dialog(&self) -> Option<PathBuf> {
                Some(PathBuf::from("in.json"))
            }
            fn pick_save_json_dialog(&self, default_name: &str) -> Option<PathBuf> {
                Some(PathBuf::from(sanitize_dialog_filename(
                    default_name,
                    "default.json",
                )))
            }
        }

        let backend: &dyn PlatformUiBackend = &MockUiBackend;
        assert_eq!(backend.pick_jar_files_dialog(), vec![PathBuf::from("mock.jar")]);
        assert_eq!(backend.pick_open_json_dialog(), Some(PathBuf::from("in.json")));
        assert_eq!(
            backend.pick_save_json_dialog("--bad.json"),
            Some(PathBuf::from("bad.json"))
        );
    }

    #[test]
    fn test_dialog_and_tray_labels_respect_active_language() {
        let en_dlg = dialog_labels(false);
        assert_eq!(en_dlg.jar_title, "Import Minecraft 1.8.9 mods (.jar)");
        assert_eq!(en_dlg.open_profile_title, "Import MashClient profile (.json)");
        assert_eq!(en_dlg.save_profile_title, "Export MashClient profile (.json)");
        assert_eq!(en_dlg.default_profile_filename, "MashClient_Profile.json");

        let fr_dlg = dialog_labels(true);
        assert_eq!(fr_dlg.jar_title, "Importer des mods Minecraft 1.8.9 (.jar)");
        assert_eq!(fr_dlg.open_profile_title, "Importer un profil MashClient (.json)");
        assert_eq!(fr_dlg.save_profile_title, "Exporter le profil MashClient (.json)");
        assert_eq!(fr_dlg.default_profile_filename, "MashClient_Profil.json");

        let en_tray = tray_labels(false);
        assert_eq!(en_tray.tip_idle, "MashClient");
        assert_eq!(en_tray.tip_running, "MashClient — In game (click to open)");
        assert_eq!(en_tray.menu_open, "Open MashClient");
        assert_eq!(en_tray.menu_quit, "Quit MashClient");

        let fr_tray = tray_labels(true);
        assert_eq!(fr_tray.tip_idle, "MashClient");
        assert_eq!(fr_tray.tip_running, "MashClient — En jeu (clic pour ouvrir)");
        assert_eq!(fr_tray.menu_open, "Ouvrir MashClient");
        assert_eq!(fr_tray.menu_quit, "Quitter MashClient");

        set_ui_language("fr");
        assert!(is_ui_language_fr());
        set_ui_language("FR_CA");
        assert!(is_ui_language_fr());
        set_ui_language("en");
        assert!(!is_ui_language_fr());
        set_ui_language("unknown");
        assert!(!is_ui_language_fr());
    }
}
