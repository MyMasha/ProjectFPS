# Roadmap & Backlog Technique — Prochaines Sessions

Ce document liste les chantiers prioritaires recommandés pour les prochaines itérations sur **ProjectFPS / MashClient**, classés par priorité et accompagnés de leurs critères d'acceptation.

---

## P0 — Chantiers Structurants à Fort Impact

### 1. Normalisation des Coordonnées HUD (`960×540` → Relatives `[0.0..1.0]`)
- **Problème actuel** : le *HUD Studio* du Launcher (`launcher/src/ui.html`) travaille sur un canvas fixe `960×540`, alors que le jeu (`MashHudRenderer` / `GuiMashClientMenu`) projette sur `ScaledResolution` (qui varie selon la résolution d'écran et `GuiScale`). Un widget positionné dans le Launcher peut donc se décaler en jeu lors d'un changement de résolution ou de `GuiScale`.
- **Plan recommandé** :
  1. Stocker dans `mashclient_modules.json` des coordonnées normalisées `xNorm`, `yNorm` dans `[0.0..1.0]` + ancrage (`TOP_LEFT`, `TOP_RIGHT`, `BOTTOM_LEFT`, `BOTTOM_RIGHT`, `CENTER`), avec migration rétrocompatible automatique des anciens `x`/`y` pixels (`version` schéma JSON `1.0.0 → 1.1.0`).
  2. Calculer les positions écran dans `MashHudRenderer` et dans `hud-studio` (`ui.html`) à partir de la même formule d'ancrage + clamp anti-débordement.
  3. Ajouter des tests unitaires Java + Rust vérifiant le roundtrip 720p / 1080p / 1440p / `GuiScale` 1–4.

### 2. Génération Automatique du Catalogue `MASH_CATALOG` (Single Source of Truth)
- **Problème actuel** : les 165 modules (IDs, catégories, réglages, bornes, défauts, libellés FR/EN et mappings `PureFPSConfig`) sont maintenus manuellement dans 4 endroits (`MashModules.java`, `MashEnglishCatalog.java`, `launcher/src/config.rs`, `launcher/src/ui.html` dont une ligne inline de ~78 Ko).
- **Plan recommandé** :
  1. Définir une source canonique déclarative (`shared/modules_catalog.json` ou export généré par une tâche Gradle) décrivant les 165 modules, leurs réglages, traductions FR/EN et liaisons `purefps.properties`.
  2. Générer ou valider automatiquement en CI (`gradlew test` + `cargo test`) la parité stricte :
     - 100 % des IDs identiques entre Java, Rust et `ui.html` ;
     - 100 % des clés `setting.id`, types, min/max/défauts alignés ;
     - 100 % des clés `PureFPSConfig` présentes dans `for_each_pure_setting!` et `define_module_bidirectional_sync!`.

---

## P1 — Qualité, Localisation & QA Automatisée

### 3. Tests Visuels Automatisés & QA In-Game Étendue
- **Objectif** : compléter la suite benchmark verrouillée (`qa_benchmarks_locked/`, intouchable) par une suite QA visuelle optionnelle dédiée aux régressions graphiques et UI :
  - Captures automatiques des **6 thèmes** (`carbon`, `obsidian_gold`, `nord_slate`, `crimson_noir`, `emerald_matte`, `arctic_light`) sur `GuiPureMainMenu`, `GuiMashClientMenu` (grille 4 colonnes + tiroir Inspecteur) et `MashHudRenderer` (vérification contraste mode clair `arctic_light`).
  - Scénarios de non-régression visuelle automatisés : saut devant un sous-chunk dense `minY = 64` (`FACE_UP` visible), entités derrière muret/pilier/frontière `Y = 16*k`, nametags multi-lignes + TNT timers, Freelook 360° à l'arrêt.
  - Tests headless WebView2 / Playwright sur `launcher/src/ui.html` (mock `window.ipc`) couvrant les 5 vues, les 7 modales, les 6 thèmes, la recherche des 165 modules et la capture des keybinds souris (`e.button === 1 → -98`).

### 4. Localisation Complète EN/FR du Backend Rust (`main.rs` & `platform/ui.rs`)
- **Problème actuel** : la langue par défaut est `en`, mais certaines chaînes du System Tray Win32 (`platform/ui.rs`), des dialogues fichiers (`comdlg32`) et de messages d'erreur/toast (`main.rs`) restent en français codé en dur.
- **Plan recommandé** : router 100 % des textes utilisateur Rust via `ctrl.tr(fr, en)` et rafraîchir le menu System Tray lors d'un changement de langue.

### 5. Nettoyage Dette Résiduelle & Polish Fonctionnel
- **Hot-reload `eng_chunk_threads`** : permettre d'ajuster dynamiquement le nombre de workers sans redémarrer (ou afficher explicitement un badge « Restart required » dans l'Inspecteur et le Launcher).
- **`hud_packet_rate`** : remplacer la constante affichée par un vrai compteur de paquets entrants/sortants par seconde (`MixinNetHandlerPlayClient`).
- **Alignement code mort `SplashProgress`** : `SeamlessLaunchTransition` force `splash.properties` à `enabled=false` ; auditer et retirer les reliquats inutilisés de `renderSplashThreadFrame` / `SPLASH_SHADER` si plus aucun chemin ne les invoque, et mettre à jour la Javadoc.

---

## P2 — Modules Avancés & Optimisations Moteur / Packaging

### 6. Modules Candidats à une Future Ré-Implémentation Propre
Les 40 ex-modules placebo ont été retirés pour garantir 0 interrupteur mort. Si certains reviennent sur la roadmap, ils devront suivre strictement la **checklist 6 étapes** ([MODULES_CATALOG.md](MODULES_CATALOG.md#3-checklist-obligatoire-en-6-%C3%A9tapes-ajouter-ou-modifier-un-module)) avec Mixin réel + tests :
- **Haute valeur joueur PvP/UX** :
  - `vis_scrollable_tooltips` (scroll souris sur tooltips longs dans `GuiScreen.drawHoveringText`),
  - `vis_menu_blur` / `vis_motion_blur` (vrai post-process FBO GLSL 1.20 respectant `GlStateCache.unbindVertexArray()`),
  - `wld_waypoints_local` (persistance par serveur/dimension + rendu 3D batché),
  - `wld_disconnect_confirm` (double-clic ou confirmation sur `GuiIngameMenu`),
  - `hyp_chat_copy` (clic droit / Ctrl+clic sur ligne de chat vers presse-papiers),
  - `hyp_kill_counter` / `hyp_winstreak_tracker` / `hyp_bed_destroy_alert` (parseur chat Hypixel robuste + reset fin de partie).

### 7. Optimisations Vulkan/Zink & Packaging Distribution
- **Backend Vulkan / Mesa3D Zink** :
  - Profiler les transitions d'états et allocations staging sur GPU intégrés (Intel Iris Xe / AMD Radeon iGPU) via `LiveFrameProfiler` et la suite `qa_benchmarks_locked`.
  - Préparer la mise à jour contrôlée de `dist/mashclient-vulkan-zink-win64.zip` (nouveau SHA-256 aligné dans `VulkanBackendHelper`, `runner.rs`, `release.yml`, `release-local.ps1` et `THIRD_PARTY_LICENSES.md`).
- **Distribution Windows** :
  - Signature de code Authenticode sur `MashClient-Windows-Setup.exe` et `MashClient-Windows-Portable.exe` (éliminer les avertissements SmartScreen).
  - Mise à jour contrôlée de `qa_benchmarks_locked/` (nouvelle version verrouillée v1.1.0 résolvant la référence `purefps-1.0.4.jar` → détection dynamique `purefps-*.jar` + regénération de `CHECKSUMS.sha256`).
