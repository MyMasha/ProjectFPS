//! Exécuteur autonome JVM 1.8.9 + Forge 11.15.1.2318 + MashClient 1.0.0 (OpenGL & Vulkan Bêta).
//! - Synchronise automatiquement `purefps-1.0.0.jar` (et le télécharge depuis GitHub Releases s'il manque ou est obsolète)
//! - Télécharge ou récupère automatiquement les bibliothèques Forge 1.8.9, `minecraft-1.8.9-client.jar` et l'index d'assets `1.8.json`
//! - Extrait les DLL natives LWJGL 2.9.4 / JInput / Twitch 64-bit
//! - Isolat dédié pour le mode Vulkan (Bêta) via Mesa3D Zink (`javaw.exe.local` + `GALLIUM_DRIVER=zink`)
//! - Émet une progression granulaire en 7 étapes (barre de chargement) et surveille tout blocage « Not Responding »
//!   via `IsHungAppWindow` + `ClientHangWatchdog.java` + chronologie de diagnostic détaillée.

use crate::config::{
    app_storage_dir, normalize_display_mode, prepare_seamless_launch_files, resolve_user_appdata,
    split_server_host_port, write_or_clear_quick_server_file, InstanceFlavor, LauncherPrefs,
    PureClientSettings,
};
pub use crate::diagnostics::{
    CrashReportInfo, DiagnosticItem, DiagnosticTimeline, LaunchProgressInfo, LAUNCH_CANCELLED,
};
use crate::fs_utils::{
    copy_file_atomic, ends_with_ci, extract_zip_entry_bounded, hex_encode_lower, is_hex_of_len,
    is_regular_file, is_zip_symlink, read_regular_file_head_lossy, read_regular_file_tail_lossy,
    replace_file_atomic, unique_part_path, write_text_atomic,
};
use crate::net::{build_no_redirect_agent, open_trusted_mc_download};
use crate::platform::is_unc_or_control_path;
use crate::runtimes::{ensure_vulkan_instance_initialized, prepare_isolated_vulkan_jre};
use crate::updater::{
    check_for_updates, download_and_install_update, extract_purefps_jar_semver,
    installed_mod_version, is_legacy_pre_v1_mod_version, parse_semver, UpdateCheckOutcome,
    LAUNCHER_VERSION,
};
use crate::AppEvent;
use std::collections::VecDeque;
use std::fs::File;
use std::io::{BufRead, BufReader, Read, Seek, SeekFrom, Write};
use std::path::{Component, Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::{Duration, Instant, SystemTime};
use tao::event_loop::EventLoopProxy;

const FALLBACK_PURECLIENT_JAR_NAME: &str = concat!("purefps-", env!("CARGO_PKG_VERSION"), ".jar");
const MAX_LIBRARY_DOWNLOAD_BYTES: u64 = 128 * 1024 * 1024;
const MAX_NATIVE_DLL_BYTES: u64 = 32 * 1024 * 1024;
const MAX_NATIVE_TOTAL_BYTES: u64 = 128 * 1024 * 1024;
const MAX_ASSET_COPY_DEPTH: usize = 16;
const MAX_CONSOLE_LINE_BYTES: usize = 16 * 1024;
const MAX_EPHEMERAL_TOKEN_BYTES: usize = 16 * 1024;
const EXPECTED_MC_189_CLIENT_SHA1: &str = "3870888a6c3d349d3771a3e9d16c9bf5e076b908";
const EXPECTED_ASSET_INDEX_18_SHA1: &str = "f6ad102bcaa53b1a58358f16e376d548d44933ec";
const EXPECTED_LOG4J_API_FIXED_SHA1: &str = "b61eaf2e64d8b0277e188262a8b771bbfa1502b3";
const EXPECTED_LOG4J_CORE_FIXED_SHA1: &str = "677991ea2d7426f76309a73739cecf609679492c";

/// Bibliothèques Minecraft 1.8.9 + Forge 11.15.1.2318 avec empreintes SHA-1 officielles épinglées.
/// Les bibliothèques Scala/Akka de Forge 1.8.9 acceptent à la fois l'empreinte du JAR direct sur
/// `maven.minecraftforge.net` et celle du JAR décompressé depuis `.pack.xz` par l'installateur Forge
/// (ainsi que l'artefact Maven Central officiel pour `scala-xml_2.11`).
const REQUIRED_LIBRARIES_189_FORGE: &[(&str, &[&str])] = &[
    (r"net\java\jinput\jinput\2.0.5\jinput-2.0.5.jar", &["39c7796b469a600f72380316f6b1f11db6c2c7c4"]),
    (r"net\java\jutils\jutils\1.0.0\jutils-1.0.0.jar", &["e12fe1fda814bd348c1579329c86943d2cd3c6a6"]),
    (r"org\lwjgl\lwjgl\lwjgl\2.9.4-nightly-20150209\lwjgl-2.9.4-nightly-20150209.jar", &["697517568c68e78ae0b4544145af031c81082dfe"]),
    (r"org\lwjgl\lwjgl\lwjgl_util\2.9.4-nightly-20150209\lwjgl_util-2.9.4-nightly-20150209.jar", &["d51a7c040a721d13efdfbd34f8b257b2df882ad0"]),
    (r"com\mojang\netty\1.8.8\netty-1.8.8.jar", &["0a796914d1c8a55b4da9f4a8856dd9623375d8bb"]),
    (r"oshi-project\oshi-core\1.1\oshi-core-1.1.jar", &["9ddf7b048a8d701be231c0f4f95fd986198fd2d8"]),
    (r"net\java\dev\jna\jna\3.4.0\jna-3.4.0.jar", &["803ff252fedbd395baffd43b37341dc4a150a554"]),
    (r"net\java\dev\jna\platform\3.4.0\platform-3.4.0.jar", &["e3f70017be8100d3d6923f50b3d2ee17714e9c13"]),
    (r"com\ibm\icu\icu4j-core-mojang\51.2\icu4j-core-mojang-51.2.jar", &["63d216a9311cca6be337c1e458e587f99d382b84"]),
    (r"net\sf\jopt-simple\jopt-simple\4.6\jopt-simple-4.6.jar", &["306816fb57cf94f108a43c95731b08934dcae15c"]),
    (r"com\paulscode\codecjorbis\20101023\codecjorbis-20101023.jar", &["c73b5636faf089d9f00e8732a829577de25237ee"]),
    (r"com\paulscode\codecwav\20101023\codecwav-20101023.jar", &["12f031cfe88fef5c1dd36c563c0a3a69bd7261da"]),
    (r"com\paulscode\libraryjavasound\20101123\libraryjavasound-20101123.jar", &["5c5e304366f75f9eaa2e8cca546a1fb6109348b3"]),
    (r"com\paulscode\librarylwjglopenal\20100824\librarylwjglopenal-20100824.jar", &["73e80d0794c39665aec3f62eee88ca91676674ef"]),
    (r"com\paulscode\soundsystem\20120107\soundsystem-20120107.jar", &["419c05fe9be71f792b2d76cfc9b67f1ed0fec7f6"]),
    (r"io\netty\netty-all\4.0.23.Final\netty-all-4.0.23.Final.jar", &["0294104aaf1781d6a56a07d561e792c5d0c95f45"]),
    (r"com\google\guava\guava\17.0\guava-17.0.jar", &["9c6ef172e8de35fd8d4d8783e4821e57cdef7445"]),
    (r"org\apache\commons\commons-lang3\3.3.2\commons-lang3-3.3.2.jar", &["90a3822c38ec8c996e84c16a3477ef632cbc87a3"]),
    (r"commons-io\commons-io\2.4\commons-io-2.4.jar", &["b1b6ea3b7e4aa4f492509a4952029cd8e48019ad"]),
    (r"commons-codec\commons-codec\1.9\commons-codec-1.9.jar", &["9ce04e34240f674bc72680f8b843b1457383161a"]),
    (r"com\google\code\gson\gson\2.2.4\gson-2.2.4.jar", &["a60a5e993c98c864010053cb901b7eab25306568"]),
    (r"com\mojang\authlib\1.5.21\authlib-1.5.21.jar", &["aefba0d5b53fbcb70860bc8046ab95d5854c07a5"]),
    (r"com\mojang\realms\1.7.59\realms-1.7.59.jar", &["9c6c59b742d8e038a15f64c1aa273a893a658424"]),
    (r"org\apache\commons\commons-compress\1.8.1\commons-compress-1.8.1.jar", &["a698750c16740fd5b3871425f4cb3bbaa87f529d"]),
    (r"org\apache\httpcomponents\httpclient\4.3.3\httpclient-4.3.3.jar", &["18f4247ff4572a074444572cee34647c43e7c9c7"]),
    (r"commons-logging\commons-logging\1.1.3\commons-logging-1.1.3.jar", &["f6f66e966c70a83ffbdb6f17a0919eaf7c8aca7f"]),
    (r"org\apache\httpcomponents\httpcore\4.3.2\httpcore-4.3.2.jar", &["31fbbff1ddbf98f3aa7377c94d33b0447c646b6e"]),
    (r"org\apache\logging\log4j\log4j-api\2.0-beta9-fixed\log4j-api-2.0-beta9-fixed.jar", &[EXPECTED_LOG4J_API_FIXED_SHA1]),
    (r"org\apache\logging\log4j\log4j-core\2.0-beta9-fixed\log4j-core-2.0-beta9-fixed.jar", &[EXPECTED_LOG4J_CORE_FIXED_SHA1]),
    (r"tv\twitch\twitch\6.5\twitch-6.5.jar", &["320a2dfd18513a5f41b4e75729df684488cbd925"]),
    (r"net\minecraftforge\forge\1.8.9-11.15.1.2318-1.8.9\forge-1.8.9-11.15.1.2318-1.8.9-universal.jar", &["beda619c465af293e63952dd573c137c17c0a4cd"]),
    (r"net\minecraft\launchwrapper\1.12\launchwrapper-1.12.jar", &["111e7bea9c968cdb3d06ef4632bf7ff0824d0f36"]),
    (r"org\ow2\asm\asm-all\5.0.3\asm-all-5.0.3.jar", &["4333508b8dd8ee72aa4e39afa713b3a74579b773"]),
    (r"jline\jline\2.13\jline-2.13.jar", &["2d9530d0a25daffaffda7c35037b046b627bb171"]),
    (r"com\typesafe\akka\akka-actor_2.11\2.3.3\akka-actor_2.11-2.3.3.jar", &["ed62e9fc709ca0f2ff1a3220daa8b70a2870078e", "25a86ccfdb6f6dfe08971f4825d0a01be83a6f2e"]),
    (r"com\typesafe\config\1.2.1\config-1.2.1.jar", &["f771f71fdae3df231bcd54d5ca2d57f0bf93f467", "7d7bc36df0989d72f2d5d057309675777acc528b"]),
    (r"org\scala-lang\scala-actors-migration_2.11\1.1.0\scala-actors-migration_2.11-1.1.0.jar", &["dfa8bc42b181d5b9f1a5dd147f8ae308b893eb6f", "8c9aaeeb68487ca519411a14068e1b4d69739207"]),
    (r"org\scala-lang\scala-compiler\2.11.1\scala-compiler-2.11.1.jar", &["56ea2e6c025e0821f28d73ca271218b8dd04926a", "1444992390544ba3780867a13ff696a89d7d1639"]),
    (r"org\scala-lang\plugins\scala-continuations-library_2.11\1.0.2\scala-continuations-library_2.11-1.0.2.jar", &["0e517c53a7e9acd6b1668c5a35eccbaa3bab9aac"]),
    (r"org\scala-lang\plugins\scala-continuations-plugin_2.11.1\1.0.2\scala-continuations-plugin_2.11.1-1.0.2.jar", &["f361a3283452c57fa30c1ee69448995de23c60f7"]),
    (r"org\scala-lang\scala-library\2.11.1\scala-library-2.11.1.jar", &["0e11da23da3eabab9f4777b9220e60d44c1aab6a", "1e4df76e835201c6eabd43adca89ab11f225f134"]),
    (r"org\scala-lang\scala-parser-combinators_2.11\1.0.1\scala-parser-combinators_2.11-1.0.1.jar", &["f05d7345bf5a58924f2837c6c1f4d73a938e1ff0", "a1cbbcbde1dcc614f4253ed1aa0b320bc78d8f1d"]),
    (r"org\scala-lang\scala-reflect\2.11.1\scala-reflect-2.11.1.jar", &["6580347e61cc7f8e802941e7fde40fa83b8badeb", "91ce0f0be20f4a536321724b4b3bbc6530ddcd88"]),
    (r"org\scala-lang\scala-swing_2.11\1.0.1\scala-swing_2.11-1.0.1.jar", &["b1cdd92bd47b1e1837139c1c53020e86bb9112ae", "d77152691dcf5bbdb00529af37aa7d3d887b3e63"]),
    (r"org\scala-lang\scala-xml_2.11\1.0.2\scala-xml_2.11-1.0.2.jar", &["7a80ec00aec122fba7cd4e0d4cdd87ff7e4cb6d0", "62736b01689d56b6d09a0164b7ef9da2b0b9633d", "820fbca7e524b530fdadc594c39d49a21ea0337e"]),
    (r"lzma\lzma\0.0.1\lzma-0.0.1.jar", &["521616dc7487b42bef0e803bd2fa3faf668101d7"]),
    (r"java3d\vecmath\1.5.2\vecmath-1.5.2.jar", &["79846ba34cbd89e2422d74d53752f993dcc2ccaf"]),
    (r"net\sf\trove4j\trove4j\3.0.3\trove4j-3.0.3.jar", &["42ccaf4761f0dfdfa805c9e340d99a755907e2dd"]),
    (r"com\mojang\minecraft\1.8.9\minecraft-1.8.9-client.jar", &[EXPECTED_MC_189_CLIENT_SHA1]),
];

const NATIVE_JARS_64: &[(&str, &[&str])] = &[
    (r"org\lwjgl\lwjgl\lwjgl-platform\2.9.4-nightly-20150209\lwjgl-platform-2.9.4-nightly-20150209-natives-windows.jar", &["b84d5102b9dbfabfeb5e43c7e2828d98a7fc80e0"]),
    (r"net\java\jinput\jinput-platform\2.0.5\jinput-platform-2.0.5-natives-windows.jar", &["385ee093e01f587f30ee1c8a2ee7d408fd732e16"]),
    (r"tv\twitch\twitch-platform\6.5\twitch-platform-6.5-natives-windows-64.jar", &["9fdd0fd5aed0817063dcf95b69349a171f447ebd"]),
    (r"tv\twitch\twitch-external-platform\4.5\twitch-external-platform-4.5-natives-windows-64.jar", &["c3cde57891b935d41b6680a9c5e1502eeab76d86"]),
];

const USER_AGENT: &str = concat!("MashClient/", env!("CARGO_PKG_VERSION"));

pub fn offline_uuid_hex(username: &str) -> String {
    let mut input = String::with_capacity("OfflinePlayer:".len() + username.len());
    input.push_str("OfflinePlayer:");
    input.push_str(username);
    let mut bytes = md5::compute(input.as_bytes()).0;
    bytes[6] = (bytes[6] & 0x0f) | 0x30;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    hex_encode_lower(&bytes)
}

/// Si le mod `purefps-*.jar` est absent ou plus ancien que le Launcher dans l'instance active,
/// tente de le récupérer automatiquement depuis GitHub Releases avant le lancement !
pub fn auto_fetch_mod_jar_if_needed(
    prefs: &LauncherPrefs,
    target_game_dir: &str,
    proxy: &EventLoopProxy<AppEvent>,
) {
    let launcher_ver = parse_semver(LAUNCHER_VERSION).unwrap_or((1, 0, 0));
    if installed_mod_version(target_game_dir).is_some_and(|v| v >= launcher_ver) {
        return;
    }

    if let Ok(UpdateCheckOutcome::Available(mut plan)) =
        check_for_updates(&prefs.github_repo, target_game_dir)
    {
        if plan.jar_asset.is_some() {
            plan.exe_asset = None;
            let _ = proxy.send_event(AppEvent::LogLine(format!(
                "[MashClient] Téléchargement automatique du mod MashClient v{}...",
                plan.version
            )));
            let _ = download_and_install_update(&plan, target_game_dir, proxy);
        }
    }
}

struct BestJarCandidate {
    is_legacy: bool,
    version: (u32, u32, u32),
    name: String,
    path: PathBuf,
}

pub fn sync_pureclient_jar(game_dir: &str) -> Result<String, String> {
    let mods_dir = Path::new(game_dir).join("mods");
    if let Ok(meta) = std::fs::symlink_metadata(&mods_dir) {
        if !meta.file_type().is_dir() {
            return Err("Dossier mods/ invalide (lien symbolique ou fichier non-dossier refusé).".to_owned());
        }
    }
    std::fs::create_dir_all(&mods_dir).map_err(|e| format!("Création dossier mods: {e}"))?;
    let launcher_ver = parse_semver(LAUNCHER_VERSION).unwrap_or((1, 0, 0));

    #[cfg_attr(not(debug_assertions), allow(unused_mut))]
    let mut search_dirs: Vec<PathBuf> = vec![app_storage_dir().join("updates"), mods_dir.clone()];
    // En build Release, on interdit le sideloading depuis le dossier de l'exécutable (ex: Téléchargements/) ou CWD.
    #[cfg(debug_assertions)]
    {
        if let Ok(exe) = std::env::current_exe() {
            if let Some(dir) = exe.parent() {
                search_dirs.push(dir.to_path_buf());
                search_dirs.push(dir.join("build").join("libs"));
                if let Some(parent) = dir.parent().and_then(|p| p.parent()) {
                    search_dirs.push(parent.to_path_buf());
                    search_dirs.push(parent.join("build").join("libs"));
                    if let Some(workspace_root) = parent.parent() {
                        search_dirs.push(workspace_root.to_path_buf());
                        search_dirs.push(workspace_root.join("build").join("libs"));
                    }
                }
            }
        }
        search_dirs.push(PathBuf::from("build").join("libs"));
        search_dirs.push(PathBuf::from("."));
    }

    let mut best_jar: Option<BestJarCandidate> = None;
    for dir in &search_dirs {
        let Ok(entries) = std::fs::read_dir(dir) else {
            continue;
        };
        for entry in entries.flatten() {
            if !entry.file_type().is_ok_and(|ft| ft.is_file()) {
                continue;
            }
            let path = entry.path();
            let os_name = entry.file_name();
            let name = os_name.to_string_lossy();
            if let Some(ver) = extract_purefps_jar_semver(&name) {
                let is_legacy = is_legacy_pre_v1_mod_version(ver, launcher_ver);
                let replace = match &best_jar {
                    None => true,
                    Some(cur) => {
                        // Une version publique non-legacy (1.x) a toujours priorité sur un ancien JAR 3.x/4.x hérité
                        if cur.is_legacy != is_legacy {
                            !is_legacy
                        } else {
                            ver > cur.version
                                || (ver == cur.version
                                    && cur.path.parent() == Some(mods_dir.as_path())
                                    && path.parent() != Some(mods_dir.as_path()))
                        }
                    }
                };
                if replace {
                    best_jar = Some(BestJarCandidate {
                        is_legacy,
                        version: ver,
                        name: name.into_owned(),
                        path,
                    });
                }
            }
        }
    }

    if let Some(BestJarCandidate {
        name: jar_name,
        path: src_path,
        ..
    }) = best_jar
    {
        if !has_valid_zip_magic(&src_path) {
            return Err(format!("Archive mod '{jar_name}' corrompue ou invalide."));
        }
        let target_jar = mods_dir.join(&jar_name);
        if let Ok(dst_meta) = std::fs::symlink_metadata(&target_jar) {
            if !dst_meta.file_type().is_file() {
                return Err(format!(
                    "Déploiement refusé pour '{jar_name}' : la cible dans mods/ n'est pas un fichier régulier."
                ));
            }
        }
        let same_file = src_path == target_jar
            || matches!(
                (std::fs::canonicalize(&src_path), std::fs::canonicalize(&target_jar)),
                (Ok(a), Ok(b)) if a == b
            );
        if !same_file {
            copy_file_atomic(&src_path, &target_jar)
                .map_err(|e| format!("Déploiement de {jar_name}: {e}"))?;
        }
        if let Ok(entries) = std::fs::read_dir(&mods_dir) {
            for entry in entries.flatten() {
                if !entry.file_type().is_ok_and(|ft| ft.is_file()) {
                    continue;
                }
                let os_name = entry.file_name();
                let name = os_name.to_string_lossy();
                if extract_purefps_jar_semver(&name).is_some() && name.as_ref() != jar_name {
                    let _ = std::fs::remove_file(entry.path());
                }
            }
        }
        return Ok(format!("{jar_name} actif ({})", src_path.display()));
    }

    Err(format!(
        "Archive {FALLBACK_PURECLIENT_JAR_NAME} introuvable (lancez une mise à jour dans l'onglet Paramètres)."
    ))
}

/// Implémentation FIPS 180-4 SHA-1 autonome (sans dépendance externe) pour vérifier les artefacts Mojang.
struct Sha1 {
    state: [u32; 5],
    buf: [u8; 64],
    buf_len: usize,
    total_bits: u64,
}

impl Sha1 {
    fn new() -> Self {
        Self {
            state: [0x67452301, 0xefcdab89, 0x98badcfe, 0x10325476, 0xc3d2e1f0],
            buf: [0u8; 64],
            buf_len: 0,
            total_bits: 0,
        }
    }

    fn compress(&mut self, block: &[u8; 64]) {
        let mut w = [0u32; 80];
        let (words, _) = block.as_chunks::<4>();
        for (wi, &chunk) in w[..16].iter_mut().zip(words) {
            *wi = u32::from_be_bytes(chunk);
        }
        for i in 16..80 {
            w[i] = (w[i - 3] ^ w[i - 8] ^ w[i - 14] ^ w[i - 16]).rotate_left(1);
        }
        let [mut a, mut b, mut c, mut d, mut e] = self.state;
        for (i, &wi) in w.iter().enumerate() {
            let (f, k) = match i {
                0..=19 => ((b & c) | ((!b) & d), 0x5a827999u32),
                20..=39 => (b ^ c ^ d, 0x6ed9eba1u32),
                40..=59 => ((b & c) | (b & d) | (c & d), 0x8f1bbcdcu32),
                _ => (b ^ c ^ d, 0xca62c1d6u32),
            };
            let temp = a
                .rotate_left(5)
                .wrapping_add(f)
                .wrapping_add(e)
                .wrapping_add(k)
                .wrapping_add(wi);
            e = d;
            d = c;
            c = b.rotate_left(30);
            b = a;
            a = temp;
        }
        for (st, delta) in self.state.iter_mut().zip([a, b, c, d, e]) {
            *st = st.wrapping_add(delta);
        }
    }

    fn update(&mut self, mut data: &[u8]) {
        self.total_bits = self.total_bits.wrapping_add((data.len() as u64) * 8);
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

    fn finalize_hex(mut self) -> String {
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

        let mut digest = [0u8; 20];
        for (dst, word) in digest.as_chunks_mut::<4>().0.iter_mut().zip(self.state) {
            *dst = word.to_be_bytes();
        }
        hex_encode_lower(&digest)
    }
}

fn sha1_file_hex(path: &Path) -> Result<String, String> {
    let mut f = File::open(path).map_err(|e| format!("Lecture SHA-1 {}: {e}", path.display()))?;
    let mut hasher = Sha1::new();
    let mut buf = [0u8; 64 * 1024];
    loop {
        let n = f
            .read(&mut buf)
            .map_err(|e| format!("Calcul SHA-1 {}: {e}", path.display()))?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
    }
    Ok(hasher.finalize_hex())
}

fn has_valid_zip_magic(path: &Path) -> bool {
    if !is_regular_file(path) {
        return false;
    }
    let Ok(mut f) = File::open(path) else {
        return false;
    };
    let mut magic = [0u8; 4];
    f.read_exact(&mut magic).is_ok() && &magic == b"PK\x03\x04"
}

/// Vérifie qu'une archive `log4j-core` ne contient PAS d'implémentation JNDI active dans `JndiLookup.class` (CVE-2021-44228).
/// Les builds officiels corrigés MultiMC (`2.0-beta9-fixed`) conservent un stub inoffensif (`return null;`) sans aucune
/// référence à `javax/naming/InitialContext`, contrairement au JAR vulnérable d'origine.
/// Retourne `true` (rejet par sécurité) si `JndiLookup.class` référence JNDI ou si l'archive ZIP est illisible.
fn jar_has_vulnerable_jndi_lookup(path: &Path) -> bool {
    const TARGET_SUFFIX: &str = "jndilookup.class";
    const MAX_LOG4J_ENTRIES: usize = 65_536;
    if !is_regular_file(path) {
        return true;
    }
    let Ok(f) = File::open(path) else {
        return true;
    };
    let Ok(mut archive) = zip::ZipArchive::new(f) else {
        return true;
    };
    if archive.len() > MAX_LOG4J_ENTRIES {
        return true;
    }
    for i in 0..archive.len() {
        let Ok(entry) = archive.by_index(i) else {
            return true;
        };
        if ends_with_ci(entry.name(), TARGET_SUFFIX) {
            if is_zip_symlink(&entry) || entry.size() > 64 * 1024 {
                return true;
            }
            let mut bytes = Vec::with_capacity(entry.size().min(64 * 1024) as usize);
            if entry.take(64 * 1024 + 1).read_to_end(&mut bytes).is_err() || bytes.len() > 64 * 1024
            {
                return true;
            }
            if bytes.windows(b"javax/naming".len()).any(|w| w == b"javax/naming")
                || bytes
                    .windows(b"InitialContext".len())
                    .any(|w| w == b"InitialContext")
            {
                return true;
            }
        }
    }
    false
}

fn is_valid_library_file(path: &Path, is_log4j_core: bool, expected_sha1s: &[&str]) -> bool {
    if !std::fs::symlink_metadata(path).is_ok_and(|m| m.file_type().is_file() && m.len() > 64) {
        return false;
    }
    if is_log4j_core && jar_has_vulnerable_jndi_lookup(path) {
        return false;
    }
    if !expected_sha1s.is_empty() {
        let Ok(got) = sha1_file_hex(path) else {
            return false;
        };
        if !expected_sha1s
            .iter()
            .any(|want| got.eq_ignore_ascii_case(want))
        {
            return false;
        }
    }
    true
}

fn build_download_agent() -> Result<ureq::Agent, String> {
    build_no_redirect_agent(12, 90, 10)
}

fn download_file_to_path(
    agent: &ureq::Agent,
    url: &str,
    dst: &Path,
    expected_sha1s: &[&str],
) -> Result<(), String> {
    let resp = open_trusted_mc_download(agent, url, USER_AGENT)?;
    if let Some(cl) = resp
        .header("Content-Length")
        .and_then(|s| s.parse::<u64>().ok())
    {
        if cl > MAX_LIBRARY_DOWNLOAD_BYTES {
            return Err(format!("Remote file exceeds size limit for {url}"));
        }
    }
    if let Some(parent) = dst.parent() {
        std::fs::create_dir_all(parent).map_err(|e| e.to_string())?;
    }
    let tmp = unique_part_path(dst);
    let mut reader = resp.into_reader();
    let mut out = std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(&tmp)
        .map_err(|e| e.to_string())?;
    let mut buf = [0u8; 64 * 1024];
    let mut written: u64 = 0;
    let mut magic = [0u8; 4];
    let mut magic_len = 0usize;
    let mut hasher = (!expected_sha1s.is_empty()).then(Sha1::new);

    let stream_res: Result<(), String> = (|| {
        loop {
            let n = reader.read(&mut buf).map_err(|e| e.to_string())?;
            if n == 0 {
                break;
            }
            written = written.saturating_add(n as u64);
            if written > MAX_LIBRARY_DOWNLOAD_BYTES {
                return Err(format!("Size limit exceeded while downloading {url}"));
            }
            if magic_len < 4 {
                let take = (4 - magic_len).min(n);
                magic[magic_len..magic_len + take].copy_from_slice(&buf[..take]);
                magic_len += take;
            }
            if let Some(ref mut h) = hasher {
                h.update(&buf[..n]);
            }
            out.write_all(&buf[..n]).map_err(|e| e.to_string())?;
        }
        out.flush().map_err(|e| e.to_string())
    })();
    drop(out);
    if let Err(e) = stream_res {
        let _ = std::fs::remove_file(&tmp);
        return Err(e);
    }

    let is_jar = dst
        .extension()
        .and_then(|e| e.to_str())
        .is_some_and(|e| e.eq_ignore_ascii_case("jar"));
    if written == 0 || (is_jar && written < 64) {
        let _ = std::fs::remove_file(&tmp);
        return Err(format!("Empty or truncated download from {url}"));
    }
    if is_jar && (magic_len < 4 || &magic != b"PK\x03\x04") {
        let _ = std::fs::remove_file(&tmp);
        return Err(format!("Invalid JAR header received from {url}"));
    }
    if let Some(h) = hasher {
        let got_sha1 = h.finalize_hex();
        if !expected_sha1s
            .iter()
            .any(|want| got_sha1.eq_ignore_ascii_case(want))
        {
            let _ = std::fs::remove_file(&tmp);
            return Err(format!(
                "SHA-1 integrity mismatch for {url} (expected one of {}, got {got_sha1})",
                expected_sha1s.join("/")
            ));
        }
    }

    replace_file_atomic(&tmp, dst).map_err(|e| e.to_string())
}

fn copy_dir_tree_missing(src_dir: &Path, dst_dir: &Path) {
    copy_dir_tree_missing_depth(src_dir, dst_dir, 0);
}

fn copy_dir_tree_missing_depth(src_dir: &Path, dst_dir: &Path, depth: usize) {
    if depth >= MAX_ASSET_COPY_DEPTH {
        return;
    }
    if std::fs::symlink_metadata(dst_dir).is_ok_and(|m| m.file_type().is_symlink()) {
        return;
    }
    let Ok(entries) = std::fs::read_dir(src_dir) else {
        return;
    };
    let _ = std::fs::create_dir_all(dst_dir);
    for entry in entries.flatten() {
        let Ok(ty) = entry.file_type() else {
            continue;
        };
        if ty.is_symlink() {
            continue;
        }
        let src_path = entry.path();
        let dst_path = dst_dir.join(entry.file_name());
        if ty.is_dir() {
            copy_dir_tree_missing_depth(&src_path, &dst_path, depth + 1);
        } else if ty.is_file() && std::fs::symlink_metadata(&dst_path).is_err() {
            let _ = copy_file_atomic(&src_path, &dst_path);
        }
    }
}

fn build_library_candidate_urls(rel_url: &str) -> Vec<String> {
    let mut candidate_urls: Vec<String> = Vec::new();
    if rel_url.ends_with("minecraft-1.8.9-client.jar") {
        candidate_urls.push(
            "https://piston-data.mojang.com/v1/objects/3870888a6c3d349d3771a3e9d16c9bf5e076b908/client.jar"
                .to_owned(),
        );
        candidate_urls.push(
            "https://launcher.mojang.com/v1/objects/3870888a6c3d349d3771a3e9d16c9bf5e076b908/client.jar"
                .to_owned(),
        );
    } else if rel_url.ends_with("log4j-api-2.0-beta9-fixed.jar") {
        // Release officielle MultiMC/log4j-beta9 vérifiée par empreinte SHA-1 épinglée
        candidate_urls.push(
            "https://github.com/MultiMC/log4j-beta9/releases/download/fixed/log4j-api-2.0-beta9-fixed.jar"
                .to_owned(),
        );
        candidate_urls.push(format!("https://files.multimc.org/maven/{rel_url}"));
    } else if rel_url.ends_with("log4j-core-2.0-beta9-fixed.jar") {
        // Release officielle MultiMC/log4j-beta9 (JndiLookup neutralisé) vérifiée par SHA-1 épinglée + contrôle bytecode
        candidate_urls.push(
            "https://github.com/MultiMC/log4j-beta9/releases/download/fixed/log4j-core-2.0-beta9-fixed.jar"
                .to_owned(),
        );
        candidate_urls.push(format!("https://files.multimc.org/maven/{rel_url}"));
    } else {
        // Uniquement les dépôts officiels Mojang / Forge / Maven Central (aucun miroir tiers ni repli Log4Shell non corrigé)
        candidate_urls.push(format!("https://libraries.minecraft.net/{rel_url}"));
        candidate_urls.push(format!("https://maven.minecraftforge.net/{rel_url}"));
        candidate_urls.push(format!("https://repo1.maven.org/maven2/{rel_url}"));
        // Sur Maven Central, scala-xml / scala-parser-combinators / scala-swing sont publiés sous org/scala-lang/modules/
        if let Some(rest) = rel_url.strip_prefix("org/scala-lang/") {
            if rest.starts_with("scala-xml_2.11/")
                || rest.starts_with("scala-parser-combinators_2.11/")
                || rest.starts_with("scala-swing_2.11/")
            {
                candidate_urls.push(format!(
                    "https://repo1.maven.org/maven2/org/scala-lang/modules/{rest}"
                ));
            }
        }
    }
    candidate_urls
}

fn copy_cached_file_to_dst(src: &Path, dst: &Path) -> bool {
    if !is_regular_file(src) {
        return false;
    }
    if let Some(parent) = dst.parent() {
        if std::fs::create_dir_all(parent).is_err() {
            return false;
        }
    }
    copy_file_atomic(src, dst).is_ok()
}

/// Ensures 100% standalone availability of all 1.8.9 + Forge 11.15.1.2318 libraries,
/// 64-bit natives, `minecraft-1.8.9-client.jar`, and `assets/indexes/1.8.json` + `assets/objects`.
pub fn ensure_standalone_189_files(
    libraries_dir: &str,
    assets_dir: &str,
    proxy: &EventLoopProxy<AppEvent>,
    timeline: &Arc<DiagnosticTimeline>,
) -> Result<(), String> {
    let lib_root = Path::new(libraries_dir);
    std::fs::create_dir_all(lib_root)
        .map_err(|e| format!("Failed to create libraries directory: {e}"))?;

    let appdata = resolve_user_appdata();
    let default_mc_root = PathBuf::from(&appdata).join(".minecraft");
    let local_lib_caches = [
        default_mc_root.join("libraries"),
        PathBuf::from(&appdata).join("MashClient").join("libraries"),
    ];

    let total_libs = (REQUIRED_LIBRARIES_189_FORGE.len() + NATIVE_JARS_64.len()).max(1);
    let mut downloaded_libs = 0usize;
    let mut cached_libs = 0usize;

    timeline.emit_progress(
        proxy,
        2,
        12,
        format!("Vérification des bibliothèques (0/{total_libs})"),
        "Contrôle des archives Minecraft 1.8.9 + Forge...",
        true,
    );

    let mut http_agent: Option<ureq::Agent> = None;

    for (lib_idx, &(rel, pinned_sha1s)) in REQUIRED_LIBRARIES_189_FORGE
        .iter()
        .chain(NATIVE_JARS_64.iter())
        .enumerate()
    {
        timeline.check_cancelled()?;
        let rel_os = rel.replace('\\', std::path::MAIN_SEPARATOR_STR);
        let dst = lib_root.join(&rel_os);
        let file_label = Path::new(&rel_os)
            .file_name()
            .map(|n| n.to_string_lossy().into_owned())
            .unwrap_or_else(|| rel.to_owned());
        let lib_pct = (12 + ((lib_idx + 1) * 30) / total_libs).min(42) as u8;

        let is_log4j_core = rel.contains("log4j-core");

        if is_valid_library_file(&dst, is_log4j_core, pinned_sha1s) {
            cached_libs += 1;
            timeline.emit_progress(
                proxy,
                2,
                lib_pct,
                format!("Vérification des bibliothèques ({}/{total_libs})", lib_idx + 1),
                &file_label,
                false,
            );
            continue;
        }
        if dst.exists() {
            // Purge tout cache corrompu ou vulnérable (ex: log4j-core non patché)
            let _ = std::fs::remove_file(&dst);
        }

        // 1. Check existing local caches on disk (.minecraft/libraries)
        let mut copied_locally = local_lib_caches.iter().any(|cache_root| {
            let local_candidate = cache_root.join(&rel_os);
            local_candidate != dst
                && is_valid_library_file(&local_candidate, is_log4j_core, pinned_sha1s)
                && copy_cached_file_to_dst(&local_candidate, &dst)
        });
        if !copied_locally && rel.ends_with("minecraft-1.8.9-client.jar") {
            let vanilla_jar = default_mc_root
                .join("versions")
                .join("1.8.9")
                .join("1.8.9.jar");
            if is_valid_library_file(&vanilla_jar, false, pinned_sha1s) {
                copied_locally = copy_cached_file_to_dst(&vanilla_jar, &dst);
            }
        }
        if copied_locally {
            cached_libs += 1;
            timeline.emit_progress(
                proxy,
                2,
                lib_pct,
                format!("Copie locale des bibliothèques ({}/{total_libs})", lib_idx + 1),
                &file_label,
                false,
            );
            continue;
        }

        // 2. Direct HTTPS download from official Mojang/Forge/Maven Central/MultiMC mirrors only
        let agent = match http_agent {
            Some(ref a) => a,
            None => http_agent.insert(build_download_agent()?),
        };

        let rel_url = rel.replace('\\', "/");
        timeline.emit_progress(
            proxy,
            2,
            lib_pct.saturating_sub(1).max(12),
            format!("Téléchargement des bibliothèques ({}/{total_libs})", lib_idx + 1),
            format!("Téléchargement de {file_label}..."),
            true,
        );
        let _ = proxy.send_event(AppEvent::LogLine(format!(
            "[MashClient] Downloading {file_label}..."
        )));

        let candidate_urls = build_library_candidate_urls(&rel_url);

        let mut downloaded = false;
        let mut mirror_errs: Vec<String> = Vec::new();
        for url in &candidate_urls {
            match download_file_to_path(agent, url, &dst, pinned_sha1s) {
                Ok(()) => {
                    if is_log4j_core && jar_has_vulnerable_jndi_lookup(&dst) {
                        let _ = std::fs::remove_file(&dst);
                        mirror_errs.push(format!(
                            "Vulnerable log4j-core archive (active JndiLookup detected) rejected from {url}"
                        ));
                        continue;
                    }
                    downloaded = true;
                    break;
                }
                Err(e) => mirror_errs.push(e),
            }
        }
        if !downloaded {
            let combined_err = mirror_errs.join(" | ");
            timeline.record(
                "error",
                "DOWNLOAD",
                format!("Échec téléchargement bibliothèque {file_label}: {combined_err}"),
            );
            return Err(format!(
                "Failed to download required library {file_label} ({combined_err})"
            ));
        }
        downloaded_libs += 1;
        timeline.emit_progress(
            proxy,
            2,
            lib_pct,
            format!("Téléchargement des bibliothèques ({}/{total_libs})", lib_idx + 1),
            format!("{file_label} prêt"),
            false,
        );
    }

    timeline.record(
        "ok",
        "DOWNLOAD",
        format!(
            "Bibliothèques 1.8.9 prêtes ({total_libs} au total : {downloaded_libs} téléchargée(s), {cached_libs} en cache)"
        ),
    );

    timeline.emit_progress(
        proxy,
        3,
        43,
        "Vérification des assets Minecraft 1.8",
        "Contrôle de l'index assets/indexes/1.8.json...",
        true,
    );

    let assets_root = Path::new(assets_dir);
    let local_asset_caches = [
        default_mc_root.join("assets"),
        PathBuf::from(&appdata).join("MashClient").join("assets"),
    ];
    let index_dst = assets_root.join("indexes").join("1.8.json");
    let index_valid = is_regular_file(&index_dst)
        && sha1_file_hex(&index_dst)
            .is_ok_and(|h| h.eq_ignore_ascii_case(EXPECTED_ASSET_INDEX_18_SHA1));
    if !index_valid {
        let _ = std::fs::remove_file(&index_dst);
        for asset_cache in &local_asset_caches {
            let local_idx = asset_cache.join("indexes").join("1.8.json");
            if local_idx != index_dst
                && is_regular_file(&local_idx)
                && sha1_file_hex(&local_idx)
                    .is_ok_and(|h| h.eq_ignore_ascii_case(EXPECTED_ASSET_INDEX_18_SHA1))
                && copy_cached_file_to_dst(&local_idx, &index_dst)
            {
                break;
            }
        }
        if !is_regular_file(&index_dst) {
            let agent = match http_agent {
                Some(ref a) => a,
                None => http_agent.insert(build_download_agent()?),
            };
            let _ = proxy.send_event(AppEvent::LogLine(
                "[MashClient] Downloading asset index 1.8.json...".to_owned(),
            ));
            timeline.emit_progress(
                proxy,
                3,
                44,
                "Téléchargement de l'index 1.8.json",
                "Récupération depuis piston-meta.mojang.com...",
                true,
            );
            if let Err(err1) = download_file_to_path(
                agent,
                "https://piston-meta.mojang.com/v1/packages/f6ad102bcaa53b1a58358f16e376d548d44933ec/1.8.json",
                &index_dst,
                &[EXPECTED_ASSET_INDEX_18_SHA1],
            ) {
                if let Err(err2) = download_file_to_path(
                    agent,
                    "https://launchermeta.mojang.com/v1/packages/f6ad102bcaa53b1a58358f16e376d548d44933ec/1.8.json",
                    &index_dst,
                    &[EXPECTED_ASSET_INDEX_18_SHA1],
                ) {
                    let msg = format!(
                        "Impossible de télécharger l'index d'assets 1.8.json ({err1} | {err2})"
                    );
                    timeline.record("warn", "ASSETS", msg.clone());
                    let _ = proxy.send_event(AppEvent::LogLine(format!("[MashClient] {msg}")));
                }
            }
        }
    }

    let dst_objects = assets_root.join("objects");
    let _ = std::fs::create_dir_all(&dst_objects);
    let objects_empty = std::fs::read_dir(&dst_objects)
        .map(|mut it| it.next().is_none())
        .unwrap_or(true);
    if objects_empty {
        for asset_cache in &local_asset_caches {
            let src_objects = asset_cache.join("objects");
            if src_objects != dst_objects && src_objects.is_dir() {
                timeline.emit_progress(
                    proxy,
                    3,
                    46,
                    "Copie des assets locaux Minecraft 1.8",
                    "Réutilisation du cache .minecraft/assets/objects...",
                    true,
                );
                copy_dir_tree_missing(&src_objects, &dst_objects);
                break;
            }
        }
    }

    // Verify all asset objects listed in 1.8.json and download any missing ones from Mojang CDN
    if let Some(idx_raw) = read_regular_file_head_lossy(&index_dst, 4 * 1024 * 1024) {
        if let Ok(idx_json) = serde_json::from_str::<serde_json::Value>(&idx_raw) {
            if let Some(objs) = idx_json.get("objects").and_then(serde_json::Value::as_object) {
                let mut missing_hashes: Vec<String> = Vec::new();
                let mut seen = std::collections::HashSet::with_capacity(objs.len());
                for entry in objs.values() {
                    let Some(hash) = entry.get("hash").and_then(serde_json::Value::as_str) else {
                        continue;
                    };
                    // Validation stricte SHA-1 (40 hex ASCII uniquement) : empêche toute traversée de répertoire
                    if !is_hex_of_len(hash, 40) {
                        continue;
                    }
                    let hash_low = hash.to_ascii_lowercase();
                    if !seen.insert(hash_low.clone()) {
                        continue;
                    }
                    let expected_size = entry.get("size").and_then(serde_json::Value::as_u64);
                    let sub = &hash_low[..2];
                    let obj_path = dst_objects.join(sub).join(&hash_low);
                    let cached_ok = std::fs::symlink_metadata(&obj_path).is_ok_and(|m| {
                        m.file_type().is_file() && expected_size.is_none_or(|sz| m.len() == sz)
                    });
                    if !cached_ok {
                        if std::fs::symlink_metadata(&obj_path).is_ok() {
                            let _ = std::fs::remove_file(&obj_path);
                        }
                        // Try local caches first (avec vérification SHA-1)
                        let copied = local_asset_caches.iter().any(|asset_cache| {
                            let cand = asset_cache.join("objects").join(sub).join(&hash_low);
                            is_regular_file(&cand)
                                && sha1_file_hex(&cand)
                                    .is_ok_and(|h| h.eq_ignore_ascii_case(&hash_low))
                                && copy_cached_file_to_dst(&cand, &obj_path)
                        });
                        if !copied {
                            missing_hashes.push(hash_low);
                        }
                    }
                }

                if !missing_hashes.is_empty() {
                    let total_missing = missing_hashes.len();
                    timeline.record(
                        "info",
                        "ASSETS",
                        format!("Téléchargement de {total_missing} assets Minecraft 1.8.9 manquants..."),
                    );
                    timeline.emit_progress(
                        proxy,
                        3,
                        46,
                        format!("Téléchargement des assets (0/{total_missing})"),
                        "Téléchargement des sons et langues Minecraft 1.8.9...",
                        true,
                    );
                    let _ = proxy.send_event(AppEvent::LogLine(format!(
                        "[MashClient] Downloading {total_missing} Minecraft 1.8.9 sound/lang assets..."
                    )));
                    let queue = Arc::new(Mutex::new(VecDeque::from(missing_hashes)));
                    let done_count = Arc::new(std::sync::atomic::AtomicUsize::new(0));
                    let failed_count = Arc::new(std::sync::atomic::AtomicUsize::new(0));
                    let worker_count = total_missing.min(8);
                    let mut handles = Vec::with_capacity(worker_count);
                    for _ in 0..worker_count {
                        let q = Arc::clone(&queue);
                        let done = Arc::clone(&done_count);
                        let failed = Arc::clone(&failed_count);
                        let objs_root = dst_objects.clone();
                        let p_log = proxy.clone();
                        let tl_worker = Arc::clone(timeline);
                        handles.push(std::thread::spawn(move || {
                            let Ok(worker_agent) = build_download_agent() else {
                                return;
                            };
                            while !tl_worker.is_cancelled() {
                                let next_hash = {
                                    let Ok(mut guard) = q.lock() else { break };
                                    guard.pop_front()
                                };
                                let Some(hash) = next_hash else { break };
                                let sub = &hash[..2];
                                let target = objs_root.join(sub).join(&hash);
                                let url = format!("https://resources.download.minecraft.net/{sub}/{hash}");
                                if download_file_to_path(&worker_agent, &url, &target, &[hash.as_str()]).is_err() {
                                    failed.fetch_add(1, Ordering::Relaxed);
                                }
                                let cur = done.fetch_add(1, Ordering::Relaxed) + 1;
                                let asset_pct =
                                    (46 + (cur.saturating_mul(22) / total_missing)).min(68) as u8;
                                if cur.is_multiple_of(6) || cur == total_missing {
                                    tl_worker.emit_progress(
                                        &p_log,
                                        3,
                                        asset_pct,
                                        format!("Téléchargement des assets ({cur}/{total_missing})"),
                                        format!("Objet SHA-1 {sub}/{}...", &hash[..8]),
                                        cur == total_missing,
                                    );
                                }
                                if cur.is_multiple_of(100) || cur == total_missing {
                                    let _ = p_log.send_event(AppEvent::LogLine(format!(
                                        "[MashClient] Assets 1.8.9: {cur}/{total_missing}..."
                                    )));
                                }
                            }
                        }));
                    }
                    for h in handles {
                        let _ = h.join();
                    }
                    timeline.check_cancelled()?;
                    let total_done = done_count.load(Ordering::Relaxed);
                    let total_failed = failed_count.load(Ordering::Relaxed)
                        + total_missing.saturating_sub(total_done);
                    if total_failed > 0 {
                        let _ = proxy.send_event(AppEvent::Toast {
                            message: format!(
                                "{total_failed} sons ou langues n'ont pas pu être téléchargés : ils seront repris au prochain lancement."
                            ),
                            is_error: true,
                        });
                        timeline.record(
                            "warn",
                            "ASSETS",
                            format!(
                                "{} assets téléchargés ({total_failed} échec(s) sur {total_missing})",
                                total_missing.saturating_sub(total_failed)
                            ),
                        );
                    } else {
                        timeline.record(
                            "ok",
                            "ASSETS",
                            format!("{total_missing} assets Minecraft 1.8.9 téléchargés"),
                        );
                    }
                } else {
                    timeline.record("ok", "ASSETS", "Tous les assets Minecraft 1.8.9 sont déjà présents");
                }
            }
        }
    }

    timeline.emit_progress(
        proxy,
        3,
        68,
        "Assets Minecraft 1.8 vérifiés",
        "Préparation des bibliothèques natives 64-bit...",
        true,
    );
    Ok(())
}

fn is_safe_native_dll_filename(fname: &str) -> bool {
    if fname.is_empty()
        || fname.len() > 128
        || fname != fname.trim()
        || fname.contains("..")
        || fname.bytes().any(|b| {
            b < 0x20
                || b == 0x7F
                || matches!(b, b'/' | b'\\' | b':' | b'<' | b'>' | b'"' | b'|' | b'?' | b'*')
        })
    {
        return false;
    }
    let mut comps = Path::new(fname).components();
    matches!(comps.next(), Some(Component::Normal(_)))
        && comps.next().is_none()
        && ends_with_ci(fname, ".dll")
}

fn extract_native_jar_into_dir(
    jar_path: &Path,
    natives_dir: &Path,
    total_extracted: &mut u64,
) -> Result<(), String> {
    const MAX_NATIVE_ZIP_ENTRIES: usize = 512;
    if !is_regular_file(jar_path) {
        return Ok(());
    }
    let file =
        File::open(jar_path).map_err(|e| format!("Ouverture {}: {e}", jar_path.display()))?;
    let mut archive = zip::ZipArchive::new(file).map_err(|e| format!("Zip invalide: {e}"))?;
    if archive.len() > MAX_NATIVE_ZIP_ENTRIES {
        return Err(format!(
            "Archive native refusée (nombre excessif d'entrées) : {}",
            jar_path.display()
        ));
    }
    for idx in 0..archive.len() {
        let entry = archive.by_index(idx).map_err(|e| e.to_string())?;
        if is_zip_symlink(&entry) {
            return Err(format!(
                "Archive native refusée (lien symbolique interdit) : {}",
                entry.name()
            ));
        }
        let name = entry.name().to_owned();
        if entry.is_dir() || crate::fs_utils::starts_with_ci(&name, "META-INF") {
            continue;
        }
        let Some(safe_path) = entry.enclosed_name().map(|p| p.to_path_buf()) else {
            return Err(format!("Chemin non sécurisé dans archive native : {name}"));
        };
        let Some(file_name) = safe_path.file_name() else {
            continue;
        };
        let fname_str = file_name.to_string_lossy();
        if !is_safe_native_dll_filename(&fname_str) {
            continue;
        }
        let fname_low = fname_str.to_ascii_lowercase();
        if matches!(
            fname_low.as_str(),
            "lwjgl.dll" | "openal32.dll" | "jinput-dx8.dll" | "jinput-raw.dll"
        ) {
            continue;
        }
        let dst_path = natives_dir.join(file_name);
        let written = extract_zip_entry_bounded(entry, &dst_path, MAX_NATIVE_DLL_BYTES, true)?;
        *total_extracted = total_extracted.saturating_add(written);
        if *total_extracted > MAX_NATIVE_TOTAL_BYTES {
            let _ = std::fs::remove_file(&dst_path);
            return Err(
                "Archive native refusée : limite totale de décompression dépassée.".to_owned(),
            );
        }
    }
    Ok(())
}

pub fn extract_natives_if_needed_for_flavor(
    libraries_dir: &str,
    is_vulkan: bool,
) -> Result<PathBuf, String> {
    let folder_name = if is_vulkan {
        "natives-1.8.9-vulkan"
    } else {
        "natives-1.8.9"
    };
    let natives_dir = app_storage_dir().join(folder_name);
    if let Ok(meta) = std::fs::symlink_metadata(&natives_dir) {
        if !meta.file_type().is_dir() {
            return Err("Dossier natives invalide (lien symbolique refusé).".to_owned());
        }
    }
    std::fs::create_dir_all(&natives_dir).map_err(|e| format!("Création dossier natives: {e}"))?;

    if !is_vulkan {
        // S'assurer qu'aucune DLL Zink ne reste dans le dossier OpenGL standard
        for stray_name in ["opengl32.dll", "zinkgl32.dll"] {
            let stray_gl = natives_dir.join(stray_name);
            if std::fs::symlink_metadata(&stray_gl)
                .is_ok_and(|m| m.file_type().is_file() || m.file_type().is_symlink())
            {
                let _ = std::fs::remove_file(stray_gl);
            }
        }
    }

    let has_non_empty = |fname: &str| {
        std::fs::symlink_metadata(natives_dir.join(fname))
            .is_ok_and(|m| m.file_type().is_file() && m.len() > 1024)
    };
    if has_non_empty("lwjgl64.dll") && has_non_empty("OpenAL64.dll") {
        return Ok(natives_dir);
    }

    let mut total_extracted: u64 = 0;
    for (rel, _) in NATIVE_JARS_64 {
        let rel_os = rel.replace('\\', std::path::MAIN_SEPARATOR_STR);
        let jar_path = Path::new(libraries_dir).join(rel_os);
        extract_native_jar_into_dir(&jar_path, &natives_dir, &mut total_extracted)?;
    }

    if !has_non_empty("lwjgl64.dll") {
        return Err("Impossible d'extraire lwjgl64.dll depuis libraries/.".to_owned());
    }
    Ok(natives_dir)
}

pub fn build_classpath(libraries_dir: &str) -> Result<String, String> {
    #[cfg(windows)]
    const CP_SEP: &str = ";";
    #[cfg(not(windows))]
    const CP_SEP: &str = ":";

    let mut paths: Vec<String> = Vec::with_capacity(REQUIRED_LIBRARIES_189_FORGE.len());
    for (rel, _) in REQUIRED_LIBRARIES_189_FORGE {
        let rel_os = rel.replace('\\', std::path::MAIN_SEPARATOR_STR);
        let full = Path::new(libraries_dir).join(rel_os);
        if !is_regular_file(&full) {
            return Err(format!("Bibliothèque manquante : {}", full.display()));
        }
        paths.push(full.to_string_lossy().to_string());
    }
    Ok(paths.join(CP_SEP))
}


/// Étend d'1 pixel le côté externe sans moniteur adjacent afin d'empêcher Windows 10/11 et
/// nvoglv64.dll de basculer wglSwapBuffers en Legacy Exclusive Flip (qui fige les captures
/// Win+Shift+S sur une ancienne frame, masque le pointeur coloré Windows 11 et bloque les streams Discord),
/// tout en couvrant 100 % de l'écran principal pour masquer automatiquement la barre des tâches.
pub fn resolve_dwm_safe_borderless_size(
    screen_w: u32,
    screen_h: u32,
    virt_x: i32,
    virt_y: i32,
    virt_w: i32,
    virt_h: i32,
) -> (u32, u32) {
    let w = screen_w.max(854);
    let h = screen_h.max(480);
    if virt_w <= 0 || virt_h <= 0 {
        return (w, h.saturating_add(1));
    }
    let virt_right = i64::from(virt_x) + i64::from(virt_w);
    let virt_bottom = i64::from(virt_y) + i64::from(virt_h);
    if virt_bottom <= i64::from(h) || virt_y >= 0 {
        (w, h.saturating_add(1))
    } else if virt_right <= i64::from(w) || virt_x >= 0 {
        (w.saturating_add(1), h)
    } else {
        (w, h.saturating_add(1))
    }
}

fn compute_launch_window_dimensions(game_dir: &Path, screen_w: u32, screen_h: u32) -> (u32, u32) {
    let clamped_w = screen_w.clamp(854, 16384);
    let clamped_h = screen_h.clamp(480, 16384);
    let mut explicit_mode: Option<String> = None;
    let mut borderless = true;
    let mut dwm_safe = true;
    let props_path = game_dir.join("config").join("purefps.properties");
    if let Some(content) = read_regular_file_head_lossy(&props_path, 256 * 1024) {
        for line in content.lines() {
            let t = line.trim();
            if let Some(rest) = t.strip_prefix("displayMode=") {
                explicit_mode = Some(normalize_display_mode(rest));
            } else if let Some(rest) = t.strip_prefix("borderlessFullscreen=") {
                borderless = !rest.trim().eq_ignore_ascii_case("false");
            } else if let Some(rest) = t.strip_prefix("borderlessDwmSafe=") {
                dwm_safe = !rest.trim().eq_ignore_ascii_case("false");
            }
        }
    }
    let mode = explicit_mode.unwrap_or_else(|| {
        if borderless {
            "borderless".to_owned()
        } else {
            "windowed".to_owned()
        }
    });
    if mode == "borderless" && dwm_safe {
        let (vx, vy, vw, vh) = crate::platform::query_virtual_screen_metrics();
        resolve_dwm_safe_borderless_size(clamped_w, clamped_h, vx, vy, vw, vh)
    } else {
        (clamped_w, clamped_h)
    }
}

fn spawn_display_ready_watcher(
    watched_game_dirs: Vec<PathBuf>,
    child_pid: u32,
    proxy: EventLoopProxy<AppEvent>,
    stop_flag: Arc<AtomicBool>,
    menu_ready_flag: Arc<AtomicBool>,
) -> JoinHandle<()> {
    let pre_existing_lwjgl = crate::platform::current_visible_lwjgl_hwnd();
    std::thread::spawn(move || {
        let start = Instant::now();
        let timeout = Duration::from_secs(90);
        while !stop_flag.load(Ordering::Acquire) && start.elapsed() < timeout {
            for dir in &watched_game_dirs {
                let cfg = dir.join("config");
                let menu_ready = cfg.join(".purefps_menu_ready");
                if is_regular_file(&menu_ready) {
                    let _ = std::fs::remove_file(cfg.join(".purefps_display_ready"));
                    let _ = std::fs::remove_file(&menu_ready);
                    menu_ready_flag.store(true, Ordering::Release);
                    stop_flag.store(true, Ordering::Release);
                    let _ = proxy.send_event(AppEvent::MinecraftMenuReady);
                    return;
                }
            }
            // Fallback tardif (20s) uniquement si la fenêtre LWJGL de ce PID est visible ET répond normalement
            if start.elapsed() >= Duration::from_secs(20) {
                let target_hwnd = crate::platform::find_visible_window_for_pid(child_pid)
                    .or_else(|| crate::platform::detect_new_lwjgl_window(pre_existing_lwjgl));
                if target_hwnd.is_some_and(|hwnd| !crate::platform::is_hwnd_hung(hwnd)) {
                    menu_ready_flag.store(true, Ordering::Release);
                    stop_flag.store(true, Ordering::Release);
                    let _ = proxy.send_event(AppEvent::MinecraftMenuReady);
                    return;
                }
            }
            std::thread::sleep(Duration::from_millis(40));
        }
    })
}

struct HangWatchdogContext {
    child_pid: u32,
    game_dir: PathBuf,
    launch_time: SystemTime,
    timeline: Arc<DiagnosticTimeline>,
    proxy: EventLoopProxy<AppEvent>,
    stop_flag: Arc<AtomicBool>,
    menu_ready_flag: Arc<AtomicBool>,
    manual_diag_flag: Arc<AtomicBool>,
}

/// Surveille la fenêtre LWJGL de `javaw.exe` (`IsHungAppWindow`), le fichier `.purefps_hang_dump.txt`
/// produit par `ClientHangWatchdog.java` et l'absence prolongée d'activité au démarrage.
/// Dès qu'un vrai blocage « Not Responding » est détecté, envoie une longue liste diagnostique précise à l'UI.
fn spawn_game_hang_watchdog(ctx: HangWatchdogContext) -> JoinHandle<()> {
    std::thread::spawn(move || {
        let mut consecutive_hung_secs: u64 = 0;
        let mut reported_for_current_stall = false;
        let mut warned_slow_startup = false;
        let mut cached_hwnd: Option<usize> = None;
        let mut last_reported_dump: Option<SystemTime> = None;
        let hang_dump_path = ctx.game_dir.join("config").join(".purefps_hang_dump.txt");
        let emit_hang = |reason: &str, secs: u64| {
            let report = ctx
                .timeline
                .build_not_responding_report(Some(ctx.child_pid), reason, secs, true);
            if !ctx.stop_flag.load(Ordering::Acquire) {
                let _ = ctx.proxy.send_event(AppEvent::GameHangDetected(report));
            }
        };

        while !ctx.stop_flag.load(Ordering::Acquire) {
            for _ in 0..10 {
                if ctx.stop_flag.load(Ordering::Acquire) {
                    return;
                }
                std::thread::sleep(Duration::from_millis(100));
            }
            if ctx.stop_flag.load(Ordering::Acquire) {
                break;
            }

            // 1. Demande manuelle depuis le bouton « Diagnostic » de la barre de chargement
            if ctx.manual_diag_flag.swap(false, Ordering::AcqRel) {
                let silent = ctx.timeline.seconds_since_last_activity();
                emit_hang(
                    "Diagnostic détaillé demandé pendant le chargement",
                    consecutive_hung_secs.max(silent),
                );
                reported_for_current_stall = true;
                continue;
            }

            // 2. Surveillance directe Win32 IsHungAppWindow sur la fenêtre du processus javaw.exe (HWND mis en cache)
            let active_hwnd = match cached_hwnd {
                Some(h) if crate::platform::is_hwnd_valid(h) => Some(h),
                _ => {
                    cached_hwnd = crate::platform::find_visible_window_for_pid(ctx.child_pid);
                    cached_hwnd
                }
            };
            if let Some(hwnd) = active_hwnd {
                if crate::platform::is_hwnd_hung(hwnd) {
                    consecutive_hung_secs += 1;
                    if consecutive_hung_secs == 4 && !ctx.menu_ready_flag.load(Ordering::Acquire) {
                        ctx.timeline.emit_stall_warning(
                            &ctx.proxy,
                            "Fenêtre Minecraft momentanément occupée — analyse en cours...".to_owned(),
                        );
                    }
                    if consecutive_hung_secs >= 8 && !reported_for_current_stall {
                        reported_for_current_stall = true;
                        emit_hang(
                            "Fenêtre Minecraft ne répond plus (Windows IsHungAppWindow)",
                            consecutive_hung_secs,
                        );
                    }
                    continue;
                } else if consecutive_hung_secs > 0 {
                    consecutive_hung_secs = 0;
                    reported_for_current_stall = false;
                }
            }

            // 3. Surveillance du dump produit en temps réel par ClientHangWatchdog.java dans la JVM
            if !reported_for_current_stall {
                if let Ok(meta) = std::fs::symlink_metadata(&hang_dump_path) {
                    let modified = meta.modified().ok();
                    // Un même fichier n'est signalé qu'une fois, même si la fenêtre s'est débloquée depuis.
                    let is_fresh = meta.file_type().is_file()
                        && modified.is_some_and(|m| m >= ctx.launch_time)
                        && modified != last_reported_dump;
                    if is_fresh && meta.len() > 32 {
                        last_reported_dump = modified;
                        reported_for_current_stall = true;
                        emit_hang(
                            "Thread principal Minecraft (Client thread) figé — pile JVM capturée",
                            consecutive_hung_secs.max(8),
                        );
                        continue;
                    }
                }
            }

            // 4. Surveillance d'un blocage silencieux avant l'apparition du menu principal
            if !ctx.menu_ready_flag.load(Ordering::Acquire) {
                let silent_secs = ctx.timeline.seconds_since_last_activity();
                if silent_secs >= 14 && !warned_slow_startup {
                    warned_slow_startup = true;
                    ctx.timeline.emit_stall_warning(
                        &ctx.proxy,
                        format!(
                            "Étape lente ({silent_secs}s sans nouvelle sortie Forge) — cliquez sur Diagnostic si le jeu semble bloqué"
                        ),
                    );
                }
                if silent_secs >= 30 && !reported_for_current_stall {
                    reported_for_current_stall = true;
                    emit_hang(
                        "Démarrage Minecraft bloqué (aucune progression Forge depuis 30s)",
                        silent_secs,
                    );
                }
                if silent_secs < 5 {
                    warned_slow_startup = false;
                }
            }
        }
    })
}

fn extract_crash_summary_from_report(text: &str) -> String {
    let mut expect_next_problematic_frame = false;
    for line in text.lines() {
        let t = line.trim();
        if expect_next_problematic_frame {
            expect_next_problematic_frame = false;
            let cleaned = t.trim_start_matches('#').trim();
            if !cleaned.is_empty() {
                return format!("Crash natif JVM ({cleaned})");
            }
        }
        if let Some(desc) = t.strip_prefix("Description:") {
            let d = desc.trim();
            if !d.is_empty() {
                return d.to_owned();
            }
        }
        if let Some(frame) = t.strip_prefix("# Problematic frame:") {
            let f = frame.trim();
            if !f.is_empty() {
                return format!("Crash natif JVM ({f})");
            }
            expect_next_problematic_frame = true;
        }
    }
    for line in text.lines() {
        let t = line.trim();
        if (t.contains("Exception") || t.contains("Error")) && !t.starts_with("at ") {
            return t.chars().take(180).collect();
        }
    }
    "Minecraft s'est arrêté suite à une erreur inattendue.".to_owned()
}

fn find_newest_matching_file(
    dir: &Path,
    cutoff: SystemTime,
    predicate: impl Fn(&str) -> bool,
) -> Option<(SystemTime, PathBuf)> {
    let entries = std::fs::read_dir(dir).ok()?;
    let mut newest: Option<(SystemTime, PathBuf)> = None;
    for entry in entries.flatten() {
        if !entry.file_type().is_ok_and(|ft| ft.is_file()) {
            continue;
        }
        let p = entry.path();
        let name = entry.file_name().to_string_lossy().to_string();
        if !predicate(&name) {
            continue;
        }
        let Ok(mtime) = entry.metadata().and_then(|m| m.modified()) else {
            continue;
        };
        if mtime < cutoff {
            continue;
        }
        if newest.as_ref().is_none_or(|(cur_t, _)| mtime > *cur_t) {
            newest = Some((mtime, p));
        }
    }
    newest
}

const FATAL_LOG_MARKERS: &[&str] = &[
    "---- Minecraft Crash Report ----",
    "#@!@# Game crashed!",
    "MixinTransformerError",
    "InvalidInjectionException",
    "MixinApplyError",
    "Unable to launch",
    "Pixel format not accelerated",
    "java.lang.OutOfMemoryError",
    "Exception in thread \"main\"",
    "Exception in thread \"Client thread\"",
    "A fatal error has been detected by the Java Runtime Environment",
];

fn build_crash_report_info(
    title: &str,
    summary: String,
    details: String,
    exit_code: Option<i32>,
    report_path: Option<String>,
    suspected_mod_file: Option<String>,
) -> CrashReportInfo {
    let crash_location = crate::diagnostics::extract_crash_location_from_text(&details);
    let thread_stack_lines = crate::diagnostics::extract_stack_lines_from_text(&details);
    CrashReportInfo {
        title: title.to_owned(),
        summary,
        details,
        exit_code,
        report_path,
        suspected_mod_file,
        is_not_responding: false,
        crash_location,
        environment_lines: Vec::new(),
        diagnostic_steps: Vec::new(),
        thread_stack_lines,
        can_force_kill: false,
    }
}

pub fn detect_recent_crash_in_dirs(
    dirs: &[PathBuf],
    since: SystemTime,
    console_tail: &[String],
    exit_code: Option<i32>,
) -> Option<CrashReportInfo> {
    let cutoff = since.checked_sub(Duration::from_secs(2)).unwrap_or(since);

    // 1. Rapports officiels Minecraft (`crash-reports/crash-*.txt`) et JVM (`hs_err_pid*.log`)
    let mut newest_report: Option<(SystemTime, PathBuf)> = None;
    for dir in dirs {
        for cand in [
            find_newest_matching_file(&dir.join("crash-reports"), cutoff, |n| {
                n.starts_with("crash-") && n.ends_with(".txt")
            }),
            find_newest_matching_file(dir, cutoff, |n| {
                n.starts_with("hs_err_pid") && n.ends_with(".log")
            }),
        ]
        .into_iter()
        .flatten()
        {
            if newest_report.as_ref().is_none_or(|(t, _)| cand.0 > *t) {
                newest_report = Some(cand);
            }
        }
    }

    if let Some((_, report_path)) = newest_report {
        if let Some(text) = read_regular_file_head_lossy(&report_path, 24_576) {
            let summary = extract_crash_summary_from_report(&text);
            let suspected_mod_file = dirs.iter().find_map(|d| {
                crate::mods_manager::identify_suspected_crash_mod(&d.to_string_lossy(), &text)
            });
            return Some(build_crash_report_info(
                "Minecraft a planté",
                summary,
                text,
                exit_code,
                Some(report_path.to_string_lossy().into_owned()),
                suspected_mod_file,
            ));
        }
    }

    // 2. Journaux Forge / Minecraft (`logs/fml-client-latest.log`, `logs/latest.log`)
    for dir in dirs {
        for rel in ["fml-client-latest.log", "latest.log"] {
            let log_path = dir.join("logs").join(rel);
            let Ok(mtime) = std::fs::metadata(&log_path).and_then(|m| m.modified()) else {
                continue;
            };
            if mtime < cutoff {
                continue;
            }
            let Some(tail_text) = read_regular_file_tail_lossy(&log_path, 32_768) else {
                continue;
            };
            let lines: Vec<&str> = tail_text.lines().collect();
            let hit_idx = lines
                .iter()
                .position(|line| FATAL_LOG_MARKERS.iter().any(|m| line.contains(m)));
            if let Some(idx) = hit_idx {
                let start_line = idx.saturating_sub(4);
                let end_line = (idx + 75).min(lines.len());
                let snippet = lines[start_line..end_line].join("\n");
                let summary = lines[idx..]
                    .iter()
                    .map(|l| l.trim())
                    .find(|l| {
                        l.starts_with("Description:")
                            || l.contains("Exception")
                            || l.contains("Error")
                            || l.contains("Unable to launch")
                            || l.contains("Pixel format not accelerated")
                    })
                    .map(|s| {
                        s.strip_prefix("Description:")
                            .map(str::trim)
                            .filter(|d| !d.is_empty())
                            .unwrap_or(s)
                            .chars()
                            .take(180)
                            .collect::<String>()
                    })
                    .unwrap_or_else(|| {
                        "Erreur critique détectée pendant le chargement de Forge 1.8.9.".to_owned()
                    });

                let suspected_mod_file = crate::mods_manager::identify_suspected_crash_mod(
                    &dir.to_string_lossy(),
                    &tail_text,
                );
                return Some(build_crash_report_info(
                    "Erreur au lancement de Minecraft",
                    summary,
                    snippet,
                    exit_code,
                    Some(log_path.to_string_lossy().into_owned()),
                    suspected_mod_file,
                ));
            }
        }
    }

    // 3. Code de sortie JVM anormal ou trace fatale sur stdout/stderr
    let fatal_in_console = console_tail
        .iter()
        .any(|line| FATAL_LOG_MARKERS.iter().any(|m| line.contains(m)));
    if exit_code.is_some_and(|c| c != 0) || fatal_in_console {
        let code_str = exit_code
            .map(|c| format!(" (code {c})"))
            .unwrap_or_default();
        let summary = console_tail
            .iter()
            .rev()
            .map(|l| l.trim())
            .find(|l| {
                (l.contains("Exception")
                    || l.contains("Error")
                    || l.contains("Invalid")
                    || l.contains("Could not create the Java Virtual Machine")
                    || l.contains("Unrecognized VM option"))
                    && !l.starts_with("at ")
                    && !l.starts_with("[STDERR] \tat ")
            })
            .map(|s| {
                s.strip_prefix("[STDERR] ")
                    .unwrap_or(s)
                    .chars()
                    .take(180)
                    .collect::<String>()
            })
            .unwrap_or_else(|| {
                format!("Le processus Minecraft s'est arrêté de manière inattendue{code_str}.")
            });

        let start = console_tail.len().saturating_sub(90);
        let details = if console_tail.is_empty() {
            summary.clone()
        } else {
            console_tail[start..].join("\n")
        };

        let fallback_log = dirs
            .first()
            .map(|d| d.join("logs").join("latest.log"))
            .filter(|p| p.is_file())
            .map(|p| p.to_string_lossy().into_owned());

        let suspected_mod_file = dirs.iter().find_map(|d| {
            crate::mods_manager::identify_suspected_crash_mod(&d.to_string_lossy(), &details)
        });
        return Some(build_crash_report_info(
            "Minecraft s'est fermé avec une erreur",
            summary,
            details,
            exit_code,
            fallback_log,
            suspected_mod_file,
        ));
    }

    None
}

pub fn build_low_latency_alsoft_ini() -> &'static str {
    "# MashClient — Profil OpenAL Soft WASAPI Stable (48 kHz sans underruns)\n\
[general]\n\
drivers = mmdevapi,dsound\n\
channels = stereo\n\
sample-type = int16\n\
periods = 4\n\
period_size = 512\n\
sources = 256\n\
slots = 4\n\
cf_level = 0\n"
}

fn unescape_java_property_value(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len());
    let mut chars = raw.chars();
    while let Some(c) = chars.next() {
        if c == '\\' {
            if let Some(next) = chars.next() {
                match next {
                    ':' | '=' | '\\' | '#' | '!' => out.push(next),
                    other => {
                        out.push('\\');
                        out.push(other);
                    }
                }
            } else {
                out.push('\\');
            }
        } else {
            out.push(c);
        }
    }
    out
}

fn read_configured_audio_output_device(game_dir: &Path) -> Option<String> {
    let props_path = game_dir.join("config").join("purefps.properties");
    let text = read_regular_file_head_lossy(&props_path, 256 * 1024)?;
    for line in text.lines() {
        if let Some(rest) = line.trim().strip_prefix("audioOutputDevice=") {
            let unescaped = unescape_java_property_value(rest.trim());
            let clean: String = unescaped
                .chars()
                .filter(|c| !c.is_control())
                .take(256)
                .collect();
            let clean = clean.trim();
            if !clean.is_empty() {
                return Some(clean.to_owned());
            }
        }
    }
    None
}

fn ensure_low_latency_alsoft_ini(game_dir: &Path) -> Option<PathBuf> {
    let mut content = build_low_latency_alsoft_ini().to_owned();
    if let Some(dev) = read_configured_audio_output_device(game_dir) {
        content.push_str(&format!("device = {dev}\n"));
    }
    let cfg_dir = game_dir.join("config");
    let _ = std::fs::create_dir_all(&cfg_dir);
    let game_ini = cfg_dir.join("mashclient_alsoft.ini");
    if write_text_atomic(&game_ini, &content, false).is_ok() {
        return Some(game_ini);
    }
    let storage = app_storage_dir();
    let _ = std::fs::create_dir_all(&storage);
    let fallback_ini = storage.join("mashclient_alsoft.ini");
    write_text_atomic(&fallback_ini, &content, false).ok()?;
    Some(fallback_ini)
}

fn read_bounded_line_lossy<R: BufRead>(
    reader: &mut R,
    max_bytes: usize,
) -> std::io::Result<Option<String>> {
    let mut buf: Vec<u8> = Vec::with_capacity(256);
    let mut saw_any = false;
    loop {
        let available = match reader.fill_buf() {
            Ok(b) => b,
            Err(ref e) if e.kind() == std::io::ErrorKind::Interrupted => continue,
            Err(e) => return Err(e),
        };
        if available.is_empty() {
            break;
        }
        saw_any = true;
        if let Some(nl) = available.iter().position(|&b| b == b'\n') {
            let take = nl.min(max_bytes.saturating_sub(buf.len()));
            buf.extend_from_slice(&available[..take]);
            reader.consume(nl + 1);
            break;
        }
        let take = available.len().min(max_bytes.saturating_sub(buf.len()));
        buf.extend_from_slice(&available[..take]);
        let consumed = available.len();
        reader.consume(consumed);
    }
    if !saw_any {
        return Ok(None);
    }
    if buf.last() == Some(&b'\r') {
        buf.pop();
    }
    Ok(Some(String::from_utf8_lossy(&buf).into_owned()))
}

fn join_with_timeout(handle: JoinHandle<()>, done: &AtomicBool, timeout: Duration) {
    let start = Instant::now();
    while !done.load(Ordering::Acquire) && start.elapsed() < timeout {
        std::thread::sleep(Duration::from_millis(15));
    }
    if done.load(Ordering::Acquire) {
        let _ = handle.join();
    }
}

#[allow(clippy::too_many_arguments)]
fn validate_jvm_launch_inputs(
    username: &str,
    clean_uuid: &str,
    access_token: &str,
    user_type: &str,
    active_game_dir: &str,
    assets_dir: &str,
    libraries_dir: &str,
    effective_java: &Path,
    natives_dir: &Path,
) -> Result<(), String> {
    if username.is_empty()
        || username.len() > 32
        || username.starts_with('-')
        || username
            .chars()
            .any(|c| c.is_control() || c.is_whitespace())
    {
        return Err("Nom d'utilisateur Minecraft invalide pour le lancement JVM.".to_owned());
    }
    if !is_hex_of_len(clean_uuid, 32) {
        return Err("Identifiant UUID Minecraft invalide.".to_owned());
    }
    if !matches!(user_type, "msa" | "mojang" | "legacy") {
        return Err("Type de session Minecraft non autorisé.".to_owned());
    }
    if access_token.is_empty()
        || access_token.len() > MAX_EPHEMERAL_TOKEN_BYTES
        || access_token.chars().any(char::is_control)
    {
        return Err("Jeton de session Minecraft invalide.".to_owned());
    }
    let java_str = effective_java.to_string_lossy();
    let natives_str = natives_dir.to_string_lossy();
    for p in [
        active_game_dir,
        assets_dir,
        libraries_dir,
        java_str.as_ref(),
        natives_str.as_ref(),
    ] {
        if p.trim().is_empty() || is_unc_or_control_path(p) {
            return Err("Chemin de lancement JVM invalide ou non sécurisé.".to_owned());
        }
    }
    Ok(())
}

fn zeroize_string(secret: String) {
    let mut bytes = secret.into_bytes();
    bytes.fill(0);
    std::hint::black_box(&bytes);
}

/// Options CLI pour le mode de lancement headless QA (`--qa-launch`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct QaLaunchOptions {
    pub game_dir: PathBuf,
    pub renderer: String, // "vulkan" | "opengl"
    pub ram_mb: u32,
    pub width: u32,
    pub height: u32,
    pub username: String,
    pub log_file: Option<PathBuf>,
    pub extra_jvm_args: Vec<String>,
}

/// Analyse les arguments CLI (sans `argv[0]`). Retourne `Ok(None)` si `--qa-launch` est absent.
pub fn parse_qa_launch_args<I, S>(args: I) -> Result<Option<QaLaunchOptions>, String>
where
    I: IntoIterator<Item = S>,
    S: Into<String>,
{
    let raw: Vec<String> = args.into_iter().map(Into::into).collect();
    if !raw.iter().any(|a| a == "--qa-launch") {
        return Ok(None);
    }

    let mut game_dir: Option<PathBuf> = None;
    let mut renderer = "opengl".to_owned();
    let mut ram_mb: u32 = 3072;
    let mut width: u32 = 1280;
    let mut height: u32 = 720;
    let mut username = "QaPlayer".to_owned();
    let mut log_file: Option<PathBuf> = None;
    let mut extra_jvm_args: Vec<String> = Vec::new();

    let mut i = 0usize;
    while i < raw.len() {
        let token = raw[i].as_str();
        if token == "--qa-launch" {
            i += 1;
            continue;
        }
        let (flag, inline_val) = match token.split_once('=') {
            Some((k, v)) if k.starts_with("--") => (k, Some(v)),
            _ => (token, None),
        };
        let next_val = |idx: &mut usize| -> Result<String, String> {
            if let Some(v) = inline_val {
                return Ok(v.to_owned());
            }
            *idx += 1;
            raw.get(*idx)
                .cloned()
                .ok_or_else(|| format!("Valeur manquante pour l'option {flag}."))
        };
        match flag {
            "--game-dir" => {
                let val = next_val(&mut i)?;
                if val.trim().is_empty() {
                    return Err("Le chemin --game-dir ne peut pas être vide.".to_owned());
                }
                game_dir = Some(PathBuf::from(val));
            }
            "--renderer" => {
                let val = next_val(&mut i)?.trim().to_ascii_lowercase();
                if val != "vulkan" && val != "opengl" {
                    return Err(format!(
                        "Rendu --renderer invalide ('{val}') : attendu 'vulkan' ou 'opengl'."
                    ));
                }
                renderer = val;
            }
            "--ram-mb" => {
                let val = next_val(&mut i)?;
                let parsed = val
                    .trim()
                    .parse::<u32>()
                    .map_err(|_| format!("Valeur --ram-mb invalide : '{val}'."))?;
                if parsed == 0 {
                    return Err("Valeur --ram-mb doit être supérieure à 0.".to_owned());
                }
                ram_mb = parsed;
            }
            "--width" => {
                let val = next_val(&mut i)?;
                let parsed = val
                    .trim()
                    .parse::<u32>()
                    .map_err(|_| format!("Valeur --width invalide : '{val}'."))?;
                if parsed == 0 {
                    return Err("Valeur --width doit être supérieure à 0.".to_owned());
                }
                width = parsed;
            }
            "--height" => {
                let val = next_val(&mut i)?;
                let parsed = val
                    .trim()
                    .parse::<u32>()
                    .map_err(|_| format!("Valeur --height invalide : '{val}'."))?;
                if parsed == 0 {
                    return Err("Valeur --height doit être supérieure à 0.".to_owned());
                }
                height = parsed;
            }
            "--username" => {
                let val = next_val(&mut i)?.trim().to_owned();
                if val.is_empty() {
                    return Err("Le pseudo --username ne peut pas être vide.".to_owned());
                }
                username = val;
            }
            "--log-file" => {
                let val = next_val(&mut i)?;
                if val.trim().is_empty() {
                    return Err("Le chemin --log-file ne peut pas être vide.".to_owned());
                }
                log_file = Some(PathBuf::from(val));
            }
            "--jvm-arg" => {
                let val = next_val(&mut i)?;
                if val.is_empty() || val.chars().any(char::is_control) {
                    return Err("Argument --jvm-arg invalide ou vide.".to_owned());
                }
                extra_jvm_args.push(val);
            }
            other => {
                return Err(format!("Option QA inconnue : '{other}'."));
            }
        }
        i += 1;
    }

    let game_dir = game_dir.ok_or_else(|| "Option requise manquante : --game-dir <dir>.".to_owned())?;
    Ok(Some(QaLaunchOptions {
        game_dir,
        renderer,
        ram_mb,
        width,
        height,
        username,
        log_file,
        extra_jvm_args,
    }))
}

/// Options CLI pour le mode de lancement profilage live (`--live-prof-launch`).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct LiveProfLaunchArgs {
    pub game_dir: PathBuf,
    pub source_dir: Option<PathBuf>,
    pub server: String,
    pub port: u16,
    pub mod_jar: Option<PathBuf>,
    pub log_file: Option<PathBuf>,
    pub extra_jvm_args: Vec<String>,
    pub width: Option<u32>,
    pub height: Option<u32>,
    pub renderer: Option<String>,     // "vulkan" | "opengl"
    pub display_mode: Option<String>, // "borderless" | "windowed" | "fullscreen"
}

/// Analyse les arguments CLI (sans `argv[0]`). Retourne `Ok(None)` si `--live-prof-launch` est absent.
pub fn parse_live_prof_launch_args<I, S>(args: I) -> Result<Option<LiveProfLaunchArgs>, String>
where
    I: IntoIterator<Item = S>,
    S: Into<String>,
{
    let raw: Vec<String> = args.into_iter().map(Into::into).collect();
    if !raw.iter().any(|a| a == "--live-prof-launch") {
        return Ok(None);
    }

    let mut game_dir: Option<PathBuf> = None;
    let mut source_dir: Option<PathBuf> = None;
    let mut server_raw: Option<String> = None;
    let mut explicit_port: Option<u16> = None;
    let mut mod_jar: Option<PathBuf> = None;
    let mut log_file: Option<PathBuf> = None;
    let mut extra_jvm_args: Vec<String> = Vec::new();
    let mut width: Option<u32> = None;
    let mut height: Option<u32> = None;
    let mut renderer: Option<String> = None;
    let mut display_mode: Option<String> = None;

    let mut i = 0usize;
    while i < raw.len() {
        let token = raw[i].as_str();
        if token == "--live-prof-launch" {
            i += 1;
            continue;
        }
        let (flag, inline_val) = match token.split_once('=') {
            Some((k, v)) if k.starts_with("--") => (k, Some(v)),
            _ => (token, None),
        };
        let next_val = |idx: &mut usize| -> Result<String, String> {
            if let Some(v) = inline_val {
                return Ok(v.to_owned());
            }
            *idx += 1;
            raw.get(*idx)
                .cloned()
                .ok_or_else(|| format!("Valeur manquante pour l'option {flag}."))
        };
        match flag {
            "--game-dir" => {
                let val = next_val(&mut i)?;
                if val.trim().is_empty() {
                    return Err("Le chemin --game-dir ne peut pas être vide.".to_owned());
                }
                game_dir = Some(PathBuf::from(val));
            }
            "--source-dir" => {
                let val = next_val(&mut i)?;
                if val.trim().is_empty() {
                    return Err("Le chemin --source-dir ne peut pas être vide.".to_owned());
                }
                source_dir = Some(PathBuf::from(val));
            }
            "--server" => {
                let val = next_val(&mut i)?.trim().to_owned();
                if val.is_empty() {
                    return Err("L'adresse --server ne peut pas être vide.".to_owned());
                }
                server_raw = Some(val);
            }
            "--port" => {
                let val = next_val(&mut i)?;
                let parsed = val
                    .trim()
                    .parse::<u16>()
                    .map_err(|_| format!("Valeur --port invalide : '{val}'."))?;
                if parsed == 0 {
                    return Err("Valeur --port doit être comprise entre 1 et 65535.".to_owned());
                }
                explicit_port = Some(parsed);
            }
            "--mod-jar" => {
                let val = next_val(&mut i)?;
                if val.trim().is_empty() {
                    return Err("Le chemin --mod-jar ne peut pas être vide.".to_owned());
                }
                mod_jar = Some(PathBuf::from(val));
            }
            "--log-file" => {
                let val = next_val(&mut i)?;
                if val.trim().is_empty() {
                    return Err("Le chemin --log-file ne peut pas être vide.".to_owned());
                }
                log_file = Some(PathBuf::from(val));
            }
            "--jvm-arg" => {
                let val = next_val(&mut i)?;
                if val.is_empty() || val.chars().any(char::is_control) {
                    return Err("Argument --jvm-arg invalide ou vide.".to_owned());
                }
                extra_jvm_args.push(val);
            }
            "--width" => {
                let val = next_val(&mut i)?;
                let parsed = val
                    .trim()
                    .parse::<u32>()
                    .map_err(|_| format!("Valeur --width invalide : '{val}'."))?;
                if parsed == 0 {
                    return Err("Valeur --width doit être supérieure à 0.".to_owned());
                }
                width = Some(parsed);
            }
            "--height" => {
                let val = next_val(&mut i)?;
                let parsed = val
                    .trim()
                    .parse::<u32>()
                    .map_err(|_| format!("Valeur --height invalide : '{val}'."))?;
                if parsed == 0 {
                    return Err("Valeur --height doit être supérieure à 0.".to_owned());
                }
                height = Some(parsed);
            }
            "--renderer" => {
                let val = next_val(&mut i)?.trim().to_ascii_lowercase();
                if val != "vulkan" && val != "opengl" {
                    return Err(format!(
                        "Rendu --renderer invalide ('{val}') : attendu 'vulkan' ou 'opengl'."
                    ));
                }
                renderer = Some(val);
            }
            "--display-mode" => {
                let val = next_val(&mut i)?.trim().to_ascii_lowercase();
                if !matches!(val.as_str(), "borderless" | "windowed" | "fullscreen") {
                    return Err(format!(
                        "Mode --display-mode invalide ('{val}') : attendu 'borderless', 'windowed' ou 'fullscreen'."
                    ));
                }
                display_mode = Some(val);
            }
            other => {
                return Err(format!("Option live-prof inconnue : '{other}'."));
            }
        }
        i += 1;
    }

    let game_dir = game_dir.ok_or_else(|| "Option requise manquante : --game-dir <dir>.".to_owned())?;
    let server_raw = server_raw.ok_or_else(|| "Option requise manquante : --server <host>.".to_owned())?;
    let clean_server = crate::config::sanitize_server_address(&server_raw)
        .ok_or_else(|| format!("Adresse --server invalide : '{server_raw}'."))?;
    let (host, parsed_port) = split_server_host_port(&clean_server);
    let port = explicit_port.unwrap_or(parsed_port);

    Ok(Some(LiveProfLaunchArgs {
        game_dir,
        source_dir,
        server: host,
        port,
        mod_jar,
        log_file,
        extra_jvm_args,
        width,
        height,
        renderer,
        display_mode,
    }))
}

fn wipe_and_remove_token_file(path: &Path) {
    if let Ok(meta) = std::fs::symlink_metadata(path) {
        if meta.file_type().is_file() {
            let len = (meta.len() as usize).clamp(64, 64 * 1024);
            let zeros = vec![0u8; len];
            if let Ok(mut f) = std::fs::OpenOptions::new().write(true).open(path) {
                let _ = f.seek(SeekFrom::Start(0));
                let _ = f.write_all(&zeros);
                let _ = f.sync_data();
                let _ = f.set_len(0);
            }
            let _ = std::fs::remove_file(path);
        }
    }
}

struct EphemeralTokenGuard(Option<PathBuf>);
impl Drop for EphemeralTokenGuard {
    fn drop(&mut self) {
        if let Some(ref path) = self.0 {
            wipe_and_remove_token_file(path);
        }
    }
}

fn create_ephemeral_token_file(
    target_dir: &Path,
    access_token: String,
    cleanup_stale: bool,
) -> Result<(EphemeralTokenGuard, PathBuf), String> {
    if cleanup_stale {
        if let Ok(entries) = std::fs::read_dir(target_dir) {
            let now = SystemTime::now();
            for entry in entries.flatten() {
                if !entry.file_type().is_ok_and(|ft| ft.is_file()) {
                    continue;
                }
                let os_name = entry.file_name();
                let name = os_name.to_string_lossy();
                if name.starts_with(".session_token_") && name.ends_with(".tmp") {
                    let is_stale = entry
                        .metadata()
                        .and_then(|m| m.modified())
                        .ok()
                        .and_then(|mt| now.duration_since(mt).ok())
                        .is_some_and(|age| age > Duration::from_secs(120));
                    if is_stale {
                        wipe_and_remove_token_file(&entry.path());
                    }
                }
            }
        }
    }
    static TOKEN_SEQ: AtomicU32 = AtomicU32::new(1);
    let nanos = SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_nanos())
        .unwrap_or(0);
    let seq = TOKEN_SEQ.fetch_add(1, Ordering::Relaxed);
    let nonce = {
        use std::collections::hash_map::RandomState;
        use std::hash::{BuildHasher, Hasher};
        let mut h = RandomState::new().build_hasher();
        h.write_u128(nanos);
        h.write_u32(seq);
        h.write_u32(std::process::id());
        h.finish()
    };
    let token_path = target_dir.join(format!(
        ".session_token_{}_{:016x}_{}.tmp",
        std::process::id(),
        nonce,
        seq
    ));
    let mut opts = std::fs::OpenOptions::new();
    opts.write(true).create_new(true);
    #[cfg(unix)]
    {
        use std::os::unix::fs::OpenOptionsExt;
        opts.mode(0o600);
    }
    let mut f = opts.open(&token_path).map_err(|e| {
        format!("Impossible de créer le pont de session éphémère sécurisé : {e}")
    })?;
    // Arme la garde immédiatement après création exclusive ; ferme `f` avant tout retour d'erreur (verrou Windows)
    let guard = EphemeralTokenGuard(Some(token_path.clone()));
    let write_res = f
        .write_all(access_token.as_bytes())
        .and_then(|()| f.flush())
        .and_then(|()| f.sync_data());
    drop(f);
    zeroize_string(access_token);
    write_res.map_err(|e| format!("Impossible d'écrire le jeton de session éphémère : {e}"))?;
    Ok((guard, token_path))
}

fn jar_has_ephemeral_session_bridge(jar_path: &Path) -> bool {
    File::open(jar_path)
        .ok()
        .and_then(|f| zip::ZipArchive::new(f).ok())
        .is_some_and(|mut z| {
            z.by_name("dev/purefps/core/EphemeralSessionBridge.class")
                .is_ok()
        })
}

fn mods_dir_has_ephemeral_session_bridge(game_dir: &Path) -> bool {
    std::fs::read_dir(game_dir.join("mods"))
        .ok()
        .into_iter()
        .flatten()
        .flatten()
        .any(|entry| {
            if !entry.file_type().is_ok_and(|ft| ft.is_file()) {
                return false;
            }
            let os_name = entry.file_name();
            if extract_purefps_jar_semver(&os_name.to_string_lossy()).is_none() {
                return false;
            }
            jar_has_ephemeral_session_bridge(&entry.path())
        })
}

fn canonicalize_best_effort(path: &Path) -> PathBuf {
    if let Ok(c) = std::fs::canonicalize(path) {
        return c;
    }
    let mut missing: Vec<std::ffi::OsString> = Vec::new();
    let mut cur = path.to_path_buf();
    while !cur.exists() {
        let Some(name) = cur.file_name() else {
            break;
        };
        missing.push(name.to_os_string());
        if !cur.pop() {
            break;
        }
    }
    let mut base = std::fs::canonicalize(&cur).unwrap_or(cur);
    for part in missing.into_iter().rev() {
        base.push(part);
    }
    base
}

fn paths_equal_canonical(a: &Path, b: &Path) -> bool {
    let ca = crate::platform::strip_windows_verbatim_prefix(&canonicalize_best_effort(a));
    let cb = crate::platform::strip_windows_verbatim_prefix(&canonicalize_best_effort(b));
    #[cfg(windows)]
    {
        ca.to_string_lossy()
            .trim_end_matches(['\\', '/'])
            .eq_ignore_ascii_case(cb.to_string_lossy().trim_end_matches(['\\', '/']))
    }
    #[cfg(not(windows))]
    {
        ca == cb
    }
}

fn read_custom_main_menu_flag(game_dir: &Path) -> bool {
    let props_path = game_dir.join("config").join("purefps.properties");
    let Some(content) = read_regular_file_head_lossy(&props_path, 256 * 1024) else {
        return true;
    };
    for line in content.lines() {
        if let Some(rest) = line.trim().strip_prefix("customMainMenu=") {
            return !rest.trim().eq_ignore_ascii_case("false");
        }
    }
    true
}

fn validate_and_install_live_prof_mod_jar(game_dir: &Path, mod_jar: &Path) -> Result<(), String> {
    let abs_src = if mod_jar.is_absolute() {
        mod_jar.to_path_buf()
    } else {
        std::env::current_dir()
            .map_err(|e| format!("Dossier courant inaccessible : {e}"))?
            .join(mod_jar)
    };
    if !is_regular_file(&abs_src) {
        return Err(format!("Mod JAR introuvable : {}", abs_src.display()));
    }
    let mut magic = [0u8; 4];
    {
        let mut f = File::open(&abs_src)
            .map_err(|e| format!("Ouverture mod JAR impossible : {e}"))?;
        f.read_exact(&mut magic)
            .map_err(|_| "Mod JAR invalide ou tronqué (magic PK manquant).".to_owned())?;
    }
    if magic != [b'P', b'K', 0x03, 0x04] {
        return Err("Mod JAR invalide : signature ZIP PK\\x03\\x04 absente.".to_owned());
    }
    if !jar_has_ephemeral_session_bridge(&abs_src) {
        return Err(
            "Mod JAR invalide : dev/purefps/core/EphemeralSessionBridge.class introuvable."
                .to_owned(),
        );
    }

    let jar_name = abs_src
        .file_name()
        .and_then(|n| n.to_str())
        .filter(|n| !n.is_empty() && ends_with_ci(n, ".jar"))
        .ok_or_else(|| "Nom de fichier --mod-jar invalide (.jar attendu).".to_owned())?;

    let mods_dir = game_dir.join("mods");
    std::fs::create_dir_all(&mods_dir)
        .map_err(|e| format!("Création dossier mods impossible : {e}"))?;
    let dst_path = mods_dir.join(jar_name);
    let same_file = dst_path.exists() && paths_equal_canonical(&abs_src, &dst_path);

    if let Ok(entries) = std::fs::read_dir(&mods_dir) {
        for entry in entries.flatten() {
            if !entry.file_type().is_ok_and(|ft| ft.is_file()) {
                continue;
            }
            let entry_path = entry.path();
            let name_os = entry.file_name();
            let name = name_os.to_string_lossy();
            if crate::fs_utils::starts_with_ci(&name, "purefps-") && ends_with_ci(&name, ".jar") {
                if paths_equal_canonical(&entry_path, &dst_path) {
                    continue;
                }
                let _ = std::fs::remove_file(&entry_path);
            }
        }
    }

    if !same_file {
        copy_file_atomic(&abs_src, &dst_path)
            .map_err(|e| format!("Copie atomique du mod JAR impossible : {e}"))?;
    }
    Ok(())
}

/// Lance Minecraft 1.8.9 en mode profilage live (`--live-prof-launch`) sans WebView2,
/// sans écrire dans `%APPDATA%\.PureFPS` ni rafraîchir/sauvegarder les jetons OAuth.
pub fn run_live_prof_launch(args: LiveProfLaunchArgs) -> i32 {
    match run_live_prof_launch_inner(args) {
        Ok(code) => code,
        Err(err) => {
            let mut stderr = std::io::stderr();
            let _ = writeln!(stderr, "[LIVE-PROF] Error: {err}");
            let _ = stderr.flush();
            1
        }
    }
}

fn run_live_prof_launch_inner(args: LiveProfLaunchArgs) -> Result<i32, String> {
    let cwd = std::env::current_dir()
        .map_err(|e| format!("Dossier courant inaccessible : {e}"))?;
    let default_purefps_dir = PathBuf::from(resolve_user_appdata()).join(".PureFPS");
    let source_dir = match args.source_dir {
        Some(ref p) if p.is_absolute() => p.clone(),
        Some(ref p) => cwd.join(p),
        None => default_purefps_dir.clone(),
    };
    let game_dir = if args.game_dir.is_absolute() {
        args.game_dir.clone()
    } else {
        cwd.join(&args.game_dir)
    };

    let game_dir_str = game_dir.to_string_lossy().into_owned();
    let source_dir_str = source_dir.to_string_lossy().into_owned();
    if game_dir_str.trim().is_empty()
        || is_unc_or_control_path(&game_dir_str)
        || game_dir.components().any(|c| matches!(c, Component::ParentDir))
    {
        return Err("Chemin --game-dir invalide ou non sécurisé.".to_owned());
    }
    if source_dir_str.trim().is_empty()
        || is_unc_or_control_path(&source_dir_str)
        || source_dir.components().any(|c| matches!(c, Component::ParentDir))
    {
        return Err("Chemin --source-dir invalide ou non sécurisé.".to_owned());
    }
    if paths_equal_canonical(&game_dir, &default_purefps_dir)
        || paths_equal_canonical(&game_dir, &source_dir)
    {
        return Err(
            "Le dossier --game-dir ne peut pas être identique à %APPDATA%\\.PureFPS ni à --source-dir."
                .to_owned(),
        );
    }

    let clean_server = crate::config::sanitize_server_address(&args.server)
        .ok_or_else(|| format!("Adresse --server invalide : '{}'.", args.server))?;
    let (host, parsed_port) = split_server_host_port(&clean_server);
    let port = if args.port == 0 {
        return Err("Valeur --port doit être comprise entre 1 et 65535.".to_owned());
    } else if parsed_port != crate::config::DEFAULT_MC_PORT
        && args.port == crate::config::DEFAULT_MC_PORT
    {
        parsed_port
    } else {
        args.port
    };

    let prefs = crate::config::load_launcher_prefs_readonly(&source_dir);
    let is_vulkan = match args.renderer.as_deref() {
        Some(r) if r.eq_ignore_ascii_case("vulkan") => true,
        Some(r) if r.eq_ignore_ascii_case("opengl") => false,
        Some(other) => {
            return Err(format!(
                "Rendu --renderer invalide ('{other}') : attendu 'vulkan' ou 'opengl'."
            ));
        }
        None => prefs.instance_flavor == InstanceFlavor::VulkanBeta,
    };

    let display_mode = match args.display_mode.as_deref() {
        Some(m) => {
            let low = m.trim().to_ascii_lowercase();
            if !matches!(low.as_str(), "borderless" | "windowed" | "fullscreen") {
                return Err(format!(
                    "Mode --display-mode invalide ('{m}') : attendu 'borderless', 'windowed' ou 'fullscreen'."
                ));
            }
            low
        }
        None => normalize_display_mode(&prefs.display_mode),
    };

    let acc = crate::config::load_microsoft_account_readonly(&source_dir)?
        .ok_or_else(|| "Cached Microsoft token expired — refresh via MashClient UI".to_owned())?;
    if !crate::auth::is_cached_mc_token_usable(&acc) {
        return Err("Cached Microsoft token expired — refresh via MashClient UI".to_owned());
    }

    std::fs::create_dir_all(&game_dir)
        .map_err(|e| format!("Impossible de créer le dossier de jeu live-prof : {e}"))?;

    if let Some(ref mod_jar) = args.mod_jar {
        validate_and_install_live_prof_mod_jar(&game_dir, mod_jar)?;
    } else if !mods_dir_has_ephemeral_session_bridge(&game_dir) {
        return Err(
            "Le mod PureFPS installé dans --game-dir/mods ne prend pas en charge EphemeralSessionBridge.class."
                .to_owned(),
        );
    }

    let libs_dir = source_dir.join("libraries");
    let assets_dir = source_dir.join("assets");
    if !libs_dir.is_dir() {
        return Err(format!(
            "Bibliothèques partagées introuvables dans {}.",
            libs_dir.display()
        ));
    }
    if !assets_dir.is_dir() || !is_regular_file(&assets_dir.join("indexes").join("1.8.json")) {
        return Err(format!(
            "Assets Minecraft 1.8 partagés introuvables dans {}.",
            assets_dir.display()
        ));
    }

    let prefer_console_java = args.log_file.is_some();
    let (java_exe, natives_dir, vulkan_dll_in_natives) =
        resolve_qa_java_and_natives(&source_dir, is_vulkan, prefer_console_java)?;

    let libs_dir_str = libs_dir.to_string_lossy().into_owned();
    let assets_dir_str = assets_dir.to_string_lossy().into_owned();
    let classpath = build_classpath(&libs_dir_str)?;

    let username = acc.username.trim().to_owned();
    let clean_uuid = crate::auth::normalize_mc_uuid(&acc.uuid);
    let access_token = acc.access_token;
    let user_type = "msa";
    validate_jvm_launch_inputs(
        &username,
        &clean_uuid,
        &access_token,
        user_type,
        &game_dir_str,
        &assets_dir_str,
        &libs_dir_str,
        &java_exe,
        &natives_dir,
    )?;

    let (_ephemeral_token_guard, session_token_file) =
        create_ephemeral_token_file(&std::env::temp_dir(), access_token, false)?;

    let alsoft_ini = {
        let mut content = build_low_latency_alsoft_ini().to_owned();
        if let Some(dev) = read_configured_audio_output_device(&game_dir) {
            content.push_str(&format!("device = {dev}\n"));
        }
        let cfg_dir = game_dir.join("config");
        let _ = std::fs::create_dir_all(&cfg_dir);
        let game_ini = cfg_dir.join("mashclient_alsoft.ini");
        write_text_atomic(&game_ini, &content, false).ok().map(|()| game_ini)
    };

    let (primary_w, primary_h) = crate::platform::query_primary_screen_size();
    let req_w = args.width.unwrap_or(primary_w);
    let req_h = args.height.unwrap_or(primary_h);
    let (win_w, win_h) = if display_mode == "windowed" {
        let w = req_w.clamp(854, 16384);
        let h = req_h.clamp(480, 16384);
        if args.width.is_none() && args.height.is_none() {
            (w.min(1280), h.min(720))
        } else {
            (w, h)
        }
    } else if display_mode == "borderless" && !prefs.borderless_dwm_safe {
        (req_w.clamp(854, 16384), req_h.clamp(480, 16384))
    } else {
        compute_launch_window_dimensions(&game_dir, req_w, req_h)
    };

    let ram_mb = prefs.ram_mb.clamp(1024, 65536);
    let zink_shader_cache = is_vulkan.then(|| game_dir.join("cache").join("zink-shaders"));

    let server_override = if read_custom_main_menu_flag(&game_dir) {
        let entry = crate::config::QuickServerEntry {
            id: "liveprof".to_owned(),
            name: "LiveProf".to_owned(),
            address: format!("{host}:{port}"),
        };
        write_or_clear_quick_server_file(&game_dir_str, Some(&entry));
        None
    } else {
        write_or_clear_quick_server_file(&game_dir_str, None);
        Some((host.as_str(), port))
    };

    let mut cmd = build_minecraft_command(&MinecraftCommandConfig {
        java_exe: &java_exe,
        game_dir: &game_dir,
        assets_dir: &assets_dir_str,
        natives_dir: &natives_dir,
        classpath: &classpath,
        username: &username,
        clean_uuid: &clean_uuid,
        access_token: "__MASHCLIENT_EPHEMERAL__",
        user_type,
        ram_mb,
        win_w,
        win_h,
        is_vulkan,
        vulkan_dll_in_natives: vulkan_dll_in_natives.as_deref(),
        zink_shader_cache_dir: zink_shader_cache.as_deref(),
        alsoft_ini: alsoft_ini.as_deref(),
        seamless_launch: false,
        display_mode: &display_mode,
        is_qa_mode: false,
        extra_jvm_args: &args.extra_jvm_args,
        session_token_file: Some(session_token_file.as_path()),
        server_override,
        enable_jvm_perf_data: true,
        initial_heap_mb: 4096,
    });

    if let Some(ref log_path) = args.log_file {
        let log_str = log_path.to_string_lossy();
        if log_str.trim().is_empty() || is_unc_or_control_path(&log_str) {
            return Err("Chemin --log-file invalide ou non sécurisé.".to_owned());
        }
        if let Some(parent) = log_path.parent() {
            if !parent.as_os_str().is_empty() {
                std::fs::create_dir_all(parent)
                    .map_err(|e| format!("Création dossier parent --log-file impossible : {e}"))?;
            }
        }
        let f = std::fs::OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(true)
            .open(log_path)
            .map_err(|e| format!("Ouverture --log-file impossible : {e}"))?;
        let out_f = f
            .try_clone()
            .map_err(|e| format!("Clonage handle stdout --log-file impossible : {e}"))?;
        let err_f = f
            .try_clone()
            .map_err(|e| format!("Clonage handle stderr --log-file impossible : {e}"))?;
        cmd.stdout(Stdio::from(out_f)).stderr(Stdio::from(err_f));
        drop(f);
    } else {
        cmd.stdout(Stdio::inherit()).stderr(Stdio::inherit());
    }

    let mut child = cmd.spawn().map_err(|e| {
        format!(
            "Impossible de lancer la JVM LiveProf ({}) : {e}",
            java_exe.display()
        )
    })?;
    let child_pid = child.id();

    let mut stdout = std::io::stdout();
    let _ = writeln!(stdout, "[LIVE-PROF] CHILD_PID={child_pid}");
    let _ = stdout.flush();

    let status = child
        .wait()
        .map_err(|e| format!("Attente du processus JVM LiveProf impossible : {e}"))?;
    Ok(status.code().unwrap_or(if status.success() { 0 } else { 1 }))
}

struct MinecraftCommandConfig<'a> {
    java_exe: &'a Path,
    game_dir: &'a Path,
    assets_dir: &'a str,
    natives_dir: &'a Path,
    classpath: &'a str,
    username: &'a str,
    clean_uuid: &'a str,
    access_token: &'a str,
    user_type: &'a str,
    ram_mb: u32,
    win_w: u32,
    win_h: u32,
    is_vulkan: bool,
    vulkan_dll_in_natives: Option<&'a Path>,
    zink_shader_cache_dir: Option<&'a Path>,
    alsoft_ini: Option<&'a Path>,
    seamless_launch: bool,
    display_mode: &'a str,
    is_qa_mode: bool,
    extra_jvm_args: &'a [String],
    session_token_file: Option<&'a Path>,
    server_override: Option<(&'a str, u16)>,
    pub enable_jvm_perf_data: bool,
    initial_heap_mb: u32,
}

/// Calcule `(Xms, Xmx)` en Mo selon la mémoire réelle du PC : une JVM qui réserve plus que la RAM libre
/// force Windows à paginer, ce qui coûte bien plus de FPS que quelques agrandissements du tas.
/// Des valeurs système à 0 signifient « inconnu ».
fn plan_heap_mb(requested_mb: u32, total_mb: u64, avail_mb: u64) -> (u32, u32) {
    let mut max_mb = requested_mb.clamp(1024, 65536);
    if total_mb > 0 {
        let ceiling = total_mb.saturating_sub(2048).max(1024);
        max_mb = max_mb.min(u32::try_from(ceiling).unwrap_or(u32::MAX));
    }
    let mut initial_mb = max_mb.min(4096);
    if avail_mb > 0 {
        let half_free = u32::try_from(avail_mb / 2).unwrap_or(u32::MAX);
        initial_mb = initial_mb.min(half_free.max(1024));
    }
    (initial_mb, max_mb)
}

fn build_minecraft_command(cfg: &MinecraftCommandConfig<'_>) -> Command {
    let min_mem_mb = cfg.initial_heap_mb.min(cfg.ram_mb);
    let cpu_threads = std::thread::available_parallelism()
        .map(|n| n.get())
        .unwrap_or(4);
    let conc_gc_threads = (cpu_threads / 4).clamp(1, 4);
    let parallel_gc_threads = (cpu_threads / 2).clamp(2, 8);
    let region_size_mb = if cfg.ram_mb > 4096 { 16 } else { 8 };

    let mut cmd = Command::new(cfg.java_exe);
    cmd.current_dir(cfg.game_dir)
        .env_remove("SHIM_MCCOMPAT")
        .env("__GL_THREADED_OPTIMIZATIONS", "1")
        .env("ALSOFT_DRIVERS", "mmdevapi,dsound");
    if let Some(pref_dev) = read_configured_audio_output_device(cfg.game_dir) {
        cmd.env("ALSOFT_DEFAULT_DEVICE", pref_dev);
    }
    if cfg.is_vulkan {
        // Désactive les couches Vulkan implicites (ReShade64, VkLayer_feed_vk.dll...)
        // sur Zink aussi bien en lancement normal qu'en mode QA.
        cmd.envs([
            ("DISABLE_VK_LAYER_reshade_1", "1"),
            ("DISABLE_VK_LAYER_feed_vk", "1"),
            ("VK_LOADER_LAYERS_DISABLE", "~implicit~"),
        ]);
        let mut path_entries: Vec<PathBuf> = vec![cfg.natives_dir.to_path_buf()];
        if let Some(vk_bin_dir) = cfg.java_exe.parent() {
            path_entries.push(vk_bin_dir.to_path_buf());
        }
        if let Some(orig_path) = std::env::var_os("PATH") {
            path_entries.extend(std::env::split_paths(&orig_path));
        }
        if let Ok(joined_path) = std::env::join_paths(&path_entries) {
            cmd.env("PATH", joined_path);
        }
        if let Some(zink_shader_cache) = cfg.zink_shader_cache_dir {
            let _ = std::fs::create_dir_all(zink_shader_cache);
            cmd.env("MESA_SHADER_CACHE_DIR", zink_shader_cache);
        }
        // Sur Windows, les variables d'environnement sont insensibles à la casse :
        // - WGL_SWAP_INTERVAL / wgl_swap_interval : supprimer impérativement (Mesa 26.3 refuse "0" car plage [1..4],
        //   et wglSwapIntervalEXT ignore l'appel tant que getenv("WGL_SWAP_INTERVAL") != NULL).
        // - GALLIUM_THREAD / mesa_glthread_driver : éviter le conflit de double file GL multithread.
        // - MESA_NO_ERROR=1 écraserait mesa_no_error=true (booléen requis par Mesa 26.3).
        cmd.env_remove("WGL_SWAP_INTERVAL")
            .env_remove("wgl_swap_interval")
            .env_remove("GALLIUM_THREAD")
            .env_remove("mesa_glthread_driver")
            .envs([
                ("GALLIUM_DRIVER", "zink"),
                ("MESA_LOADER_DRIVER_OVERRIDE", "zink"),
                ("LIBGL_ALWAYS_SOFTWARE", "0"),
                ("zink_shader_object_enable", "true"),
                ("mesa_no_error", "true"),
                ("mesa_glthread", "true"),
                ("MESA_VK_WSI_PRESENT_MODE", "immediate"),
                ("MESA_SHADER_CACHE_DISABLE", "false"),
                ("MESA_SHADER_CACHE_MAX_SIZE", "2G"),
                ("wgl_frame_latency", "2"),
                ("vblank_mode", "0"),
            ]);
    }
    if let Some(ini_path) = cfg.alsoft_ini {
        cmd.env("ALSOFT_CONF", ini_path);
    }
    cmd.args([
        format!("-Xms{min_mem_mb}M"),
        format!("-Xmx{}M", cfg.ram_mb),
    ])
    .args([
        "-XX:+IgnoreUnrecognizedVMOptions",
        "-XX:+UnlockExperimentalVMOptions",
        "-XX:+UseG1GC",
    ])
    .args([
        format!("-XX:ParallelGCThreads={parallel_gc_threads}"),
        format!("-XX:ConcGCThreads={conc_gc_threads}"),
        format!("-XX:G1HeapRegionSize={region_size_mb}M"),
    ])
    .args([
        "-XX:G1NewSizePercent=25",
        "-XX:G1MaxNewSizePercent=40",
        "-XX:MaxGCPauseMillis=10",
        "-XX:InitiatingHeapOccupancyPercent=35",
        "-XX:G1MixedGCCountTarget=8",
        "-XX:G1MixedGCLiveThresholdPercent=85",
        "-XX:G1HeapWastePercent=5",
        "-XX:G1ReservePercent=15",
        "-XX:SoftRefLRUPolicyMSPerMB=50",
        "-XX:+AlwaysPreTouch",
        "-XX:+DisableExplicitGC",
        "-XX:+ParallelRefProcEnabled",
    ]);
    if !cfg.enable_jvm_perf_data {
        cmd.arg("-XX:+PerfDisableSharedMem");
    }
    cmd.args([
        "-XX:ReservedCodeCacheSize=256M",
        "-XX:InitialCodeCacheSize=64M",
        "-XX:MaxInlineLevel=15",
        "-XX:FreqInlineSize=500",
        "-XX:InlineSmallCode=2000",
        "-XX:BiasedLockingStartupDelay=0",
        "-Dsun.java2d.dpiaware=true",
        "-Djava.net.preferIPv4Stack=true",
        "-Dlog4j2.formatMsgNoLookups=true",
        "-Dfml.ignoreInvalidMinecraftCertificates=true",
        "-Dfml.ignorePatchDiscrepancies=true",
        "-Dorg.lwjgl.opengl.Display.allowSoftwareOpenGL=false",
        if cfg.seamless_launch && !cfg.is_qa_mode && cfg.display_mode == "borderless" {
            "-Dpurefps.seamlessLaunch=true"
        } else {
            "-Dpurefps.seamlessLaunch=false"
        },
    ]);
    if !cfg.is_qa_mode && cfg.display_mode == "borderless" {
        cmd.arg("-Dorg.lwjgl.opengl.Window.undecorated=true");
    }
    if cfg.is_vulkan {
        cmd.arg("-Dpurefps.rendererBackend=vulkan");
        if let Some(vk_dll) = cfg.vulkan_dll_in_natives {
            let vk_dll_str = vk_dll.to_string_lossy();
            if !is_unc_or_control_path(&vk_dll_str) {
                cmd.arg(format!("-Dpurefps.vulkanDllPath={vk_dll_str}"));
            }
        }
    }
    for extra in cfg.extra_jvm_args {
        cmd.arg(extra);
    }
    if let Some(token_path) = cfg.session_token_file {
        cmd.env("MASHCLIENT_SESSION_TOKEN_FILE", token_path);
    }

    let win_w_str = cfg.win_w.to_string();
    let win_h_str = cfg.win_h.to_string();
    let game_dir_str = cfg.game_dir.to_string_lossy();
    cmd.arg(format!("-Djava.library.path={}", cfg.natives_dir.display()))
        .arg(format!("-Dorg.lwjgl.librarypath={}", cfg.natives_dir.display()))
        .args([
            "-cp",
            cfg.classpath,
            "net.minecraft.launchwrapper.Launch",
            "--username",
            cfg.username,
            "--version",
            "1.8.9",
            "--gameDir",
            game_dir_str.as_ref(),
            "--assetsDir",
            cfg.assets_dir,
            "--assetIndex",
            "1.8",
            "--uuid",
            cfg.clean_uuid,
            "--accessToken",
            cfg.access_token,
            "--userType",
            cfg.user_type,
            "--width",
            &win_w_str,
            "--height",
            &win_h_str,
            "--tweakClass",
            "net.minecraftforge.fml.common.launcher.FMLTweaker",
        ]);

    if let Some((host, port)) = cfg.server_override {
        cmd.arg("--server").arg(host).arg("--port").arg(port.to_string());
    }

    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(
            crate::platform::CREATE_NO_WINDOW | crate::platform::ABOVE_NORMAL_PRIORITY_CLASS,
        );
    }

    cmd
}

fn select_java_binary(preferred: &Path, prefer_console_java: bool) -> Option<PathBuf> {
    let fname = preferred.file_name()?.to_string_lossy().to_ascii_lowercase();
    let (primary, fallback) = if prefer_console_java {
        match fname.as_str() {
            "javaw.exe" => (preferred.with_file_name("java.exe"), preferred.to_path_buf()),
            "javaw" => (preferred.with_file_name("java"), preferred.to_path_buf()),
            _ => (preferred.to_path_buf(), preferred.to_path_buf()),
        }
    } else {
        match fname.as_str() {
            "java.exe" => (preferred.with_file_name("javaw.exe"), preferred.to_path_buf()),
            "java" => (preferred.with_file_name("javaw"), preferred.to_path_buf()),
            _ => (preferred.to_path_buf(), preferred.to_path_buf()),
        }
    };
    if is_regular_file(&primary) {
        Some(primary)
    } else if is_regular_file(&fallback) {
        Some(fallback)
    } else {
        None
    }
}

fn read_java_path_readonly(storage_dir: &Path) -> Option<PathBuf> {
    let raw = read_regular_file_head_lossy(&storage_dir.join("launcher.json"), 256 * 1024)?;
    let parsed: serde_json::Value = serde_json::from_str(&raw).ok()?;
    let java_str = parsed.get("java_path")?.as_str()?.trim();
    if java_str.is_empty() || is_unc_or_control_path(java_str) {
        return None;
    }
    let path = PathBuf::from(java_str);
    is_regular_file(&path).then_some(path)
}

fn resolve_qa_java_and_natives(
    storage_dir: &Path,
    is_vulkan: bool,
    prefer_console_java: bool,
) -> Result<(PathBuf, PathBuf, Option<PathBuf>), String> {
    let has_dll = |dir: &Path, fname: &str, min_bytes: u64| {
        std::fs::symlink_metadata(dir.join(fname))
            .is_ok_and(|m| m.file_type().is_file() && m.len() > min_bytes)
    };

    if is_vulkan {
        let vk_jre_root = storage_dir.join("runtimes").join("vulkan-jre8");
        let vk_bin = vk_jre_root.join("bin");
        let vk_rt_jar = vk_jre_root.join("lib").join("rt.jar");
        if !vk_bin.is_dir() || !is_regular_file(&vk_rt_jar) {
            return Err(format!(
                "Runtime Vulkan JRE8 introuvable dans {} (installez-le d'abord via le launcher).",
                vk_jre_root.display()
            ));
        }
        let target_name = if prefer_console_java {
            "java.exe"
        } else {
            "javaw.exe"
        };
        let java_exe = select_java_binary(&vk_bin.join(target_name), prefer_console_java)
            .ok_or_else(|| {
                format!(
                    "Exécutable Java Vulkan introuvable dans {}.",
                    vk_bin.display()
                )
            })?;
        let dotlocal_name = format!(
            "{}.local",
            java_exe
                .file_name()
                .map(|n| n.to_string_lossy().into_owned())
                .unwrap_or_else(|| target_name.to_owned())
        );
        if !is_regular_file(&vk_bin.join(&dotlocal_name)) {
            return Err(format!(
                "Redirection DotLocal manquante pour Vulkan : {}.",
                vk_bin.join(&dotlocal_name).display()
            ));
        }
        let natives_dir = storage_dir.join("natives-1.8.9-vulkan");
        if !natives_dir.is_dir()
            || !has_dll(&natives_dir, "lwjgl64.dll", 1024)
            || !has_dll(&natives_dir, "OpenAL64.dll", 1024)
        {
            return Err(format!(
                "Natives Vulkan 64-bit absentes ou incomplètes dans {}.",
                natives_dir.display()
            ));
        }
        let vulkan_dll = ["opengl32.dll", "zinkgl32.dll"]
            .into_iter()
            .map(|n| natives_dir.join(n))
            .find(|p| is_regular_file(p) && std::fs::metadata(p).is_ok_and(|m| m.len() > 65_536))
            .ok_or_else(|| {
                format!(
                    "DLL Mesa3D Zink (opengl32.dll / zinkgl32.dll) introuvable dans {}.",
                    natives_dir.display()
                )
            })?;
        Ok((java_exe, natives_dir, Some(vulkan_dll)))
    } else {
        let natives_dir = storage_dir.join("natives-1.8.9");
        if !natives_dir.is_dir()
            || !has_dll(&natives_dir, "lwjgl64.dll", 1024)
            || !has_dll(&natives_dir, "OpenAL64.dll", 1024)
        {
            return Err(format!(
                "Natives OpenGL 64-bit absentes ou incomplètes dans {}.",
                natives_dir.display()
            ));
        }
        let base_java = read_java_path_readonly(storage_dir).or_else(|| {
            let appdata = resolve_user_appdata();
            let local_appdata = crate::config::resolve_user_local_appdata();
            let detected = crate::config::detect_java8_path(&appdata, &local_appdata);
            (!detected.is_empty()).then(|| PathBuf::from(detected))
        });
        let base_java = base_java.ok_or_else(|| {
            "Runtime Java 8 64-bit introuvable (ni dans launcher.json ni sur le système)."
                .to_owned()
        })?;
        let java_exe = select_java_binary(&base_java, prefer_console_java).ok_or_else(|| {
            format!(
                "Exécutable Java 8 introuvable depuis {}.",
                base_java.display()
            )
        })?;
        Ok((java_exe, natives_dir, None))
    }
}

/// Lance Minecraft 1.8.9 en mode headless QA sans WebView2 et sans modifier `%APPDATA%\.PureFPS` ni `launcher.json`.
pub fn run_qa_headless_launch(opts: QaLaunchOptions) -> Result<i32, String> {
    let renderer = opts.renderer.trim().to_ascii_lowercase();
    let is_vulkan = match renderer.as_str() {
        "vulkan" => true,
        "opengl" => false,
        other => {
            return Err(format!(
                "Rendu QA invalide ('{other}') : attendu 'vulkan' ou 'opengl'."
            ));
        }
    };

    let game_dir = if opts.game_dir.is_absolute() {
        opts.game_dir
    } else {
        std::env::current_dir()
            .map_err(|e| format!("Dossier courant inaccessible : {e}"))?
            .join(opts.game_dir)
    };
    let game_dir_str = game_dir.to_string_lossy().into_owned();
    if game_dir_str.trim().is_empty()
        || is_unc_or_control_path(&game_dir_str)
        || game_dir.components().any(|c| matches!(c, Component::ParentDir))
    {
        return Err("Chemin --game-dir invalide ou non sécurisé.".to_owned());
    }
    std::fs::create_dir_all(&game_dir)
        .map_err(|e| format!("Impossible de créer le dossier de jeu QA : {e}"))?;

    let storage_dir = app_storage_dir();
    let libs_dir = storage_dir.join("libraries");
    let assets_dir = storage_dir.join("assets");
    if !libs_dir.is_dir() {
        return Err(format!(
            "Bibliothèques partagées introuvables dans {}.",
            libs_dir.display()
        ));
    }
    if !assets_dir.is_dir() || !is_regular_file(&assets_dir.join("indexes").join("1.8.json")) {
        return Err(format!(
            "Assets Minecraft 1.8 partagés introuvables dans {}.",
            assets_dir.display()
        ));
    }

    let prefer_console_java = opts.log_file.is_some();
    let (java_exe, natives_dir, vulkan_dll_in_natives) =
        resolve_qa_java_and_natives(&storage_dir, is_vulkan, prefer_console_java)?;

    let libs_dir_str = libs_dir.to_string_lossy().into_owned();
    let assets_dir_str = assets_dir.to_string_lossy().into_owned();
    let classpath = build_classpath(&libs_dir_str)?;
    let username = opts.username.trim().to_owned();
    let clean_uuid = offline_uuid_hex(&username);
    validate_jvm_launch_inputs(
        &username,
        &clean_uuid,
        "0",
        "legacy",
        &game_dir_str,
        &assets_dir_str,
        &libs_dir_str,
        &java_exe,
        &natives_dir,
    )?;

    let alsoft_ini = {
        let mut content = build_low_latency_alsoft_ini().to_owned();
        if let Some(dev) = read_configured_audio_output_device(&game_dir) {
            content.push_str(&format!("device = {dev}\n"));
        }
        let cfg_dir = game_dir.join("config");
        let _ = std::fs::create_dir_all(&cfg_dir);
        let game_ini = cfg_dir.join("mashclient_alsoft.ini");
        write_text_atomic(&game_ini, &content, false).ok().map(|()| game_ini)
    };
    let (win_w, win_h) = compute_launch_window_dimensions(&game_dir, opts.width, opts.height);
    let ram_mb = opts.ram_mb.clamp(1024, 65536);
    let zink_shader_cache = is_vulkan.then(|| game_dir.join("cache").join("zink-shaders"));

    let mut cmd = build_minecraft_command(&MinecraftCommandConfig {
        java_exe: &java_exe,
        game_dir: &game_dir,
        assets_dir: &assets_dir_str,
        natives_dir: &natives_dir,
        classpath: &classpath,
        username: &username,
        clean_uuid: &clean_uuid,
        access_token: "0",
        user_type: "legacy",
        ram_mb,
        win_w,
        win_h,
        is_vulkan,
        vulkan_dll_in_natives: vulkan_dll_in_natives.as_deref(),
        zink_shader_cache_dir: zink_shader_cache.as_deref(),
        alsoft_ini: alsoft_ini.as_deref(),
        seamless_launch: false,
        display_mode: "windowed",
        is_qa_mode: true,
        extra_jvm_args: &opts.extra_jvm_args,
        session_token_file: None,
        server_override: None,
        enable_jvm_perf_data: false,
        initial_heap_mb: 4096,
    });

    let mut log_header_handle: Option<File> = None;
    if let Some(ref log_path) = opts.log_file {
        let log_str = log_path.to_string_lossy();
        if log_str.trim().is_empty() || is_unc_or_control_path(&log_str) {
            return Err("Chemin --log-file invalide ou non sécurisé.".to_owned());
        }
        if let Some(parent) = log_path.parent() {
            if !parent.as_os_str().is_empty() {
                std::fs::create_dir_all(parent)
                    .map_err(|e| format!("Création dossier parent --log-file impossible : {e}"))?;
            }
        }
        let f = std::fs::OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(true)
            .open(log_path)
            .map_err(|e| format!("Ouverture --log-file impossible : {e}"))?;
        let out_f = f
            .try_clone()
            .map_err(|e| format!("Clonage handle stdout --log-file impossible : {e}"))?;
        let err_f = f
            .try_clone()
            .map_err(|e| format!("Clonage handle stderr --log-file impossible : {e}"))?;
        cmd.stdout(Stdio::from(out_f)).stderr(Stdio::from(err_f));
        log_header_handle = Some(f);
    } else {
        cmd.stdout(Stdio::inherit()).stderr(Stdio::inherit());
    }

    let mut child = cmd
        .spawn()
        .map_err(|e| format!("Impossible de lancer la JVM QA ({}) : {e}", java_exe.display()))?;
    let child_pid = child.id();

    let pid_line = format!("QA_CHILD_PID={child_pid}\n");
    if let Some(mut f) = log_header_handle.take() {
        let _ = f.write_all(pid_line.as_bytes());
        let _ = f.flush();
    }
    let _ = std::io::stderr().write_all(pid_line.as_bytes());
    let _ = std::io::stderr().flush();

    let status = child
        .wait()
        .map_err(|e| format!("Attente du processus JVM QA impossible : {e}"))?;
    Ok(status.code().unwrap_or(if status.success() { 0 } else { 1 }))
}

#[allow(clippy::too_many_arguments)]
pub fn run_direct_jvm_blocking(
    mut prefs: LauncherPrefs,
    username: String,
    uuid: String,
    access_token: String,
    user_type: String,
    screen_w: u32,
    screen_h: u32,
    proxy: EventLoopProxy<AppEvent>,
    active_game_pid: Arc<AtomicU32>,
    manual_diag_flag: Arc<AtomicBool>,
    cancel_flag: Arc<AtomicBool>,
) -> Result<(), String> {
    let is_vulkan = prefs.instance_flavor == InstanceFlavor::VulkanBeta;
    let initial_dir = crate::runtimes::resolve_active_game_dir(&prefs);
    let timeline = Arc::new(DiagnosticTimeline::new(
        PathBuf::from(&initial_dir),
        PathBuf::from(&prefs.java_path),
        prefs.ram_mb,
        is_vulkan,
    )
    .with_cancel(cancel_flag));

    let res = run_direct_jvm_inner(
        &mut prefs,
        username,
        uuid,
        access_token,
        user_type,
        screen_w,
        screen_h,
        &proxy,
        &active_game_pid,
        &manual_diag_flag,
        &timeline,
    );

    active_game_pid.store(0, Ordering::Release);
    let _ = proxy.send_event(AppEvent::LaunchProgress(LaunchProgressInfo::inactive()));

    if let Err(err_msg) = res {
        if err_msg == LAUNCH_CANCELLED {
            return Err(err_msg);
        }
        let is_fr = prefs.language == "fr";
        let base_report = CrashReportInfo {
            title: if is_fr {
                "Échec du lancement de Minecraft".to_owned()
            } else {
                "Minecraft Launch Aborted".to_owned()
            },
            summary: err_msg.clone(),
            details: err_msg,
            exit_code: None,
            report_path: None,
            suspected_mod_file: None,
            is_not_responding: false,
            crash_location: None,
            environment_lines: Vec::new(),
            diagnostic_steps: Vec::new(),
            thread_stack_lines: Vec::new(),
            can_force_kill: false,
        };
        let enriched = timeline.enrich_crash_report(base_report);
        let _ = proxy.send_event(AppEvent::GameCrashed(enriched));
    }
    Ok(())
}

#[allow(clippy::too_many_arguments)]
fn run_direct_jvm_inner(
    prefs: &mut LauncherPrefs,
    username: String,
    uuid: String,
    access_token: String,
    user_type: String,
    screen_w: u32,
    screen_h: u32,
    proxy: &EventLoopProxy<AppEvent>,
    active_game_pid: &Arc<AtomicU32>,
    manual_diag_flag: &Arc<AtomicBool>,
    timeline: &Arc<DiagnosticTimeline>,
) -> Result<(), String> {
    timeline.emit_progress(
        proxy,
        1,
        4,
        "Vérification du runtime Java 8",
        "Contrôle de la version Java 64-bit...",
        true,
    );

    let java_exists = Path::new(&prefs.java_path).is_file();
    let cur_probe = crate::runtimes::probe_java8_executable(Path::new(&prefs.java_path));
    let outdated_tls_java = java_exists
        && ((cur_probe.is_java8 && cur_probe.update_version > 0 && cur_probe.update_version < 161)
            || !cur_probe.is_64bit);

    if !java_exists || outdated_tls_java {
        timeline.record(
            "info",
            "JAVA",
            if !java_exists {
                "Java 8 absent — installation automatique d'Eclipse Temurin JRE 8 x64"
            } else {
                "Java 8 ancien détecté — mise à niveau automatique vers Eclipse Temurin JRE 8 x64"
            },
        );
        timeline.emit_progress(
            proxy,
            1,
            6,
            "Installation d'Eclipse Temurin Java 8 (64-bit)",
            "Téléchargement et extraction du runtime Java 8 sécurisé...",
            true,
        );
        let _ = proxy.send_event(AppEvent::LogLine(
            if !java_exists {
                "[MashClient] Java 8 not found on this PC — automatically installing Eclipse Temurin Java 8 x64...".to_owned()
            } else {
                format!(
                    "[MashClient] Legacy {} detected (missing modern TLS 1.2/1.3 & Mojang Root CAs) — upgrading automatically to Eclipse Temurin Java 8 x64...",
                    cur_probe.label
                )
            },
        ));
        match crate::runtimes::install_temurin_jre8(proxy) {
            Ok((installed_javaw, label)) => {
                prefs.java_path = installed_javaw.clone();
                let _ = crate::config::save_launcher_prefs(prefs);
                timeline.record("ok", "JAVA", format!("Runtime configuré : {label}"));
                let _ = proxy.send_event(AppEvent::TemurinInstalled(Ok((installed_javaw, label))));
            }
            Err(e) => {
                if java_exists {
                    timeline.record("warn", "JAVA", format!("Mise à niveau Temurin ignorée ({e})"));
                    let _ = proxy.send_event(AppEvent::LogLine(format!(
                        "[MashClient] Temurin JRE 8 download unavailable ({e}); continuing with existing Java + embedded ModernTlsTrustHelper."
                    )));
                } else {
                    return Err(e);
                }
            }
        }
    } else {
        timeline.record("ok", "JAVA", format!("Runtime Java 8 prêt : {}", cur_probe.label));
    }

    timeline.check_cancelled()?;
    let is_vulkan = prefs.instance_flavor == InstanceFlavor::VulkanBeta;
    let active_game_dir = if is_vulkan {
        ensure_vulkan_instance_initialized(prefs)?
    } else {
        prefs.game_dir.clone()
    };

    timeline.emit_progress(
        proxy,
        1,
        9,
        "Synchronisation du mod MashClient",
        "Vérification de purefps-*.jar dans mods/...",
        true,
    );

    let effective_java: PathBuf = if is_vulkan {
        timeline.record("info", "VULKAN", "Préparation du JRE isolé pour Mesa3D Zink...");
        prepare_isolated_vulkan_jre(Path::new(&prefs.java_path), prefs, proxy)?
    } else {
        PathBuf::from(&prefs.java_path)
    };

    // OpenGL comme Vulkan : sur un PC à deux cartes graphiques, Windows choisit souvent la puce intégrée pour Java.
    if crate::platform::prefer_high_performance_gpu(&effective_java) {
        timeline.record("ok", "GPU", "Carte graphique haute performance demandée à Windows pour le jeu");
    }
    timeline.check_cancelled()?;

    auto_fetch_mod_jar_if_needed(prefs, &active_game_dir, proxy);

    let jar_msg = sync_pureclient_jar(&active_game_dir)?;
    timeline.record("ok", "MOD", jar_msg.clone());
    let _ = proxy.send_event(AppEvent::LogLine(format!("[MashClient] {jar_msg}")));

    prepare_seamless_launch_files(&active_game_dir);
    crate::config::prepare_options_txt_once(&active_game_dir);
    for note in crate::config::heavy_options_report(&active_game_dir, prefs.language == "fr") {
        timeline.record("warn", "FPS", note.clone());
        let _ = proxy.send_event(AppEvent::LogLine(format!("[FPS] {note}")));
    }

    // Nettoie un éventuel ancien dump watchdog avant le démarrage
    let stale_hang_dump = Path::new(&active_game_dir)
        .join("config")
        .join(".purefps_hang_dump.txt");
    if stale_hang_dump.exists() {
        let _ = std::fs::remove_file(&stale_hang_dump);
    }

    let client_settings = PureClientSettings::load_from_game_dir(&active_game_dir);
    let use_quick_bridge_file = client_settings.enabled && client_settings.custom_main_menu;
    if use_quick_bridge_file {
        write_or_clear_quick_server_file(&active_game_dir, prefs.selected_server.as_ref());
    } else {
        write_or_clear_quick_server_file(&active_game_dir, None);
    }

    ensure_standalone_189_files(&prefs.libraries_dir, &prefs.assets_dir, proxy, timeline)?;
    timeline.check_cancelled()?;

    timeline.emit_progress(
        proxy,
        4,
        70,
        "Extraction des bibliothèques natives 64-bit",
        "Extraction de lwjgl64.dll, OpenAL64.dll et jinput...",
        true,
    );

    let natives_dir = extract_natives_if_needed_for_flavor(&prefs.libraries_dir, is_vulkan)?;
    let vulkan_dll_in_natives = if is_vulkan {
        timeline.emit_progress(
            proxy,
            4,
            73,
            "Déploiement Vulkan Bêta (Mesa3D Zink)",
            "Installation de opengl32.dll Zink auprès de lwjgl64.dll...",
            true,
        );
        let dll_path = crate::runtimes::deploy_vulkan_zink_dlls_to_dir(&natives_dir, prefs, proxy)?;
        timeline.record(
            "ok",
            "VULKAN",
            format!("Mesa3D Zink déployé : {}", dll_path.display()),
        );
        let _ = proxy.send_event(AppEvent::LogLine(format!(
            "[Vulkan Beta] Mesa3D Zink (opengl32.dll) deployed next to lwjgl64.dll: {}",
            dll_path.display()
        )));
        Some(dll_path)
    } else {
        None
    };
    timeline.record(
        "ok",
        "NATIVES",
        format!("DLL natives 64-bit prêtes : {}", natives_dir.display()),
    );
    let _ = proxy.send_event(AppEvent::LogLine(format!(
        "[MashClient] 64-bit natives ready: {}",
        natives_dir.display()
    )));

    timeline.emit_progress(
        proxy,
        5,
        76,
        "Construction du classpath Forge 1.8.9",
        "Validation des 49 archives du classpath JVM...",
        true,
    );

    let classpath = build_classpath(&prefs.libraries_dir)?;
    let clean_uuid = crate::auth::normalize_mc_uuid(&uuid);
    let username = username.trim().to_owned();
    validate_jvm_launch_inputs(
        &username,
        &clean_uuid,
        &access_token,
        &user_type,
        &active_game_dir,
        &prefs.assets_dir,
        &prefs.libraries_dir,
        &effective_java,
        &natives_dir,
    )?;

    let game_dir_path = Path::new(&active_game_dir);
    let alsoft_ini = ensure_low_latency_alsoft_ini(game_dir_path);
    let display_mode = normalize_display_mode(&prefs.display_mode);
    let (win_w, win_h) = if display_mode == "windowed" {
        (
            screen_w.clamp(854, 16384).min(1280),
            screen_h.clamp(480, 16384).min(720),
        )
    } else {
        compute_launch_window_dimensions(game_dir_path, screen_w, screen_h)
    };
    let flavor_tag = if is_vulkan { "Vulkan Beta" } else { "OpenGL" };
    let hw = timeline.hardware();
    let (initial_heap_mb, ram_mb) = plan_heap_mb(prefs.ram_mb, hw.total_ram_mb, hw.avail_ram_mb);
    if ram_mb < prefs.ram_mb {
        timeline.record(
            "warn",
            "JVM",
            format!("Mémoire ramenée de {} à {ram_mb} Mo : le PC a {} Mo au total", prefs.ram_mb, hw.total_ram_mb),
        );
    }
    timeline.record(
        "info",
        "JVM",
        format!(
            "Lancement javaw.exe [{flavor_tag}] ({ram_mb} Mo, {win_w}x{win_h}, joueur: {username})"
        ),
    );
    let _ = proxy.send_event(AppEvent::LogLine(format!(
        "[MashClient] Starting Minecraft 1.8.9 [{flavor_tag}] ({ram_mb} MB, {win_w}x{win_h}, {username})..."
    )));

    let zink_shader_cache = is_vulkan.then(|| app_storage_dir().join("cache").join("zink-shaders"));

    let supports_ephemeral_token =
        access_token != "0" && mods_dir_has_ephemeral_session_bridge(Path::new(&active_game_dir));

    let mut _ephemeral_token_guard = EphemeralTokenGuard(None);
    let mut session_token_file: Option<PathBuf> = None;
    let cli_access_token = if supports_ephemeral_token {
        let storage_dir = app_storage_dir();
        std::fs::create_dir_all(&storage_dir)
            .map_err(|e| format!("Création dossier session sécurisée impossible : {e}"))?;
        let (guard, token_path) = create_ephemeral_token_file(&storage_dir, access_token, true)?;
        _ephemeral_token_guard = guard;
        session_token_file = Some(token_path);
        "__MASHCLIENT_EPHEMERAL__".to_owned()
    } else if access_token == "0" {
        zeroize_string(access_token);
        "0".to_owned()
    } else {
        zeroize_string(access_token);
        return Err(
            "Le mod PureFPS installé ne prend pas en charge le pont de session éphémère sécurisé. Mettez à jour le mod avant de lancer avec un compte Microsoft."
                .to_owned(),
        );
    };

    let server_override = if !use_quick_bridge_file {
        prefs.selected_server.as_ref().and_then(|srv| {
            let clean_addr = crate::config::sanitize_server_address(&srv.address)?;
            let (host, port) = split_server_host_port(&clean_addr);
            (!host.is_empty()).then_some((host, port))
        })
    } else {
        None
    };

    let mut cmd = build_minecraft_command(&MinecraftCommandConfig {
        java_exe: &effective_java,
        game_dir: game_dir_path,
        assets_dir: &prefs.assets_dir,
        natives_dir: &natives_dir,
        classpath: &classpath,
        username: &username,
        clean_uuid: &clean_uuid,
        access_token: &cli_access_token,
        user_type: &user_type,
        ram_mb,
        win_w,
        win_h,
        is_vulkan,
        vulkan_dll_in_natives: vulkan_dll_in_natives.as_deref(),
        zink_shader_cache_dir: zink_shader_cache.as_deref(),
        alsoft_ini: alsoft_ini.as_deref(),
        seamless_launch: display_mode == "borderless",
        display_mode: &display_mode,
        is_qa_mode: false,
        extra_jvm_args: &[],
        session_token_file: session_token_file.as_deref(),
        server_override: server_override.as_ref().map(|(h, p)| (h.as_str(), *p)),
        enable_jvm_perf_data: false,
        initial_heap_mb,
    });

    cmd.stdout(Stdio::piped()).stderr(Stdio::piped());

    timeline.emit_progress(
        proxy,
        5,
        80,
        "Démarrage de la JVM Minecraft 1.8.9",
        "Lancement du processus javaw.exe...",
        true,
    );

    struct ChildProcessGuard<'a> {
        child: Option<Child>,
        active_game_pid: &'a Arc<AtomicU32>,
    }
    impl<'a> ChildProcessGuard<'a> {
        fn new(child: Child, active_game_pid: &'a Arc<AtomicU32>) -> Self {
            active_game_pid.store(child.id(), Ordering::Release);
            Self {
                child: Some(child),
                active_game_pid,
            }
        }
        fn child_mut(&mut self) -> Option<&mut Child> {
            self.child.as_mut()
        }
        fn wait_and_disarm(&mut self) -> Result<std::process::ExitStatus, String> {
            let res = match self.child.take() {
                Some(mut c) => c.wait().map_err(|e| e.to_string()),
                None => Err("Processus Minecraft introuvable.".to_owned()),
            };
            self.active_game_pid.store(0, Ordering::Release);
            res
        }
    }
    impl Drop for ChildProcessGuard<'_> {
        fn drop(&mut self) {
            if let Some(mut c) = self.child.take() {
                let _ = c.kill();
                let _ = c.wait();
            }
            self.active_game_pid.store(0, Ordering::Release);
        }
    }

    timeline.check_cancelled()?;
    let launch_time = SystemTime::now();
    let spawned_child = cmd
        .spawn()
        .map_err(|e| format!("Impossible de lancer javaw.exe : {e}"))?;
    let child_pid = spawned_child.id();
    let mut child_guard = ChildProcessGuard::new(spawned_child, active_game_pid);
    timeline.record("ok", "JVM", format!("Processus javaw.exe démarré (PID {child_pid})"));
    timeline.emit_progress(
        proxy,
        6,
        82,
        "Chargement de Forge 1.8.9 & Mods",
        format!("JVM active (PID {child_pid}) — initialisation de FML..."),
        true,
    );

    let _ = proxy.send_event(AppEvent::GameRunning(true));

    struct StopFlagsGuard(Arc<AtomicBool>, Arc<AtomicBool>);
    impl Drop for StopFlagsGuard {
        fn drop(&mut self) {
            self.0.store(true, Ordering::Release);
            self.1.store(true, Ordering::Release);
        }
    }

    let stop_watcher = Arc::new(AtomicBool::new(false));
    let stop_hang_watchdog = Arc::new(AtomicBool::new(false));
    let _stop_flags_guard = StopFlagsGuard(
        Arc::clone(&stop_watcher),
        Arc::clone(&stop_hang_watchdog),
    );
    let menu_ready_flag = Arc::new(AtomicBool::new(false));

    let watcher_handle = spawn_display_ready_watcher(
        vec![PathBuf::from(&active_game_dir)],
        child_pid,
        proxy.clone(),
        Arc::clone(&stop_watcher),
        Arc::clone(&menu_ready_flag),
    );

    let watchdog_handle = spawn_game_hang_watchdog(HangWatchdogContext {
        child_pid,
        game_dir: PathBuf::from(&active_game_dir),
        launch_time,
        timeline: Arc::clone(timeline),
        proxy: proxy.clone(),
        stop_flag: Arc::clone(&stop_hang_watchdog),
        menu_ready_flag: Arc::clone(&menu_ready_flag),
        manual_diag_flag: Arc::clone(manual_diag_flag),
    });

    fn push_console_tail(tail: &Mutex<VecDeque<String>>, line: &str) {
        if let Ok(mut guard) = tail.lock() {
            if guard.len() >= 180 {
                guard.pop_front();
            }
            guard.push_back(line.to_owned());
        }
    }

    let console_tail: Arc<Mutex<VecDeque<String>>> =
        Arc::new(Mutex::new(VecDeque::with_capacity(180)));

    let out_done = Arc::new(AtomicBool::new(false));
    let out_handle = child_guard
        .child_mut()
        .and_then(|c| c.stdout.take())
        .map(|stdout| {
            let p_out = proxy.clone();
            let stop_on_ready = Arc::clone(&stop_watcher);
            let ready_flag = Arc::clone(&menu_ready_flag);
            let tail_out = Arc::clone(&console_tail);
            let tl_out = Arc::clone(timeline);
            let done_flag = Arc::clone(&out_done);
            std::thread::spawn(move || {
                let mut reader = BufReader::new(stdout);
                while let Ok(Some(line)) = read_bounded_line_lossy(&mut reader, MAX_CONSOLE_LINE_BYTES)
                {
                    if let Some((pct, _stage, label)) = tl_out.observe_game_log_line(&line) {
                        let st_idx = if pct >= 99 { 7 } else { 6 };
                        tl_out.emit_progress(
                            &p_out,
                            st_idx,
                            pct,
                            if pct >= 99 {
                                "Ouverture de MashClient"
                            } else {
                                "Chargement de Forge 1.8.9 & Mods"
                            },
                            label,
                            true,
                        );
                    }
                    if line.contains("[PureClient-Ready] MENU_ACTIVE") {
                        ready_flag.store(true, Ordering::Release);
                        stop_on_ready.store(true, Ordering::Release);
                        let _ = p_out.send_event(AppEvent::MinecraftMenuReady);
                    }
                    push_console_tail(&tail_out, &line);
                    let _ = p_out.send_event(AppEvent::LogLine(line));
                }
                done_flag.store(true, Ordering::Release);
            })
        });

    let err_done = Arc::new(AtomicBool::new(false));
    let err_handle = child_guard
        .child_mut()
        .and_then(|c| c.stderr.take())
        .map(|stderr| {
            let p_err = proxy.clone();
            let tail_err = Arc::clone(&console_tail);
            let tl_err = Arc::clone(timeline);
            let done_flag = Arc::clone(&err_done);
            std::thread::spawn(move || {
                let mut reader = BufReader::new(stderr);
                while let Ok(Some(line)) = read_bounded_line_lossy(&mut reader, MAX_CONSOLE_LINE_BYTES)
                {
                    let tagged = format!("[STDERR] {line}");
                    let _ = tl_err.observe_game_log_line(&tagged);
                    push_console_tail(&tail_err, &tagged);
                    let _ = p_err.send_event(AppEvent::LogLine(tagged));
                }
                done_flag.store(true, Ordering::Release);
            })
        });

    let wait_res = child_guard.wait_and_disarm();
    stop_watcher.store(true, Ordering::Release);
    stop_hang_watchdog.store(true, Ordering::Release);
    let _ = watcher_handle.join();
    let _ = watchdog_handle.join();
    if let Some(h) = out_handle {
        join_with_timeout(h, &out_done, Duration::from_secs(2));
    }
    if let Some(h) = err_handle {
        join_with_timeout(h, &err_done, Duration::from_secs(2));
    }
    let status = wait_res?;

    let exit_code = status.code().or(if status.success() { Some(0) } else { Some(-1) });
    if !status.success() {
        std::thread::sleep(Duration::from_millis(120));
    }

    let tail_lines: Vec<String> = console_tail
        .lock()
        .map(|g| g.iter().cloned().collect())
        .unwrap_or_default();

    let _ = proxy.send_event(AppEvent::LogLine(format!(
        "[MashClient] Processus Minecraft terminé ({status})."
    )));

    if let Some(crash_info) = detect_recent_crash_in_dirs(
        &[PathBuf::from(&active_game_dir)],
        launch_time,
        &tail_lines,
        if status.success() { None } else { exit_code },
    ) {
        let enriched = timeline.enrich_crash_report(crash_info);
        let _ = proxy.send_event(AppEvent::GameCrashed(enriched));
    } else {
        let _ = proxy.send_event(AppEvent::GameRunning(false));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::net::is_trusted_mc_download_url;

    #[test]
    fn test_offline_uuid_rfc4122_v3() {
        let uuid = offline_uuid_hex("PurePlayer");
        assert_eq!(uuid.len(), 32);
        assert_eq!(&uuid[12..13], "3");
    }

    #[test]
    fn test_plan_heap_follows_real_memory() {
        assert_eq!(plan_heap_mb(4096, 0, 0), (4096, 4096));
        assert_eq!(plan_heap_mb(8192, 32_768, 20_000), (4096, 8192));
        assert_eq!(plan_heap_mb(6144, 8192, 3000), (1500, 6144));
        assert_eq!(plan_heap_mb(65_536, 16_384, 10_000), (4096, 14_336));
        assert_eq!(plan_heap_mb(4096, 2048, 500), (1024, 1024));
    }

    #[test]
    fn test_dwm_safe_borderless_size_prevents_equal_rect_flip() {
        assert_eq!(
            resolve_dwm_safe_borderless_size(1920, 1080, 0, 0, 1920, 1080),
            (1920, 1081)
        );
        assert_eq!(
            resolve_dwm_safe_borderless_size(1920, 1080, 0, 0, 3840, 1080),
            (1920, 1081)
        );
        assert_eq!(
            resolve_dwm_safe_borderless_size(1920, 1080, 0, 0, 1920, 2160),
            (1920, 1081)
        );
        assert_eq!(
            resolve_dwm_safe_borderless_size(1920, 1080, 0, -1080, 1920, 3240),
            (1921, 1080)
        );
    }

    #[test]
    fn test_compute_launch_window_dimensions_native_vs_dwm_safe() {
        let tmp = std::env::temp_dir().join("mashclient_borderless_dims_test");
        let _ = std::fs::remove_dir_all(&tmp);
        let cfg_dir = tmp.join("config");
        std::fs::create_dir_all(&cfg_dir).unwrap();

        // Par défaut (borderlessFullscreen=true, borderlessDwmSafe=false) -> résolution native exacte (MPO/Independent Flip)
        std::fs::write(
            cfg_dir.join("purefps.properties"),
            "borderlessFullscreen=true\nborderlessDwmSafe=false\n",
        )
        .unwrap();
        assert_eq!(
            compute_launch_window_dimensions(&tmp, 1920, 1080),
            (1920, 1080)
        );

        // Opt-in DWM-safe (+1 px)
        std::fs::write(
            cfg_dir.join("purefps.properties"),
            "borderlessFullscreen=true\nborderlessDwmSafe=true\n",
        )
        .unwrap();
        let (w, h) = compute_launch_window_dimensions(&tmp, 1920, 1080);
        assert!(w == 1921 || h == 1081);

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_low_latency_alsoft_ini_profile() {
        let ini = build_low_latency_alsoft_ini();
        assert!(ini.contains("[general]"));
        assert!(ini.contains("drivers = mmdevapi,dsound"));
        assert!(ini.contains("channels = stereo"));
        assert!(ini.contains("sample-type = int16"));
        assert!(ini.contains("periods = 4"));
        assert!(ini.contains("period_size = 512"));
        assert!(ini.contains("sources = 256"));
        assert!(ini.contains("slots = 4"));
        assert!(ini.contains("cf_level = 0"));
        assert!(!ini.contains("periods = 3"));
        assert!(!ini.contains("period_size = 320"));
    }


    #[test]
    fn test_detect_recent_crash_from_fml_log_and_crash_report() {
        let tmp = std::env::temp_dir().join("mashclient_crash_detect_test");
        let _ = std::fs::remove_dir_all(&tmp);
        let logs_dir = tmp.join("logs");
        let crash_dir = tmp.join("crash-reports");
        std::fs::create_dir_all(&logs_dir).unwrap();
        std::fs::create_dir_all(&crash_dir).unwrap();

        let since = SystemTime::now();
        std::fs::write(
            logs_dir.join("fml-client-latest.log"),
            "[Client thread/INFO]: Loading...\norg.spongepowered.asm.mixin.injection.throwables.InvalidInjectionException: Critical injection failure\n\tat dev.purefps.Test\n",
        )
        .unwrap();

        let detected_log =
            detect_recent_crash_in_dirs(std::slice::from_ref(&tmp), since, &[], None).expect("doit détecter fml log");
        assert!(detected_log.summary.contains("InvalidInjectionException"));

        std::fs::write(
            crash_dir.join("crash-2026-11-15_client.txt"),
            "---- Minecraft Crash Report ----\nTime: 11/15/26\nDescription: Initializing game\n\njava.lang.RuntimeException: Boom\n",
        )
        .unwrap();

        let detected_rep =
            detect_recent_crash_in_dirs(std::slice::from_ref(&tmp), since, &[], Some(-1)).expect("doit détecter crash-report");
        assert_eq!(detected_rep.summary, "Initializing game");
        assert_eq!(detected_rep.exit_code, Some(-1));

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_log4j_vulnerable_jndi_detection() {
        let tmp = std::env::temp_dir().join("mashclient_log4j_jndi_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();

        let make_jar = |name: &str, entry_name: Option<&str>, payload: &[u8]| -> PathBuf {
            let p = tmp.join(name);
            let f = File::create(&p).unwrap();
            let mut z = zip::ZipWriter::new(f);
            let opts = zip::write::SimpleFileOptions::default();
            z.start_file("META-INF/MANIFEST.MF", opts).unwrap();
            z.write_all(b"Manifest-Version: 1.0\n").unwrap();
            if let Some(en) = entry_name {
                z.start_file(en, opts).unwrap();
                z.write_all(payload).unwrap();
            }
            z.finish().unwrap();
            p
        };

        let vuln = make_jar(
            "vuln.jar",
            Some("org/apache/logging/log4j/core/lookup/JndiLookup.class"),
            b"\xCA\xFE\xBA\xBE javax/naming/InitialContext java:comp/env/",
        );
        let patched_stub = make_jar(
            "patched.jar",
            Some("org/apache/logging/log4j/core/lookup/JndiLookup.class"),
            b"\xCA\xFE\xBA\xBE org/apache/logging/log4j/core/lookup/JndiLookup java:comp/env/",
        );
        let stripped = make_jar("stripped.jar", None, b"");

        assert!(jar_has_vulnerable_jndi_lookup(&vuln));
        assert!(!jar_has_vulnerable_jndi_lookup(&patched_stub));
        assert!(!jar_has_vulnerable_jndi_lookup(&stripped));

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_required_libraries_sha1_allowlists_and_scala_xml() {
        for (rel, sha1s) in REQUIRED_LIBRARIES_189_FORGE
            .iter()
            .chain(NATIVE_JARS_64.iter())
        {
            assert!(!sha1s.is_empty(), "Missing pinned SHA-1 for {rel}");
            for h in *sha1s {
                assert!(
                    is_hex_of_len(h, 40),
                    "Invalid SHA-1 '{h}' for library {rel}"
                );
            }
        }

        let (_, xml_hashes) = REQUIRED_LIBRARIES_189_FORGE
            .iter()
            .find(|(rel, _)| rel.ends_with("scala-xml_2.11-1.0.2.jar"))
            .expect("scala-xml_2.11-1.0.2.jar must be listed");
        assert!(xml_hashes.contains(&"7a80ec00aec122fba7cd4e0d4cdd87ff7e4cb6d0"));
        assert!(xml_hashes.contains(&"62736b01689d56b6d09a0164b7ef9da2b0b9633d"));
        assert!(xml_hashes.contains(&"820fbca7e524b530fdadc594c39d49a21ea0337e"));
    }

    #[test]
    fn test_build_library_candidate_urls_scala_modules_fallback() {
        let urls = build_library_candidate_urls(
            "org/scala-lang/scala-xml_2.11/1.0.2/scala-xml_2.11-1.0.2.jar",
        );
        assert!(urls.contains(
            &"https://maven.minecraftforge.net/org/scala-lang/scala-xml_2.11/1.0.2/scala-xml_2.11-1.0.2.jar"
                .to_owned()
        ));
        assert!(urls.contains(
            &"https://repo1.maven.org/maven2/org/scala-lang/modules/scala-xml_2.11/1.0.2/scala-xml_2.11-1.0.2.jar"
                .to_owned()
        ));
        for u in &urls {
            assert!(is_trusted_mc_download_url(u), "Untrusted URL generated: {u}");
        }
    }

    #[test]
    fn test_extract_crash_summary_handles_multiline_hs_err_frame() {
        let report = "\
# A fatal error has been detected by the Java Runtime Environment:
#
#  EXCEPTION_ACCESS_VIOLATION (0xc0000005) at pc=0x00007ff9
#
# Problematic frame:
# C  [nvoglv64.dll+0x123456]
";
        let summary = extract_crash_summary_from_report(report);
        assert!(summary.contains("nvoglv64.dll+0x123456"), "got: {summary}");
    }

    #[test]
    fn test_unescape_java_property_value_single_pass() {
        // Double-backslash before ':' must yield literal "\:", not collapse into ":".
        assert_eq!(
            unescape_java_property_value("Speakers \\\\: (USB\\: 1\\=2 \\#3\\!)"),
            "Speakers \\: (USB: 1=2 #3!)"
        );
        // Unrecognized escapes preserve the backslash safely.
        assert_eq!(
            unescape_java_property_value("C:\\\\Audio\\Device"),
            "C:\\Audio\\Device"
        );
    }

    #[test]
    fn test_read_file_head_and_tail_bounded() {
        let tmp = std::env::temp_dir().join("mashclient_head_tail_test.txt");
        let payload = "0123456789abcdefghijklmnopqrstuvwxyz";
        std::fs::write(&tmp, payload).unwrap();
        assert_eq!(read_regular_file_head_lossy(&tmp, 10).unwrap(), "0123456789");
        assert_eq!(read_regular_file_tail_lossy(&tmp, 6).unwrap(), "uvwxyz");
        let _ = std::fs::remove_file(&tmp);
    }

    #[test]
    fn test_read_bounded_line_lossy_handles_non_utf8_and_oversized_lines() {
        let mut raw = Vec::new();
        raw.extend_from_slice(b"Caf\xE9 ready\r\n");
        raw.extend_from_slice(&[b'A'; 100]);
        raw.push(b'\n');
        raw.extend_from_slice(b"final-no-newline");

        let mut reader = BufReader::new(std::io::Cursor::new(raw));
        let l1 = read_bounded_line_lossy(&mut reader, 32).unwrap().unwrap();
        assert_eq!(l1, "Caf\u{FFFD} ready");
        let l2 = read_bounded_line_lossy(&mut reader, 16).unwrap().unwrap();
        assert_eq!(l2.len(), 16);
        assert_eq!(l2, "AAAAAAAAAAAAAAAA");
        let l3 = read_bounded_line_lossy(&mut reader, 32).unwrap().unwrap();
        assert_eq!(l3, "final-no-newline");
        assert!(read_bounded_line_lossy(&mut reader, 32).unwrap().is_none());
    }

    #[test]
    fn test_validate_jvm_launch_inputs_and_borderless_overflow() {
        let good_uuid = "550e8400e29b41d4a716446655440000";
        assert!(validate_jvm_launch_inputs(
            "Player_1",
            good_uuid,
            "0",
            "legacy",
            "/tmp/mc",
            "/tmp/mc/assets",
            "/tmp/mc/libraries",
            Path::new("/usr/bin/java"),
            Path::new("/tmp/natives"),
        )
        .is_ok());
        // Reject leading '-' flag injection, invalid userType, UNC paths, NUL/CRLF
        assert!(validate_jvm_launch_inputs(
            "--accessToken",
            good_uuid,
            "0",
            "legacy",
            "/tmp/mc",
            "/tmp/mc/assets",
            "/tmp/mc/libraries",
            Path::new("/usr/bin/java"),
            Path::new("/tmp/natives"),
        )
        .is_err());
        assert!(validate_jvm_launch_inputs(
            "Player",
            good_uuid,
            "tok\r\nX",
            "msa",
            "/tmp/mc",
            "/tmp/mc/assets",
            "/tmp/mc/libraries",
            Path::new("/usr/bin/java"),
            Path::new("/tmp/natives"),
        )
        .is_err());
        assert!(validate_jvm_launch_inputs(
            "Player",
            good_uuid,
            "0",
            "evil",
            "/tmp/mc",
            "/tmp/mc/assets",
            "/tmp/mc/libraries",
            Path::new("/usr/bin/java"),
            Path::new("/tmp/natives"),
        )
        .is_err());
        assert!(validate_jvm_launch_inputs(
            "Player",
            good_uuid,
            "0",
            "legacy",
            r"\\evil-server\share",
            "/tmp/mc/assets",
            "/tmp/mc/libraries",
            Path::new("/usr/bin/java"),
            Path::new("/tmp/natives"),
        )
        .is_err());

        // Overflow safety on u32::MAX
        assert_eq!(
            resolve_dwm_safe_borderless_size(u32::MAX, u32::MAX, 0, 0, 0, 0),
            (u32::MAX, u32::MAX)
        );
    }

    #[test]
    fn test_extract_native_jar_rejects_symlinks_and_zip_slip() {
        let tmp = std::env::temp_dir().join("mashclient_native_sec_test");
        let _ = std::fs::remove_dir_all(&tmp);
        std::fs::create_dir_all(&tmp).unwrap();
        let out_dir = tmp.join("natives");
        std::fs::create_dir_all(&out_dir).unwrap();

        let sym_jar = tmp.join("sym.jar");
        {
            let f = File::create(&sym_jar).unwrap();
            let mut z = zip::ZipWriter::new(f);
            let opts = zip::write::SimpleFileOptions::default();
            z.add_symlink("lwjgl64.dll", "/etc/passwd", opts).unwrap();
            z.finish().unwrap();
        }
        let mut total = 0u64;
        assert!(extract_native_jar_into_dir(&sym_jar, &out_dir, &mut total).is_err());
        assert!(!out_dir.join("lwjgl64.dll").exists());

        let slip_jar = tmp.join("slip.jar");
        {
            let f = File::create(&slip_jar).unwrap();
            let mut z = zip::ZipWriter::new(f);
            let opts = zip::write::SimpleFileOptions::default();
            z.start_file("../escape.dll", opts).unwrap();
            z.write_all(b"MZ").unwrap();
            z.finish().unwrap();
        }
        total = 0;
        assert!(extract_native_jar_into_dir(&slip_jar, &out_dir, &mut total).is_err());
        assert!(!tmp.join("escape.dll").exists());

        let _ = std::fs::remove_dir_all(&tmp);
    }

    #[test]
    fn test_parse_qa_launch_args_valid_and_errors() {
        assert!(parse_qa_launch_args(["--after-update"]).unwrap().is_none());

        let parsed = parse_qa_launch_args([
            "--qa-launch",
            "--game-dir",
            r"C:\qa\inst1",
            "--renderer",
            "Vulkan",
            "--ram-mb",
            "4096",
            "--width",
            "1280",
            "--height",
            "720",
            "--username",
            "QaBot",
            "--log-file",
            r"C:\qa\run.log",
            "--jvm-arg",
            "-Dpurefps.qa=true",
            "--jvm-arg=-Dfoo=bar",
        ])
        .unwrap()
        .expect("should parse QaLaunchOptions");

        assert_eq!(parsed.game_dir, PathBuf::from(r"C:\qa\inst1"));
        assert_eq!(parsed.renderer, "vulkan");
        assert_eq!(parsed.ram_mb, 4096);
        assert_eq!(parsed.width, 1280);
        assert_eq!(parsed.height, 720);
        assert_eq!(parsed.username, "QaBot");
        assert_eq!(parsed.log_file, Some(PathBuf::from(r"C:\qa\run.log")));
        assert_eq!(
            parsed.extra_jvm_args,
            vec!["-Dpurefps.qa=true".to_owned(), "-Dfoo=bar".to_owned()]
        );

        assert!(parse_qa_launch_args(["--qa-launch"]).is_err());
        assert!(parse_qa_launch_args([
            "--qa-launch",
            "--game-dir",
            r"C:\qa\inst",
            "--renderer",
            "dx12"
        ])
        .is_err());
        assert!(parse_qa_launch_args([
            "--qa-launch",
            "--game-dir",
            r"C:\qa\inst",
            "--ram-mb",
            "0"
        ])
        .is_err());
        assert!(parse_qa_launch_args([
            "--qa-launch",
            "--game-dir",
            r"C:\qa\inst",
            "--unknown-flag"
        ])
        .is_err());
    }

    #[test]
    fn test_build_minecraft_command_shared_vulkan_and_opengl_flags() {
        let game_dir = std::env::temp_dir().join("mashclient_cmd_builder_test");
        let natives_dir = std::env::temp_dir().join("mashclient_cmd_natives_test");
        let vk_dll = natives_dir.join("opengl32.dll");
        let zink_cache = game_dir.join("cache").join("zink-shaders");
        let extra = vec!["-Dpurefps.qaMode=true".to_owned()];

        let vk_cmd = build_minecraft_command(&MinecraftCommandConfig {
            java_exe: Path::new(r"C:\jre\bin\java.exe"),
            game_dir: &game_dir,
            assets_dir: r"C:\assets",
            natives_dir: &natives_dir,
            classpath: "a.jar;b.jar",
            username: "QaBot",
            clean_uuid: "00000000000030008000000000000000",
            access_token: "0",
            user_type: "legacy",
            ram_mb: 4096,
            win_w: 1280,
            win_h: 720,
            is_vulkan: true,
            vulkan_dll_in_natives: Some(&vk_dll),
            zink_shader_cache_dir: Some(&zink_cache),
            alsoft_ini: None,
            seamless_launch: false,
            display_mode: "windowed",
            is_qa_mode: true,
            extra_jvm_args: &extra,
            session_token_file: None,
            server_override: None,
            enable_jvm_perf_data: false,
            initial_heap_mb: 4096,
        });
        let vk_args: Vec<String> = vk_cmd
            .get_args()
            .map(|a| a.to_string_lossy().into_owned())
            .collect();
        assert!(vk_args.contains(&"-Dpurefps.seamlessLaunch=false".to_owned()));
        assert!(!vk_args.contains(&"-Dorg.lwjgl.opengl.Window.undecorated=true".to_owned()));
        assert!(vk_args.contains(&"-Dpurefps.rendererBackend=vulkan".to_owned()));
        assert!(vk_args.contains(&"-Dpurefps.qaMode=true".to_owned()));
        let qa_pos = vk_args.iter().position(|a| a == "-Dpurefps.qaMode=true").unwrap();
        let cp_pos = vk_args.iter().position(|a| a == "-cp").unwrap();
        assert!(qa_pos < cp_pos, "extra JVM args must precede -cp");
        assert!(vk_args.contains(&"net.minecraftforge.fml.common.launcher.FMLTweaker".to_owned()));
        assert!(vk_args.contains(&"-Xms4096M".to_owned()));
        assert!(vk_args.contains(&"-Xmx4096M".to_owned()));
        for flag in [
            "-XX:G1NewSizePercent=25",
            "-XX:G1MaxNewSizePercent=40",
            "-XX:MaxGCPauseMillis=10",
            "-XX:InitiatingHeapOccupancyPercent=35",
            "-XX:G1MixedGCLiveThresholdPercent=85",
            "-XX:G1ReservePercent=15",
            "-XX:+ParallelRefProcEnabled",
            "-XX:+DisableExplicitGC",
        ] {
            assert!(
                vk_args.contains(&flag.to_owned()),
                "vulkan command must contain {flag}"
            );
        }
        let has_zink_env = vk_cmd.get_envs().any(|(k, v)| {
            k == "GALLIUM_DRIVER" && v.is_some_and(|val| val == "zink")
        });
        assert!(has_zink_env, "vulkan command must set GALLIUM_DRIVER=zink");
        let has_cache_env = vk_cmd.get_envs().any(|(k, v)| {
            k == "MESA_SHADER_CACHE_DIR" && v.is_some_and(|val| val == zink_cache.as_os_str())
        });
        assert!(has_cache_env, "vulkan command must set MESA_SHADER_CACHE_DIR");
        for (env_k, env_v) in [
            ("mesa_no_error", "true"),
            ("mesa_glthread", "true"),
            ("vblank_mode", "0"),
            ("wgl_frame_latency", "2"),
        ] {
            let found = vk_cmd
                .get_envs()
                .any(|(k, v)| k == env_k && v.is_some_and(|val| val == env_v));
            assert!(found, "vulkan command must set {env_k}={env_v}");
        }
        for forbidden_k in [
            "WGL_SWAP_INTERVAL",
            "wgl_swap_interval",
            "MESA_NO_ERROR",
            "GALLIUM_THREAD",
            "mesa_glthread_driver",
        ] {
            let has_value = vk_cmd
                .get_envs()
                .any(|(k, v)| k == forbidden_k && v.is_some());
            assert!(
                !has_value,
                "vulkan command must not set {forbidden_k} to a value"
            );
        }
        for (env_k, env_v) in [
            ("DISABLE_VK_LAYER_reshade_1", "1"),
            ("DISABLE_VK_LAYER_feed_vk", "1"),
            ("VK_LOADER_LAYERS_DISABLE", "~implicit~"),
        ] {
            let found = vk_cmd
                .get_envs()
                .any(|(k, v)| k == env_k && v.is_some_and(|val| val == env_v));
            assert!(found, "qa command must set {env_k}={env_v}");
        }

        let gl_cmd = build_minecraft_command(&MinecraftCommandConfig {
            java_exe: Path::new(r"C:\jre\bin\javaw.exe"),
            game_dir: &game_dir,
            assets_dir: r"C:\assets",
            natives_dir: &natives_dir,
            classpath: "a.jar;b.jar",
            username: "QaBot",
            clean_uuid: "00000000000030008000000000000000",
            access_token: "0",
            user_type: "legacy",
            ram_mb: 3072,
            win_w: 1280,
            win_h: 720,
            is_vulkan: false,
            vulkan_dll_in_natives: None,
            zink_shader_cache_dir: None,
            alsoft_ini: None,
            seamless_launch: true,
            display_mode: "borderless",
            is_qa_mode: false,
            extra_jvm_args: &[],
            session_token_file: None,
            server_override: Some(("mc.hypixel.net", 25565)),
            enable_jvm_perf_data: false,
            initial_heap_mb: 4096,
        });
        let gl_args: Vec<String> = gl_cmd
            .get_args()
            .map(|a| a.to_string_lossy().into_owned())
            .collect();
        assert!(gl_args.contains(&"-Dpurefps.seamlessLaunch=true".to_owned()));
        assert!(gl_args.contains(&"-Dorg.lwjgl.opengl.Window.undecorated=true".to_owned()));
        assert!(!gl_args.contains(&"-Dpurefps.rendererBackend=vulkan".to_owned()));
        assert!(gl_args.contains(&"--server".to_owned()));
        assert!(gl_args.contains(&"mc.hypixel.net".to_owned()));
        let has_layers_disable = gl_cmd
            .get_envs()
            .any(|(k, _)| k == "VK_LOADER_LAYERS_DISABLE");
        assert!(!has_layers_disable, "non-vulkan command must not set VK_LOADER_LAYERS_DISABLE");

        // Vulkan normal (non-QA) must still disable implicit Vulkan layers
        let vk_normal_cmd = build_minecraft_command(&MinecraftCommandConfig {
            java_exe: Path::new(r"C:\jre\bin\javaw.exe"),
            game_dir: &game_dir,
            assets_dir: r"C:\assets",
            natives_dir: &natives_dir,
            classpath: "a.jar;b.jar",
            username: "Player",
            clean_uuid: "00000000000030008000000000000000",
            access_token: "0",
            user_type: "legacy",
            ram_mb: 3072,
            win_w: 1280,
            win_h: 720,
            is_vulkan: true,
            vulkan_dll_in_natives: Some(&vk_dll),
            zink_shader_cache_dir: Some(&zink_cache),
            alsoft_ini: None,
            seamless_launch: false,
            display_mode: "windowed",
            is_qa_mode: false,
            extra_jvm_args: &[],
            session_token_file: None,
            server_override: None,
            enable_jvm_perf_data: false,
            initial_heap_mb: 4096,
        });
        let vk_normal_args: Vec<String> = vk_normal_cmd
            .get_args()
            .map(|a| a.to_string_lossy().into_owned())
            .collect();
        assert!(vk_normal_args.contains(&"-Dpurefps.seamlessLaunch=false".to_owned()));
        assert!(!vk_normal_args.contains(&"-Dorg.lwjgl.opengl.Window.undecorated=true".to_owned()));
        for (env_k, env_v) in [
            ("DISABLE_VK_LAYER_reshade_1", "1"),
            ("DISABLE_VK_LAYER_feed_vk", "1"),
            ("VK_LOADER_LAYERS_DISABLE", "~implicit~"),
        ] {
            let found = vk_normal_cmd
                .get_envs()
                .any(|(k, v)| k == env_k && v.is_some_and(|val| val == env_v));
            assert!(found, "normal vulkan command must set {env_k}={env_v}");
        }

        // Fullscreen normal (non-QA) must omit undecorated and seamlessLaunch=true
        let fs_cmd = build_minecraft_command(&MinecraftCommandConfig {
            java_exe: Path::new(r"C:\jre\bin\javaw.exe"),
            game_dir: &game_dir,
            assets_dir: r"C:\assets",
            natives_dir: &natives_dir,
            classpath: "a.jar;b.jar",
            username: "Player",
            clean_uuid: "00000000000030008000000000000000",
            access_token: "0",
            user_type: "legacy",
            ram_mb: 3072,
            win_w: 1920,
            win_h: 1080,
            is_vulkan: false,
            vulkan_dll_in_natives: None,
            zink_shader_cache_dir: None,
            alsoft_ini: None,
            seamless_launch: true,
            display_mode: "fullscreen",
            is_qa_mode: false,
            extra_jvm_args: &[],
            session_token_file: None,
            server_override: None,
            enable_jvm_perf_data: false,
            initial_heap_mb: 4096,
        });
        let fs_args: Vec<String> = fs_cmd
            .get_args()
            .map(|a| a.to_string_lossy().into_owned())
            .collect();
        assert!(fs_args.contains(&"-Dpurefps.seamlessLaunch=false".to_owned()));
        assert!(!fs_args.contains(&"-Dorg.lwjgl.opengl.Window.undecorated=true".to_owned()));
        assert!(fs_args.contains(&"-XX:+PerfDisableSharedMem".to_owned()));

        let perf_cmd = build_minecraft_command(&MinecraftCommandConfig {
            java_exe: Path::new(r"C:\jre\bin\javaw.exe"),
            game_dir: &game_dir,
            assets_dir: r"C:\assets",
            natives_dir: &natives_dir,
            classpath: "a.jar;b.jar",
            username: "Player",
            clean_uuid: "00000000000030008000000000000000",
            access_token: "__MASHCLIENT_EPHEMERAL__",
            user_type: "msa",
            ram_mb: 3072,
            win_w: 1920,
            win_h: 1080,
            is_vulkan: true,
            vulkan_dll_in_natives: Some(&vk_dll),
            zink_shader_cache_dir: Some(&zink_cache),
            alsoft_ini: None,
            seamless_launch: false,
            display_mode: "borderless",
            is_qa_mode: false,
            extra_jvm_args: &[],
            session_token_file: None,
            server_override: None,
            enable_jvm_perf_data: true,
            initial_heap_mb: 4096,
        });
        let perf_args: Vec<String> = perf_cmd
            .get_args()
            .map(|a| a.to_string_lossy().into_owned())
            .collect();
        assert!(!perf_args.contains(&"-XX:+PerfDisableSharedMem".to_owned()));
        for (env_k, env_v) in [
            ("DISABLE_VK_LAYER_reshade_1", "1"),
            ("DISABLE_VK_LAYER_feed_vk", "1"),
            ("VK_LOADER_LAYERS_DISABLE", "~implicit~"),
        ] {
            let found = perf_cmd
                .get_envs()
                .any(|(k, v)| k == env_k && v.is_some_and(|val| val == env_v));
            assert!(found, "live-prof vulkan command must set {env_k}={env_v}");
        }

        let _ = std::fs::remove_dir_all(&game_dir);
    }
}


