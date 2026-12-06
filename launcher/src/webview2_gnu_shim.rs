//! Pont autonome WebView2Loader pour cross-compilation Windows GNU/GNULLVM :
//! - Embarque la DLL officielle signée Microsoft `WebView2Loader.dll` directement dans `MashClient.exe`
//!   afin de produire un exécutable 100 % autonome (fichier unique sans aucune DLL externe requise).
//! - Sur MSVC (`windows-latest`), ce module n'est pas compilé car `WebView2LoaderStatic.lib` est utilisé.

use core::ffi::{c_char, c_void, CStr};
use std::os::windows::ffi::OsStrExt;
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
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for &b in EMBEDDED_WEBVIEW2_LOADER_DLL {
        hash ^= u64::from(b);
        hash = hash.wrapping_mul(0x0000_0100_0000_01b3);
    }
    format!("WebView2Loader_{hash:016x}.dll")
}

fn matches_embedded_dll(path: &Path) -> bool {
    let expected_len = EMBEDDED_WEBVIEW2_LOADER_DLL.len() as u64;
    std::fs::symlink_metadata(path)
        .is_ok_and(|m| m.file_type().is_file() && m.len() == expected_len)
        && std::fs::read(path).is_ok_and(|bytes| bytes.as_slice() == EMBEDDED_WEBVIEW2_LOADER_DLL)
}

fn ensure_extracted_dll_at(dir: &Path) -> Option<PathBuf> {
    use std::io::Write;
    std::fs::create_dir_all(dir).ok()?;
    let file_name = embedded_dll_filename();
    let dll_path = dir.join(&file_name);

    if matches_embedded_dll(&dll_path) {
        return Some(dll_path);
    }

    let tmp_path = dir.join(format!("{file_name}.{}.tmp", std::process::id()));
    let _ = std::fs::remove_file(&tmp_path);
    let write_ok = std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&tmp_path)
        .and_then(|mut f| {
            f.write_all(EMBEDDED_WEBVIEW2_LOADER_DLL)?;
            f.flush()
        })
        .is_ok();
    if write_ok {
        let _ = std::fs::remove_file(&dll_path);
        if std::fs::rename(&tmp_path, &dll_path).is_err() {
            let _ = std::fs::remove_file(&tmp_path);
        }
    } else {
        let _ = std::fs::remove_file(&tmp_path);
    }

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

        let wide: Vec<u16> = path.as_os_str().encode_wide().chain(Some(0)).collect();
        unsafe {
            let mut hmod = if path.is_absolute() {
                LoadLibraryExW(
                    wide.as_ptr(),
                    core::ptr::null_mut(),
                    LOAD_LIBRARY_SEARCH_DLL_LOAD_DIR | LOAD_LIBRARY_SEARCH_SYSTEM32,
                )
            } else {
                core::ptr::null_mut()
            };
            if hmod.is_null() {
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

            if exports.compare.is_none()
                && exports.create_env.is_none()
                && exports.create_env_opts.is_none()
                && exports.get_ver.is_none()
                && exports.get_ver_opts.is_none()
            {
                let _ = FreeLibrary(hmod);
            }
            exports
        }
    })
}

#[no_mangle]
pub unsafe extern "system" fn CompareBrowserVersions(
    version1: *const u16,
    version2: *const u16,
    result: *mut i32,
) -> i32 {
    match load_exports().compare {
        Some(f) => unsafe { f(version1, version2, result) },
        None => E_FAIL,
    }
}

#[no_mangle]
pub unsafe extern "system" fn CreateCoreWebView2Environment(
    environment_created_handler: *mut c_void,
) -> i32 {
    match load_exports().create_env {
        Some(f) => unsafe { f(environment_created_handler) },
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
    match load_exports().create_env_opts {
        Some(f) => unsafe {
            f(
                browser_executable_folder,
                user_data_folder,
                environment_options,
                environment_created_handler,
            )
        },
        None => E_FAIL,
    }
}

#[no_mangle]
pub unsafe extern "system" fn GetAvailableCoreWebView2BrowserVersionString(
    browser_executable_folder: *const u16,
    version_info: *mut *mut u16,
) -> i32 {
    match load_exports().get_ver {
        Some(f) => unsafe { f(browser_executable_folder, version_info) },
        None => E_FAIL,
    }
}

#[no_mangle]
pub unsafe extern "system" fn GetAvailableCoreWebView2BrowserVersionStringWithOptions(
    browser_executable_folder: *const u16,
    environment_options: *mut c_void,
    version_info: *mut *mut u16,
) -> i32 {
    match load_exports().get_ver_opts {
        Some(f) => unsafe { f(browser_executable_folder, environment_options, version_info) },
        None => E_FAIL,
    }
}
