# Architecture Globale — ProjectFPS / MashClient

Ce document cartographie l'ensemble du dépôt (Mod Forge 1.8.9 Java 8 + Launcher Bureau Rust/WebView2), le flux bidirectionnel de configuration et le cycle de vie exact d'une frame de rendu.

---

## 1. Topologie du Dépôt

```text
ProjectFPS/
├── src/main/java/dev/purefps/     # Mod Forge 1.8.9 (Java 8 strict, 179 classes dont 91 Mixins)
├── src/main/resources/            # mcmod.info, mixins.purefps.json, modern_roots.crt, icônes/logo
├── src/test/java/dev/purefps/     # Suite JUnit 4 (PureFPSCoreTest.java + vérification bytecode Mixins)
├── launcher/                      # Launcher desktop Rust (tao + wry WebView2 + ui.html embarqué)
│   ├── src/                       # 16 fichiers Rust (dont i18n.rs) + ui.html (UI + shader WebGL2 + MashSfx)
│   ├── assets/                    # mashclient.ico, mashclient.manifest
│   └── installer/mashclient.iss   # Script Inno Setup 6 (Setup Windows sans droits admin)
├── dist/                          # mashclient-vulkan-zink-win64.zip (Mesa3D 26.3.0, SHA-256 vérifié)
├── qa_benchmarks_locked/          # Suite benchmark verrouillée (T01–T10, CHECKSUMS.sha256)
├── scripts/release-local.ps1      # Script de build + packaging + publication GitHub Release
└── .github/workflows/             # ci.yml (mod + launcher + Inno Setup) et release.yml
```

> **Alignement de version** : la version courante (`1.0.17`) doit rester cohérente entre `gradle.properties` (`version=`), `PureFPSMod.VERSION`, `launcher/Cargo.toml` (`version = "..."`), et l'affichage Launcher (`ui.html`).

---

## 2. Carte des Packages Java (`src/main/java/dev/purefps/`)

| Package | Rôle | Classes clés |
| :--- | :--- | :--- |
| `dev.purefps` | Point d'entrée Forge `@Mod(clientSideOnly = true)` | `PureFPSMod` (`preInit`: Watchdog, TLS moderne, préchargement Zink, OpenAL low-latency, `PureFPSConfig.init`, `MashModules.init`, `MashAudioEngine.ensurePrewarmed`; `init`: `ClientEventBridge`, `ComfortModules`, `PureFPSCommand`, fenêtre/icône). |
| `dev.purefps.config` | Configuration statique O(1) et profils perf | `PureFPSConfig` (champs statiques directs + `uiTheme`, `sfxEnabled`, `hudCache`, `displayMode`, lecture/écriture atomique `purefps.properties`), `PureFPSProfile` (`FPS`, `BALANCED`, `QUALITY`, `CUSTOM`). |
| `dev.purefps.module` | Registre des 167 modules, settings, flags hot-path et HUD | `MashModules` (registre + JSON + sync bidirectionnelle), `MashModule`, `MashCategory`, `MashSetting` (`Boolean`, `Number`, `Mode`, `Keybind`, `Color`), `MashEnglishCatalog`, `MashFlags` (champs primitifs `volatile` O(1) pour Mixins), `MashHudRenderer` (65 widgets HUD + réticule + vignette + arc), `HudSnapEngine`. |
| `dev.purefps.client` | Événements Forge gameplay, modules de confort, inputs et caméra | `ClientEventBridge` (clavier/souris, Freelook Hold/Toggle, Snaplook, Toggle Sprint/Sneak, resync mouvement sortie GUI, AutoGG, debounce sauvegarde, reset session), `ComfortModules` (modules autonomes sur `EVENT_BUS` : `vis_block_overlay`, `wld_chunk_borders`, `pvp_hitbox`, `vis_bossbar`, `wld_waypoints_local` coordonnées de mort, `wld_disconnect_confirm` confirmation de déconnexion), `CpsTracker`, `ZoomController`. |
| `dev.purefps.client.audio` | Audio procédural & OpenAL basse latence | `MashAudioEngine` (8 clips PCM 44.1 kHz stéréo 16-bit + OpenAL 2D + fallback `Clip`), `LowLatencyAudioConfigurator` (`mashclient_alsoft.ini` WASAPI, switch périphérique, limiteur rafales, volumes modules). |
| `dev.purefps.client.ui` | Moteur UI GPU vectoriel, polices HD et thèmes | `UiThemePalette` (6 palettes officielles), `NanoUiRenderer` (SDF GLSL 1.20 + ring VBO persistant + viewport Bureau `1280×720` + icônes SDF), `SmoothFontRenderer` (atlas TrueType 270 glyphes + ring VBO), `HypixelChatTabsHelper`, `ResourcePackBrowserHelper`. |
| `dev.purefps.gui` | Écrans in-game MashClient | `GuiPureMainMenu` (menu principal sur shader Trou Noir + quick-connect), `GuiMashClientMenu` (Mod Menu `RSHIFT` grille 4 colonnes + tiroir Inspecteur + éditeur HUD magnétique). |
| `dev.purefps.command` | Commandes chat client | `PureFPSCommand` (`/mashclient`, alias `/mash`, `/pureclient`, `/purefps` : `help`, `fps`, `balanced`, `quality`, `profile`, `hud`, `hudcache`, `module`, `status`, `toggle`, `reset`, `copyshot`). |
| `dev.purefps.core` | Moteur de rendu GPU, culling, fenêtrage, télémétrie et utilitaires (63 classes) | **Terrain** : `ChunkRegionManager`, `TranslucentBatch` (batching GL 4.3 `glMultiDrawElementsIndirect` des vitres/glace/eau en 1 appel instancié avec repli auto), `RegionLayerArena`, `FreeRangeAllocator`, `TerrainShaderProgram`, `ChunkUploadTask`, `RegionCachePool`, `IslandCoreCuller`, `SmartChunkUpdateScheduler`, `FastVisGraphBFS`, `ClientLightQueue`, `MenuUnloadManager`.<br>**VBO/VAO & État GL** : `GlStateCache`, `PersistentRingBuffer`, `QuadIndexBuffer`, `ImmediateVboUploader`, `FboBlitHelper`, `FastCameraMatrices`, `GpuUploadBudget`, `GpuFramePacer`, `RenderContexts`, `RenderHelperCache`, `MixinBridges` (13 duck interfaces).<br>**Batchers & Caches** : `HudCache` (cache FBO du HUD rafraîchi à 125 Hz au-delà de ~250 FPS, viseur vanilla redessiné à chaque image), `EntityModelBatcher`, `EntityShadowBatcher`, `TileEntityBatcher`, `FastFontBatcher`, `FastFontCaches`, `FastNametagRenderer`, `TntTimerRenderer`, `FastScoreboardRenderer`, `FastItemModelCache`, `FastItemFrameRenderer`, `FastArmorCache`, `FastSkullCache`, `StaticSkullVbo`, `SkyColorCache`, `FastBiomeColors`, `ParticlePhysicsHelper`, `PrimitiveQuadSorter`, `OcclusionCuller`, `SmartAnimations`, `SkinDownloadPool`, `WorldLookupCaches`.<br>**Fenêtre / Boot / Infra** : `FrameCost` (répartition CPU/GPU `[Image]` & `[Monde]` dans F3, requête GL33 1 image/16, coût nul hors F3), `MashLog` (`warnOnce` dédoublonné anti-spam par frame sur logger `MashClient`), `VulkanBackendHelper`, `BorderlessWindowHelper`, `SeamlessLaunchTransition`, `BlackHoleEmergenceRenderer`, `QuickServerLaunchBridge`, `MenuCursorRenderer`, `AsyncScreenshotManager`, `FastResourcePackReload`, `RealPingEstimator`, `ModernTlsTrustHelper`, `EphemeralSessionBridge`, `ClientHangWatchdog`, `LiveFrameProfiler`, `PureFPSIo`, `PureFPSMath`, `FastArrayQueueList`. |
| `dev.purefps.mixin` | **91 Mixins** déclarés dans `src/main/resources/mixins.purefps.json` | Hooks ciblés sur Minecraft 1.8.9 & Forge (`MixinRenderGlobal`, `MixinEntityRenderer`, `MixinMinecraft`, `MixinRenderManager`, `MixinGlStateManager`, `MixinOpenGlHelper`, `MixinFontRenderer`, `MixinWorldVertexBufferUploader`, `MixinModelRenderer`, `MixinSoundManager`, `MixinGuiOverlayDebug`, `MixinGuiIngameForge`, `MixinWorldProvider`, etc.). |

---

## 3. Carte du Launcher Rust (`launcher/src/`) & Données Utilisateur

### 3.1 Modules Rust

| Fichier | Responsabilité |
| :--- | :--- |
| `main.rs` | Boucle événementielle `tao` (frameless `1240×780`, min `1024×680`, DPI Per-Monitor V2) + `wry` Edge WebView2, dispatch des commandes IPC (`IpcContext`), gestion Singularity Curtain, suspension en System Tray (`window.__mashSetSuspended(true)` -> 0 % GPU/CPU en jeu), modes CLI (`--qa-launch`, `--live-prof-launch`, `--after-update`). |
| `events.rs` | Protocole typé `IpcCommand::parse_and_validate` (validation stricte : payload max 2 Mio, anti-NUL, anti-traversal `.jar`, allowlist crash reports, `SetTheme`, `SetSetting`, etc.) et événements `AppEvent`. |
| `config.rs` | Persistance `%APPDATA%\.PureFPS\` : `LauncherPrefs` (`launcher.json`), `AccountStore` (`accounts.json`, chiffrement **Windows DPAPI** `dpapi:...` + zeroization mémoire), `custom_profiles.json`, `PureClientSettings` (`for_each_pure_setting!` pour `purefps.properties`, incluant `ui_theme` et `sfx_enabled`), sync bidirectionnelle `define_module_bidirectional_sync!` (`mashclient_modules.json`), `options.txt`, `splash.properties`. |
| `ui.html` | Application frontend autonome embarquée via `include_str!("ui.html")` : 5 vues (`play`, `modules`, `mods`, `engine`, `system`), 7 modales (`quick-servers`, `account`, `hud-studio`, `save-profile`, `module-settings`, `crash`, `confirm`), catalogue `MASH_CATALOG` (167 modules), 6 thèmes `[data-theme]`, shader WebGL2 Trou Noir, moteur Web Audio `MashSfx`. |
| `i18n.rs` | Traduction anglaise centralisée (`to_english`, `translate_json`) par table de modèles `PHRASES` à placeholders `{}` imbriqués : traduit automatiquement les messages FR du backend Rust juste avant l'envoi JSON vers WebView2 (repli sur le texte original si non mappé). |
| `platform/ui.rs` & `platform/mod.rs` | Services natifs Win32 : dialogues fichiers `comdlg32.dll` sur workers COM STA, System Tray (`Shell_NotifyIconW`, thread dédié `mashclient-tray`, reprise `TaskbarCreated`), mutex instance unique `Local\MashClient_SingleInstance_Mutex`. |
| `runner.rs` & `runtimes.rs` | Résolution/téléchargement Java 8 (Temurin), lancement JVM Forge 1.8.9, déploiement mod + bundle Vulkan/Zink (SHA-256 fail-closed, `javaw.exe.local`, patch PE64/IAT), génération `mashclient_alsoft.ini` + `ALSOFT_*`, gestion `EphemeralSessionBridge`. |
| `auth.rs` & `net.rs` | OAuth2 Microsoft Device Code (Client ID injecté à la compilation via `launcher/build.rs` depuis `MASHCLIENT_MS_CLIENT_ID` ou `.ms_client_id`), Xbox Live -> XSTS -> Minecraft Token, avatars locaux SVG (aucune requête image externe). |
| `mods_manager.rs`, `diagnostics.rs`, `updater.rs`, `fs_utils.rs` | Gestion mods `.jar` tiers, analyseur de crashs + détection mod suspect, auto-updater GitHub Releases (vérif `SHA256SUMS.txt`), écritures atomiques. |

### 3.2 Arborescence Runtime `%APPDATA%\.PureFPS\`

```text
%APPDATA%\.PureFPS\
├── launcher.json                  # Préférences Launcher (langue, RAM, instance, etc.)
├── accounts.json                  # Comptes Microsoft (tokens chiffrés DPAPI Windows)
├── custom_profiles.json           # Profils utilisateur (max 128)
├── webview2-cache\                # Profil Edge WebView2 isolé
├── config\
│   ├── purefps.properties         # Configuration moteur/globale (uiTheme, sfxEnabled, profil, culling...)
│   ├── mashclient_modules.json    # État & settings des 167 modules + positions HUD
│   ├── mashclient_alsoft.ini      # Profil OpenAL Soft WASAPI basse latence
│   └── splash.properties          # enabled=false, background=0x000000 (supprime wglShareLists Forge)
├── options.txt                    # Options Minecraft 1.8.9 (useVbo:true, enableVsync:false...)
├── .purefps_handoff               # Marqueur transition sans couture (TTL 120 s)
├── .purefps_display_ready         # Signal LWJGL Display créé (remplace/complète stdout)
├── .purefps_menu_ready            # Signal 1re frame GuiPureMainMenu prête -> retire rideau Launcher
├── .purefps_quick_server          # Auto-connexion serveur rapide consommée par QuickServerLaunchBridge
└── instances\vulkan-beta\         # Instance isolée pour le backend Mesa3D Vulkan/Zink
```

---

## 4. Flux Bidirectionnel de Configuration & Ordre Strict de Sauvegarde

### 4.1 Chaîne de Données

```text
  [Launcher ui.html] <--(JSON IPC: IpcCommand / WebviewPushPayload)--> [Rust launcher/src/config.rs]
                                                                              │
                                                           (1) purefps.properties  (2) mashclient_modules.json
                                                                              ▼
  [Java PureFPSConfig]  <--(syncFromPureConfig / pushModuleToPureConfig)-->  [Java MashModules (167)]
         │                                                                            │
         └──────────────────────────> [MashFlags (volatile O(1))] <───────────────────┘
                                                  │
                                      [Mixins / Renderers / Events]
```

### 4.2 RÈGLE CRITIQUE : Ordre Strict de Sauvegarde (`mtime`)

`MashModules.loadNow()` détermine au démarrage si le Launcher a modifié `purefps.properties` plus récemment que la dernière session de jeu via :

```java
long pureLoadedMtime = PureFPSConfig.getLoadedFileLastModified();
boolean launcherSyncedNewer = pureLoadedMtime > 0L
        && pureLoadedMtime > modulesFile.lastModified() + 500L;
```

De son côté, le Launcher Rust compare les horodatages (`props_strictly_newer`) pour décider quelle source fait foi.

**INVARIANT ABSOLU (Java ET Rust) :**
1. **Toujours écrire `config/purefps.properties` AVANT `config/mashclient_modules.json`** (jamais l'inverse, jamais sur deux threads concurrents !).
2. En Java, `MashModules.saveAsyncIfDirty()` et `MashModules.saveNow()` sérialisent sur un **unique `IO_EXECUTOR` mono-thread** :
   - consomment `PureFPSConfig.consumeDirty()` ;
   - appellent `PureFPSConfig.save()` en premier si dirty ;
   - écrivent `mashclient_modules.json` en second (`PureFPSIo.writeAtomicUtf8`).
3. Dans `MixinMinecraft.shutdownMinecraftApplet()`, `PureFPSCommand`, `MixinGuiVideoSettings` et `MixinMinecraft.toggleFullscreen()`, respecter strictement cet ordre (`PureFPSConfig.save()` AVANT `MashModules.saveNow()`).
4. Ne **pas** marquer `PureFPSConfig` dirty lorsqu'un module purement `MashFlags` (non mappé dans `purefps.properties`) change, et appeler `PureFPSConfig.refreshProfileAfterManualEdit()` lorsqu'un module lié aux profils (`eng_*`, `vis_vignette_ctrl`) change manuellement.

---

## 5. Cycle de Vie : Handoff de Démarrage & Boucle d'une Frame

### 5.1 Handoff Sans Couture (*Singularity Curtain*)

1. **Launcher (`LaunchGame`)** : passe la fenêtre en borderless `always_on_top`, lance l'animation `plunge` WebGL2 (`#horizon-blackout` à 72 %) et spawn la JVM Forge 1.8.9 avec `.purefps_handoff`.
2. **Mod `preInit` & `SeamlessLaunchTransition.onStartGameHead`** : force `splash.properties` à `enabled=false` (évite `SharedDrawable` / `wglShareLists` qui casse NVIDIA Threaded Optimization) et applique le mode borderless.
3. **`onDisplayCreated`** : fond Win32 noir, placement fenêtre `SWP_NOACTIVATE` sous le rideau, 2 clears `#000000`, émission `[PureClient-Ready] DISPLAY_CREATED` + `.purefps_display_ready`.
4. **`GuiPureMainMenu.drawScreen`** : préchauffe 2 frames `#000000`, émet `[PureClient-Ready] MENU_ACTIVE` + `.purefps_menu_ready` → le Launcher donne le focus à la fenêtre LWJGL, attend 60 ms, puis suspend WebView2 (`__mashSetSuspended(true)`) dans le System Tray. `BlackHoleEmergenceRenderer` déroule l'émergence (`2150 ms`).

### 5.2 Cycle de Vie d'une Frame In-Game

```text
1. ClientTick (20 Hz)
   ├─ ClientEventBridge.onClientTick: MashHudRenderer caches, AutoGG, debounce save (100 ticks),
   │  Freelook/Snaplook, Toggle Sprint/Sneak
   └─ MixinSoundManager.updateAllSounds: migration OpenAL + synchro SoundCategory.MASTER -> MashAudioEngine

2. RenderTick START
   └─ ClientEventBridge.onRenderTick: polling inputs caméra (Freelook/Snaplook) réactivité 0 ms

3. EntityRenderer.updateCameraAndRender
   ├─ HEAD: garde restauration gamma & angles Freelook, sync Fullbright lightmap
   ├─ Input souris: @Redirect setAngles -> détourne vers MashFlags.freelookYaw/Pitch si actif
   └─ EntityRenderer.renderWorldPass
        ├─ setupCameraTransform -> orientCamera (FastCameraMatrices enregistre projection/modelview ;
        │  Freelook maintenu pour orientCamera + ActiveRenderInfo + setupTerrain + RenderManager)
        ├─ RenderGlobal.setupTerrain (MixinRenderGlobal):
        │    BFS zéro-allocation -> renderInfos & renderedStamp[] (dirty sur eyeX/Y/Z, section Y,
        │    Freelook, Snaplook, F5, FOV, Zoom) + mise à jour chunksToUpdate
        ├─ RenderGlobal.renderBlockLayer (SOLID, CUTOUT_MIPPED, CUTOUT, TRANSLUCENT):
        │    ChunkRegionManager.renderLayer() -> culling 6 faces via cam = view + ActiveRenderInfo,
        │    MultiDraw / MDI par RegionLayerArena + TerrainShaderProgram ;
        │    couche TRANSLUCENT groupée en 1 appel GL 4.3 via TranslucentBatch (repli auto section par section)
        ├─ RenderGlobal.renderEntities (pass 0 puis pass 1):
        │    ├─ Culling renderedStamp sur toute l'AABB + MixinRenderManager.shouldRender (hystérésis + DDA fail-open)
        │    ├─ Rendu entités (EntityModelBatcher VAO/ring -> unbindVertexArray en finally)
        │    ├─ TileEntities (TileEntityBatcher -> panneaux différés)
        │    ├─ EntityShadowBatcher.flush()
        │    └─ purefps$flushTextBatches(): FastNametagRenderer.flushBatch() + TntTimerRenderer.flushBatch()
        │       (chaque batcher gère son propre scope FastFontBatcher + flushIfPending avant popMatrix)
        ├─ Particules (EffectRenderer + ParticlePhysicsHelper + frustum culling)
        └─ RETURN renderWorldPass: GlStateCache.unbindVertexArray()

4. Overlay, Écrans 2D & Mesure Frame
   ├─ HudCache.render() -> GuiIngame.renderGameOverlay -> MashHudRenderer.renderOverlay():
   │    Capture FBO à 125 Hz (> ~250 FPS, hors menus/vignette) ou rendu direct ;
   │    Passe 1: NanoUiRenderer batch | Passe 2: SmoothFontRenderer batch | Passe 3: RenderItem
   │    + unbindVertexArray en finally ; viseur vanilla redessiné à chaque image via CrosshairAccess
   ├─ ForgeHooksClient.drawScreen -> GuiPureMainMenu / GuiMashClientMenu (viewport Bureau 1280×720)
   │    + unbindVertexArray en finally
   └─ MenuCursorRenderer (optionnel si vis_custom_pointer ON) -> FrameCost.beforeSwap()
        -> Display.update() -> FrameCost.afterSwap() (lignes [Image] & [Monde] dans F3 si ouvert)
```
