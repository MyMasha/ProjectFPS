#![allow(non_snake_case)]

//! MashClient — Bibliothèque Rust testable du Launcher natif Minecraft 1.8.9.
//!
//! Expose l'ensemble des modules métier (`auth`, `config`, `diagnostics`, `events`,
//! `fs_utils`, `mods_manager`, `music`, `net`, `platform`, `runner`, `runtimes`, `updater`)
//! ainsi que les ré-exports racine (`AppEvent`, `IpcCommand`, `IpcCategory`, `LAUNCHER_VERSION`)
//! consommés par l'exécutable `main.rs` et par les tests d'intégration.

pub mod auth;
pub mod config;
pub mod diagnostics;
pub mod events;
pub mod fs_utils;
pub mod i18n;
pub mod mods_manager;
pub mod music;
pub mod net;
pub mod platform;
pub mod runner;
pub mod runtimes;
pub mod updater;

pub use events::{AppEvent, IpcCategory, IpcCommand, MAX_IPC_PAYLOAD_BYTES};
pub use updater::LAUNCHER_VERSION;
