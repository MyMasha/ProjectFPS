//! Boîtes de dialogue natives Windows (`comdlg32.dll` — `GetOpenFileNameW` / `GetSaveFileNameW`)
//! pour l'importation de mods `.jar` (sélection multiple) et l'import/export de profils `.json`,
//! sans aucune dépendance externe supplémentaire.

use std::path::PathBuf;

/// Décode un tampon UTF-16 `OPENFILENAMEW` en mode fichier unique (s'arrête au premier `\0`),
/// évitant toute lecture de résidus du nom par défaut pré-rempli si l'utilisateur choisit un chemin plus court.
#[cfg_attr(not(windows), allow(dead_code))]
pub fn parse_ofn_single_buffer(buf: &[u16]) -> Option<PathBuf> {
    let end = buf.iter().position(|&c| c == 0).unwrap_or(buf.len());
    if end == 0 {
        return None;
    }
    Some(PathBuf::from(String::from_utf16_lossy(&buf[..end])))
}

/// Décode un tampon UTF-16 `OPENFILENAMEW` (`OFN_EXPLORER | OFN_ALLOWMULTISELECT`) :
/// - Sélection simple : `"C:\\dossier\\fichier.jar\0\0"`
/// - Sélection multiple : `"C:\\dossier\0mod1.jar\0mod2.jar\0\0"`
#[cfg_attr(not(windows), allow(dead_code))]
pub fn parse_ofn_multiselect_buffer(buf: &[u16]) -> Vec<PathBuf> {
    let mut parts: Vec<String> = Vec::new();
    let mut start = 0usize;

    while start < buf.len() {
        let mut end = start;
        while end < buf.len() && buf[end] != 0 {
            end += 1;
        }
        if end == start {
            break;
        }
        let s = String::from_utf16_lossy(&buf[start..end]);
        parts.push(s);
        start = end + 1;
    }

    if parts.is_empty() {
        return Vec::new();
    }
    if parts.len() == 1 {
        return vec![PathBuf::from(&parts[0])];
    }

    let dir = PathBuf::from(&parts[0]);
    parts[1..].iter().map(|name| dir.join(name)).collect()
}

/// Copie une chaîne UTF-8 dans un tampon UTF-16 nul-terminé sans jamais couper une paire de surrogates
/// ni inclure de caractère NUL embarqué.
#[cfg_attr(not(windows), allow(dead_code))]
fn copy_utf16_bounded(dst: &mut [u16], text: &str, max_units: usize) {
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

#[cfg(windows)]
mod win32_dlg {
    use super::*;
    use core::ffi::c_void;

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

    fn wide_z(s: &str) -> Vec<u16> {
        let mut v: Vec<u16> = s.encode_utf16().collect();
        v.push(0);
        v
    }

    pub fn open_jar_files() -> Vec<PathBuf> {
        let _com = ComStaGuard::enter();
        let filter: Vec<u16> = "Mods Minecraft 1.8.9 (*.jar)\0*.jar\0Tous les fichiers (*.*)\0*.*\0\0"
            .encode_utf16()
            .collect();
        let title = wide_z("Importer des mods Minecraft 1.8.9 (.jar)");
        let mut file_buf = vec![0u16; 32_768];

        unsafe {
            let mut ofn: OPENFILENAMEW = core::mem::zeroed();
            ofn.l_struct_size = core::mem::size_of::<OPENFILENAMEW>() as u32;
            // Toujours null depuis un thread de travail pour éviter tout deadlock Win32 cross-thread.
            ofn.hwnd_owner = core::ptr::null_mut();
            ofn.lpstr_filter = filter.as_ptr();
            ofn.n_filter_index = 1;
            ofn.lpstr_file = file_buf.as_mut_ptr();
            ofn.n_max_file = file_buf.len() as u32;
            ofn.lpstr_title = title.as_ptr();
            ofn.flags = OFN_EXPLORER
                | OFN_FILEMUSTEXIST
                | OFN_PATHMUSTEXIST
                | OFN_ALLOWMULTISELECT
                | OFN_NOCHANGEDIR;

            if GetOpenFileNameW(&mut ofn) != 0 {
                parse_ofn_multiselect_buffer(&file_buf)
            } else {
                Vec::new()
            }
        }
    }

    pub fn open_json_profile() -> Option<PathBuf> {
        let _com = ComStaGuard::enter();
        let filter: Vec<u16> = "Profil MashClient (*.json)\0*.json\0Tous les fichiers (*.*)\0*.*\0\0"
            .encode_utf16()
            .collect();
        let title = wide_z("Importer un profil MashClient (.json)");
        let mut file_buf = vec![0u16; 4096];

        unsafe {
            let mut ofn: OPENFILENAMEW = core::mem::zeroed();
            ofn.l_struct_size = core::mem::size_of::<OPENFILENAMEW>() as u32;
            ofn.hwnd_owner = core::ptr::null_mut();
            ofn.lpstr_filter = filter.as_ptr();
            ofn.n_filter_index = 1;
            ofn.lpstr_file = file_buf.as_mut_ptr();
            ofn.n_max_file = file_buf.len() as u32;
            ofn.lpstr_title = title.as_ptr();
            ofn.flags = OFN_EXPLORER | OFN_FILEMUSTEXIST | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR;

            if GetOpenFileNameW(&mut ofn) != 0 {
                parse_ofn_single_buffer(&file_buf)
            } else {
                None
            }
        }
    }

    pub fn save_json_profile(default_name: &str) -> Option<PathBuf> {
        let _com = ComStaGuard::enter();
        let filter: Vec<u16> = "Profil MashClient (*.json)\0*.json\0\0"
            .encode_utf16()
            .collect();
        let title = wide_z("Exporter le profil MashClient (.json)");
        let def_ext = wide_z("json");
        let mut file_buf = vec![0u16; 4096];
        copy_utf16_bounded(&mut file_buf, default_name, 240);

        unsafe {
            let mut ofn: OPENFILENAMEW = core::mem::zeroed();
            ofn.l_struct_size = core::mem::size_of::<OPENFILENAMEW>() as u32;
            ofn.hwnd_owner = core::ptr::null_mut();
            ofn.lpstr_filter = filter.as_ptr();
            ofn.n_filter_index = 1;
            ofn.lpstr_file = file_buf.as_mut_ptr();
            ofn.n_max_file = file_buf.len() as u32;
            ofn.lpstr_title = title.as_ptr();
            ofn.lpstr_def_ext = def_ext.as_ptr();
            ofn.flags = OFN_EXPLORER | OFN_OVERWRITEPROMPT | OFN_PATHMUSTEXIST | OFN_NOCHANGEDIR;

            if GetSaveFileNameW(&mut ofn) != 0 {
                parse_ofn_single_buffer(&file_buf)
            } else {
                None
            }
        }
    }
}

#[cfg(windows)]
pub fn pick_jar_files_dialog() -> Vec<PathBuf> {
    win32_dlg::open_jar_files()
}

#[cfg(not(windows))]
pub fn pick_jar_files_dialog() -> Vec<PathBuf> {
    Vec::new()
}

#[cfg(windows)]
pub fn pick_open_json_dialog() -> Option<PathBuf> {
    win32_dlg::open_json_profile()
}

#[cfg(not(windows))]
pub fn pick_open_json_dialog() -> Option<PathBuf> {
    None
}

#[cfg(windows)]
pub fn pick_save_json_dialog(default_name: &str) -> Option<PathBuf> {
    win32_dlg::save_json_profile(default_name)
}

#[cfg(not(windows))]
pub fn pick_save_json_dialog(_default_name: &str) -> Option<PathBuf> {
    None
}

#[cfg(test)]
mod tests {
    use super::*;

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
    }

    #[test]
    fn test_parse_ofn_single_ignores_leftover_default_name_bytes() {
        // Simule un tampon pré-rempli avec un long nom par défaut suivi d'un chemin court écrit par GetSaveFileNameW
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
        // "aaa😀": 3 unités BMP + 2 unités surrogate = 5 unités ; avec limite 4, seul "aaa" doit être écrit
        copy_utf16_bounded(&mut buf, "aaa\u{1F600}", 4);
        assert_eq!(parse_ofn_single_buffer(&buf), Some(PathBuf::from("aaa")));
    }
}
