//! Pont autonome WebView2Loader pour cross-compilation Windows GNU/GNULLVM :
//! - Embarque la DLL officielle signée Microsoft `WebView2Loader.dll` directement dans `MashClient.exe`
//!   afin de produire un exécutable 100 % autonome (fichier unique sans aucune DLL externe requise).
//! - Sur MSVC (`windows-latest`), ce module n'est pas compilé car `WebView2LoaderStatic.lib` est utilisé.

use core::ffi::{c_char, c_void, CStr};
use std::path::{Path, PathBuf};
use std::sync::OnceLock;

const EMBEDDED_WEBVIEW2_LOADER_DLL: &[u8] =
    include_bytes!(concat!(env!("OUT_DIR"), "/WebView2Loader.dll"));

const E_FAIL: i32 = 0x8000_4005u32 as i32;

type FnCompareBrowserVersions =
    unsafe extern "system" fn(*const u16, *const u16, *mut i32) -> i32;
type FnCreateCoreWebView2Environment = unsafe extern "system" fn(*mut c_void) -> i32;
type FnCreateCoreWebView2EnvironmentWithOptions =
    unsafe extern "system" fn(*const u16, *const u16, *mut c_void, *mut c_void) -> i32;
type FnGetAvailableCoreWebView2BrowserVersionString =
    unsafe extern "system" fn(*const u16, *mut *mut u16) -> i32;
type FnGetAvailableCoreWebView2BrowserVersionStringWithOptions =
    unsafe extern "system" fn(*const u16, *mut c_void, *mut *mut u16) -> i32;

#[derive(Default)]
struct WebView2Exports {
    compare: Option<FnCompareBrowserVersions>,
    create_env: Option<FnCreateCoreWebView2Environment>,
    create_env_opts: Option<FnCreateCoreWebView2EnvironmentWithOptions>,
    get_ver: Option<FnGetAvailableCoreWebView2BrowserVersionString>,
    get_ver_opts: Option<FnGetAvailableCoreWebView2BrowserVersionStringWithOptions>,
}

impl WebView2Exports {
    fn is_empty(&self) -> bool {
        self.compare.is_none()
            && self.create_env.is_none()
            && self.create_env_opts.is_none()
            && self.get_ver.is_none()
            && self.get_ver_opts.is_none()
    }
}

const LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR: u32 = 0x0000_0100;
const LOAD_LIBRARY_SEARCH_SYSTEM32: u32 = 0x0000_0800;

#[link(name = "kernel32")]
extern "system" {
    fn LoadLibraryW(lpLibFileName: *const u16) -> *mut c_void;
    fn LoadLibraryExW(
        lpLibFileName: *const u16,
        hFile: *mut c_void,
        dwFlags: u32,
    ) -> *mut c_void;
    fn FreeLibrary(hLibModule: *mut c_void) -> i32;
    fn GetProcAddress(hModule: *mut c_void, lpProcName: *const c_char) -> *const c_void;
}

static EXPORTS: OnceLock<WebView2Exports> = OnceLock::new();

fn embedded_dll_filename() -> String {
    let hash = super::fnv1a64(EMBEDDED_WEBVIEW2_LOADER_DLL);
    format!("WebView2Loader_{hash:016x}.dll")
}

fn matches_embedded_dll(path: &Path) -> bool {
    let expected_len = EMBEDDED_WEBVIEW2_LOADER_DLL.len() as u64;
    std::fs::symlink_metadata(path)
        .is_ok_and(|m| m.file_type().is_file() && m.len() == expected_len)
        && std::fs::read(path).is_ok_and(|bytes| bytes.as_slice() == EMBEDDED_WEBVIEW2_LOADER_DLL)
}

fn is_safe_extraction_dir(dir: &Path) -> bool {
    let clean = super::strip_windows_verbatim_prefix(dir);
    if !clean.is_absolute() || super::is_unc_or_control_path(&clean.to_string_lossy()) {
        return false;
    }
    match std::fs::symlink_metadata(dir) {
        Ok(meta) => meta.file_type().is_dir(),
        Err(_) => true,
    }
}

fn ensure_extracted_dll_at(dir: &Path) -> Option<PathBuf> {
    if !is_safe_extraction_dir(dir) {
        return None;
    }
    std::fs::create_dir_all(dir).ok()?;
    if !std::fs::symlink_metadata(dir).is_ok_and(|m| m.file_type().is_dir()) {
        return None;
    }
    let file_name = embedded_dll_filename();
    let dll_path = dir.join(&file_name);

    if matches_embedded_dll(&dll_path) {
        return Some(dll_path);
    }

    let _ = crate::fs_utils::write_bytes_atomic(&dll_path, EMBEDDED_WEBVIEW2_LOADER_DLL, false);
    matches_embedded_dll(&dll_path).then_some(dll_path)
}

unsafe fn get_proc(hmod: *mut c_void, name: &CStr) -> Option<*const c_void> {
    let ptr = GetProcAddress(hmod, name.as_ptr());
    (!ptr.is_null()).then_some(ptr)
}

fn load_exports() -> &'static WebView2Exports {
    EXPORTS.get_or_init(|| {
        let primary_dir = crate::config::app_storage_dir().join("bin");
        let fallback_dir = PathBuf::from(crate::config::resolve_user_local_appdata())
            .join(".PureFPS")
            .join("bin");

        let Some(path) = ensure_extracted_dll_at(&primary_dir)
            .or_else(|| ensure_extracted_dll_at(&fallback_dir))
        else {
            return WebView2Exports::default();
        };

        let clean_path = super::strip_windows_verbatim_prefix(&path);
        if !clean_path.is_absolute()
            || super::is_unc_or_control_path(&clean_path.to_string_lossy())
        {
            return WebView2Exports::default();
        }
        let Some(wide) = super::encode_path_wide_null(&clean_path) else {
            return WebView2Exports::default();
        };

        unsafe {
            let mut hmod = LoadLibraryExW(
                wide.as_ptr(),
                core::ptr::null_mut(),
                LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_SYSTEM32,
            );
            if hmod.is_null() {
                // Repli pour anciens Windows 7 sans KB2533623 : `clean_path` est déjà vérifié absolu et non-UNC.
                hmod = LoadLibraryW(wide.as_ptr());
            }
            if hmod.is_null() {
                return WebView2Exports::default();
            }

            let exports = WebView2Exports {
                compare: get_proc(hmod, c"CompareBrowserVersions")
                    .map(|p| core::mem::transmute::<*const c_void, FnCompareBrowserVersions>(p)),
                create_env: get_proc(hmod, c"CreateCoreWebView2Environment").map(|p| {
                    core::mem::transmute::<*const c_void, FnCreateCoreWebView2Environment>(p)
                }),
                create_env_opts: get_proc(hmod, c"CreateCoreWebView2EnvironmentWithOptions").map(
                    |p| {
                        core::mem::transmute::<
                            *const c_void,
                            FnCreateCoreWebView2EnvironmentWithOptions,
                        >(p)
                    },
                ),
                get_ver: get_proc(hmod, c"GetAvailableCoreWebView2BrowserVersionString").map(
                    |p| {
                        core::mem::transmute::<
                            *const c_void,
                            FnGetAvailableCoreWebView2BrowserVersionString,
                        >(p)
                    },
                ),
                get_ver_opts: get_proc(
                    hmod,
                    c"GetAvailableCoreWebView2BrowserVersionStringWithOptions",
                )
                .map(|p| {
                    core::mem::transmute::<
                        *const c_void,
                        FnGetAvailableCoreWebView2BrowserVersionStringWithOptions,
                    >(p)
                }),
            };

            if exports.is_empty() {
                let _ = FreeLibrary(hmod);
            }
            // Note : lorsque les exports sont résolus, `hmod` reste intentionnellement chargé
            // pour la durée de vie du processus afin que les pointeurs `'static` dans `EXPORTS` restent valides.
            exports
        }
    })
}

fn safe_exports() -> Option<&'static WebView2Exports> {
    std::panic::catch_unwind(std::panic::AssertUnwindSafe(load_exports)).ok()
}

#[no_mangle]
pub unsafe extern "system" fn CompareBrowserVersions(
    version1: *const u16,
    version2: *const u16,
    result: *mut i32,
) -> i32 {
    match safe_exports().and_then(|e| e.compare) {
        Some(f) => f(version1, version2, result),
        None => E_FAIL,
    }
}

#[no_mangle]
pub unsafe extern "system" fn CreateCoreWebView2Environment(
    environment_created_handler: *mut c_void,
) -> i32 {
    match safe_exports().and_then(|e| e.create_env) {
        Some(f) => f(environment_created_handler),
        None => E_FAIL,
    }
}

#[no_mangle]
pub unsafe extern "system" fn CreateCoreWebView2EnvironmentWithOptions(
    browser_executable_folder: *const u16,
    user_data_folder: *const u16,
    environment_options: *mut c_void,
    environment_created_handler: *mut c_void,
) -> i32 {
    match safe_exports().and_then(|e| e.create_env_opts) {
        Some(f) => f(
            browser_executable_folder,
            user_data_folder,
            environment_options,
            environment_created_handler,
        ),
        None => E_FAIL,
    }
}

#[no_mangle]
pub unsafe extern "system" fn GetAvailableCoreWebView2BrowserVersionString(
    browser_executable_folder: *const u16,
    version_info: *mut *mut u16,
) -> i32 {
    match safe_exports().and_then(|e| e.get_ver) {
        Some(f) => f(browser_executable_folder, version_info),
        None => E_FAIL,
    }
}

#[no_mangle]
pub unsafe extern "system" fn GetAvailableCoreWebView2BrowserVersionStringWithOptions(
    browser_executable_folder: *const u16,
    environment_options: *mut c_void,
    version_info: *mut *mut u16,
) -> i32 {
    match safe_exports().and_then(|e| e.get_ver_opts) {
        Some(f) => f(browser_executable_folder, environment_options, version_info),
        None => E_FAIL,
    }
}
