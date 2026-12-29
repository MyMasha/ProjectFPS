# MashClient / ProjectFPS — Guide Agent (`.agents/`)

Bienvenue dans **ProjectFPS (MashClient)** — client Minecraft Forge **1.8.9** haute performance orienté PvP/Hypixel, couplé à un **Launcher Bureau natif Windows (Rust + WebView2)** avec transition sans couture (*Singularity Curtain*) et support optionnel **Vulkan/Zink (Mesa3D 26.3.0)**.

Ce dossier `.agents/` est la référence opérationnelle canonique pour tout agent intervenant sur le dépôt. **Lis toujours ce fichier et les guides liés à ton périmètre avant d'éditer le moindre code.**

---

## 1. Stack Technique en Bref

| Couche | Technologies & Contraintes Strictes |
| :--- | :--- |
| **Mod In-Game** (`src/main/java/dev/purefps/`) | **Java 8 strict** (`JavaLanguageVersion.of(8)`), Minecraft `1.8.9`, Forge `11.15.1.2318`, MCP `mcp_stable:22-1.8.9`, SpongePowered Mixin **`0.7.11-SNAPSHOT`** (runtime) + `0.8.5` (annotation processor). Build via **Gradle 8.8** (tournant sous **JDK 17**), Architectury Loom `0.10.0.5`, Shadow `8.1.1`. |
| **Launcher Desktop** (`launcher/src/`) | **Rust Edition 2021** (`tao 0.37`, `wry 0.57` Edge WebView2, `serde`, `ureq`, `native-tls`, `zip`), cible `x86_64-pc-windows-msvc`. UI web embarquée dans `launcher/src/ui.html` (`include_str!`) sous **CSP stricte** (`default-src 'none'; connect-src 'none'; media-src 'none'`). Stockage comptes chiffré **Windows DPAPI**. |
| **Rendu GPU** | OpenGL 1.5–4.4 (LWJGL 2), arènes régionales MultiDraw/MDI (`ChunkRegionManager`), batchers VBO/VAO persistants triple-bufférisés (`PersistentRingBuffer`, `QuadIndexBuffer`), UI SDF vectorielle (`NanoUiRenderer`) + polices TrueType (`SmoothFontRenderer`), shader géodésique Trou Noir (`BlackHoleEmergenceRenderer`), backend optionnel **Mesa3D 26.3.0 Zink** (`dist/mashclient-vulkan-zink-win64.zip`, SHA-256 vérifié). |
| **Audio** | 100 % synthèse procédurale micro-percussive sans fichiers `.ogg`/`.wav` embarqués (`MashAudioEngine.java` sur OpenAL 2D + `MashSfx` Web Audio dans `ui.html`) + OpenAL Soft WASAPI basse latence (`LowLatencyAudioConfigurator.java`). |
| **Packaging & QA** | Installateur **Inno Setup 6** (`launcher/installer/mashclient.iss`), CI/Release GitHub Actions (`.github/workflows/{ci,release}.yml`), suite JUnit 4 (`PureFPSCoreTest.java`), tests unitaires Rust (`cargo test`), et harness benchmark verrouillé (`qa_benchmarks_locked/`). |

---

## 2. Index de la Documentation `.agents/`

| Document | Quand le lire ? | Contenu clé |
| :--- | :--- | :--- |
| **[ARCHITECTURE.md](ARCHITECTURE.md)** | Avant toute modification cross-couche, config ou lifecycle | Carte des packages Java & modules Rust, flux de persistance bidirectionnel, **ordre strict de sauvegarde**, cycle de vie d'une frame et handoff Launcher → Jeu. |
| **[RENDERING_INVARIANTS.md](RENDERING_INVARIANTS.md)** | **OBLIGATOIRE** avant de toucher `core/` ou `mixin/` | Les 10 invariants OpenGL/Mixin critiques découverts et corrigés (VAO unbind, `FastFontBatcher`, Display Lists, `camY` terrain, `OcclusionCuller`, `renderedStamp`, Freelook, alphaFunc). |
| **[MODULES_CATALOG.md](MODULES_CATALOG.md)** | Avant d'ajouter, modifier ou déboguer un module | Architecture des **165 modules réels** (65 HUD + 100 non-HUD), zéro module placebo, checklist 6 étapes, contrat Freelook & règles d'autorité des toggles. |
| **[UI_AND_THEMES.md](UI_AND_THEMES.md)** | Avant de toucher l'UI in-game, le HUD ou `ui.html` | Design system « Opti Client », grille 4 colonnes (`getGridColumns()`), les **6 thèmes officiels** et la synchronisation Java (`UiThemePalette`) ↔ Rust (`SetTheme`) ↔ CSS (`[data-theme]`) ↔ Shader. |
| **[AUDIO_SYSTEM.md](AUDIO_SYSTEM.md)** | Avant de toucher un son UI, OpenAL ou `MashSfx` | Guide DSP anti-IA-slop (bruit passe-bande + thock amorti, 0 LSB en fin de clip, crossfade overlap-add), recettes exactes et synchro Master Volume / `sfxEnabled` / `blackHoleMenuSound`. |
| **[BUILD_AND_TEST.md](BUILD_AND_TEST.md)** | Pour compiler, tester, déboguer un Mixin ou packager | Commandes PowerShell exactes JDK 17 + JDK 8 Gradle, Cargo, Inno Setup, QA harness verrouillé, inspection `javap` Forge 1.8.9 et pièges Java 8. |
| **[ROADMAP_AND_TODO.md](ROADMAP_AND_TODO.md)** | Pour planifier les prochaines sessions d'amélioration | Chantiers prioritaires (coordonnées HUD normalisées `[0..1]`, génération auto du catalogue, QA visuelle, localisation Rust, modules candidats, Zink/packaging). |

---

## 3. Règles d'Or Anti-Régression (NE JAMAIS VIOLER)

1. **Java 8 strict dans `src/main/java` et `src/test/java`** : aucune API Java 9+ (`List.of`, `Map.of`, `var`, `String.isBlank`, `Files.readString`, `InputStream.readAllBytes`, `Optional.isEmpty`).
2. **Sponge Mixin 0.7.11** : dans un constructeur (`<init>`), seul `@At("RETURN")` est autorisé (pas de `@At("HEAD")` ni d'injection avant `super()`). Vérifie toujours les descripteurs Forge 1.8.9 via `javap` avant de cibler une méthode/champ.
3. **Ordre de sauvegarde immuable** : toujours écrire `config/purefps.properties` **AVANT** `config/mashclient_modules.json` sur un chemin séquentiel unique. Inverser cet ordre fait croire à `MashModules.loadNow()` (`launcherSyncedNewer`) que le Launcher a écrasé la config et réverte des dizaines de toggles au redémarrage.
4. **Zéro VAO orphelin** : tout batcher OpenGL qui appelle `GlStateCache.bindVertexArray(...)` **DOIT** appeler `GlStateCache.unbindVertexArray()` dans son bloc `finally`.
5. **Zéro `FastFontBatcher.beginOuterBatch()` global dans `MixinRenderGlobal.renderEntities()`** : chaque passe texte 3D (`FastNametagRenderer`, `TntTimerRenderer`, `TileEntityBatcher`, `MixinTileEntitySignRenderer`) ouvre/ferme son propre scope et appelle `FastFontBatcher.flushIfPending()` avant tout `pushMatrix()` et avant tout `popMatrix()` / changement d'état GL.
6. **Pieds (`viewY`) vs Caméra réelle (`camY`)** : `ChunkRenderContainer` transporte les pieds interpolés (`viewY`) pour les translations OpenGL ; tout culling directionnel (`ChunkRegionManager.renderLayer`) ou raymarch (`OcclusionCuller`) doit utiliser la **vraie position caméra** (`view + ActiveRenderInfo.getPosition()` ou `viewY + eyeHeight`).
7. **Zéro Display List redirigée vers le ring VBO** : encadrer toute compilation `GL11.glNewList(..., GL_COMPILE)` par `ImmediateVboUploader.beginCompileDisplayList()` / `endCompileDisplayList()`.
8. **Zéro module placebo & parité stricte des 165 IDs** : tout module déclaré dans `MashModules.java` doit avoir un effet runtime réel, une entrée EN dans `MashEnglishCatalog.java`, et une parité exacte avec `launcher/src/ui.html` (`MASH_CATALOG`) et `launcher/src/config.rs`.
9. **Aucun toggle bloqué par un `||` fantôme** : quand un module est OFF, son comportement doit réellement se couper (ne pas garder un `|| PureFPSConfig.fastPlayerRendering` / `limitDistantGlint` / `fastSignText` qui contourne le toggle).
10. **Zéro fichier verrouillé modifié dans `qa_benchmarks_locked/`** : la suite benchmark vérifie `CHECKSUMS.sha256` avant chaque exécution ; ne modifie jamais `qa_harness.jar`, `qa_criteria.json` ou `run_qa_suite.ps1`.

---

## 4. Commandes Express de Vérification (Windows PowerShell 5.1)

```powershell
# 1. Compiler et exécuter toute la suite JUnit 4 + produire build/libs/purefps-<ver>.jar
.\gradlew.bat test remapJar

# 2. Vérifier et tester le Launcher Rust (depuis la racine du repo)
Push-Location launcher; cargo test -- --skip test_live_microsoft_device_code_endpoint; cargo check --all-targets; Pop-Location

# 3. Contrôler la syntaxe JS embarquée dans launcher/src/ui.html (si node est installé)
$html = Get-Content launcher\src\ui.html -Raw; $m = [regex]::Matches($html, '(?s)<script>(.*?)</script>'); $js = ($m | ForEach-Object { $_.Groups[1].Value }) -join "`n"; Set-Content "$env:TEMP\ui_check.js" $js -Encoding UTF8; node --check "$env:TEMP\ui_check.js"
```

Pour les options JDK 17/8 explicites, Inno Setup, `javap` et le benchmark QA, consulter [BUILD_AND_TEST.md](BUILD_AND_TEST.md).
