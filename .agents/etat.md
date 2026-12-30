# État du projet (30 décembre 2026)

Dernière version : **1.0.19**.

## Historique récent (1.0.12 → 1.0.19)

- **1.0.12** : audit complet corrigé, réglages FPS au lancement (GPU dédié Windows, `options.txt` assaini, mémoire bornée), `client/ComfortModules.java`, `core/MashLog.java`, traduction anglaise launcher (`launcher/src/i18n.rs`).
- **1.0.13** :
  - ligne `[Image]` dans F3, qui montre où part le temps de chaque image (`core/FrameCost.java`) ;
  - conseil d'affichage corrigé dans les réglages du launcher.
- **1.0.14** : cache du HUD (`core/HudCache.java`), avec l'interrupteur `/mashclient hudcache` (**1570 FPS mesurés** sans F3 sur le PC de référence).
- **1.0.15** : vitres et eau dessinées en un seul appel (`core/TranslucentBatch.java`) et ligne `[Monde]` dans F3.
- **1.0.16** : fusion complète des gains 1.0.12–1.0.15 avec la refonte qualité/rendu/UI/audio :
  - **Correctifs rendu, blocs & entités** : face supérieure des blocs (`FACE_UP`) corrigée au saut via vraie position caméra `ActiveRenderInfo` + marge `2.05D` (`core/ChunkRegionManager.java`) ; fin du clignotement d'entités (`core/OcclusionCuller.java` position yeux + anti-auto-hit + fail-open, `GlStateCache.unbindVertexArray()` en `finally` sur chaque batcher VAO, garde `compilingDisplayListDepth` autour de `glNewList`, `renderedStamp` sur toute l'AABB `minY..maxY`).
  - **Nametags, TNT & panneaux** : suppression de `FastFontBatcher.beginOuterBatch()` global dans `MixinRenderGlobal.renderEntities()`, barrières `flushIfPending()`, `alphaFunc(0.1F)`, décalage Z `-0.04F` et alignement F5.
  - **Freelook & fiabilité modules** : modes Hold/Toggle (`pvp_freelook`), stabilité focus Win32/AZERTY, maintien des angles caméra sur `setupTerrain`/`ActiveRenderInfo`/`RenderManager`, restauration systématique `thirdPersonView`, ordre strict de sauvegarde config (`purefps.properties` avant `mashclient_modules.json`), suppression des faux `||` qui bloquaient les toggles OFF.
  - **167 modules réels (zéro placebo)** : 65 HUD + 102 non-HUD (`22 PvP`, `24 Visual`, `12 Hypixel`, `16 World`, `28 Engine`), incluant `wld_waypoints_local` (coordonnées de mort) et `wld_disconnect_confirm` (confirmation de déconnexion) via `client/ComfortModules.java` ; 38 ex-placebos retirés ; parité stricte Java / `launcher/src/ui.html` / `launcher/src/config.rs`.
  - **UI « Opti Client » & 6 thèmes officiels synchronisés** (`carbon`, `obsidian_gold`, `nord_slate`, `crimson_noir`, `emerald_matte`, `arctic_light`) entre les écrans in-game (`client/ui/UiThemePalette.java`, `gui/GuiMashClientMenu.java` grille 4 colonnes, `gui/GuiPureMainMenu.java`, `module/MashHudRenderer.java`), le shader Trou Noir et le Launcher (`launcher/src/ui.html`, IPC `SetTheme`).
  - **Audio organique procédural** : refonte DSP micro-percussive anti-slop (`client/audio/MashAudioEngine.java` + `MashSfx` dans `ui.html`), fin de clip 0 LSB, boucle ambiante overlap-add sans couture, synchronisation Master Volume Minecraft, `sfxEnabled` et `blackHoleMenuSound`.
  - **Documentation `.agents/` unifiée** : suivi vivant (`regles.md`, `etat.md`, `taches/01..06.md`) combiné avec les 7 guides d'ingénierie et invariants (`ARCHITECTURE.md` → `ROADMAP_AND_TODO.md`).
- **1.0.17** : optimisations RD=16 360° & mouvement, correctifs Audio OpenAL, refonte HUD/UI et module Musique :
  - **Performances mesurées (lobby BedWars Hypixel, PC de référence, OpenGL sans bordure)** : **1784.86 FPS** à RD=8 et **1773.60 FPS** à RD=16 (rotation 360° tout visible) ; correctifs de fluidité en mouvement **F1/F2/F3**, profil matériel adaptatif (`core/AdaptivePerformanceTuner.java`), batching nametags/particules (`core/NametagBillboardEngine.java`, `core/ParticleBatcher.java`).
  - **8 correctifs Audio OpenAL** : stabilisation WASAPI (`4 × 512`, stéréo `int16`, 48 kHz), suppression des coupures/underruns et des `IllegalStateException` OpenAL, rechargement Resource Packs sans perte audio (`LowLatencyAudioConfigurator.java`, `MashAudioEngine.java`, `MixinSoundManager.java`, `MixinSoundHandler.java`).
  - **HUD, ClickGUI & Resource Packs** : échelle globale du HUD (`50%–200%` + anti-chevauchement) et synchronisation du Style Visuel Global (jeu ↔ Studio HUD 16:9), ClickGUI `RSHIFT` compact, navigateur Custom Resource Packs avec recherche temps réel et sous-dossiers.
  - **Launcher & thèmes** : nouveau thème **Daylight**, vraie tête du skin joueur dans le launcher, module **Musique** intégré (Spotify / Apple Music + paroles synchronisées **LRCLIB** via `launcher/src/music.rs`).
  - **Compatibilité Hypixel documentée** : inventaire exhaustif des 167 modules dans `docs/hypixel-modules-compatibility.md`.
- **1.0.18** : déblocage explicite de `pvp_freelook` sur tous les serveurs (y compris `hypixel.net` / `*.hypixel.net`, modes Hold & Toggle intacts sans aucun refus client) ; `isHypixelServerAddress` conservé pour `hyp_autogg` et `hyp_chat_tabs` ; documentation `README.md` et `docs/hypixel-modules-compatibility.md` mise à jour (`100 %` des 167 modules actifs, statut `Débloqué — À vos risques sur Hypixel` pour `pvp_freelook`).
- **1.0.19** : ajout du module HUD in-game `hud_music` (**168 modules réels** : 66 HUD + 102 non-HUD, parité 100 % Java / Rust / HTML) couplé au pont temps réel asynchrone zéro-FPS `client/MusicHudBridge.java` (`cache/now_playing.json` écrit par `launcher/src/music.rs`) affichant titre, artiste, barre de progression et paroles synchronisées **LRCLIB** (Spotify / Apple Music).

## Où se trouve quoi
| Sujet | Fichier (sous `src/main/java/dev/purefps/`) |
|---|---|
| Rendu du terrain, entités, tuiles | `mixin/MixinRenderGlobal.java`, `core/ChunkRegionManager.java` |
| Vitres, glace et eau en 1 appel GL 4.3 | `core/TranslucentBatch.java` |
| Cache du HUD (125 Hz, `/mashclient hudcache`) | `core/HudCache.java` |
| Boucle de jeu, échange d'image, fenêtre | `mixin/MixinMinecraft.java` |
| Sans bordure, +1px, plein écran | `core/BorderlessWindowHelper.java` |
| Répartition du temps dans F3 (`[Image]` / `[Monde]`) | `core/FrameCost.java`, `mixin/MixinGuiOverlayDebug.java` |
| Journalisation dédoublonnée anti-spam | `core/MashLog.java` |
| Mesure détaillée vers un CSV | `core/LiveFrameProfiler.java` (`-Dpurefps.liveProfOut=<fichier>`) |
| Détection du mode Vulkan | `core/VulkanBackendHelper.java` |
| Réglages et profils | `config/PureFPSConfig.java` |
| Registre des 168 modules & flags O(1) | `module/MashModules.java`, `module/MashFlags.java`, `module/MashEnglishCatalog.java` |
| Pont musique HUD in-game (`hud_music` + LRCLIB) | `client/MusicHudBridge.java`, `module/MashHudRenderer.java`, `launcher/src/music.rs` |
| Modules de confort (mort, déconnexion, bossbar, hitboxes, chunk borders, block overlay) | `client/ComfortModules.java` |
| UI « Opti Client » & 6 thèmes synchronisés | `client/ui/UiThemePalette.java`, `client/ui/NanoUiRenderer.java`, `gui/GuiMashClientMenu.java` |
| Audio procédural organique | `client/audio/MashAudioEngine.java`, `client/audio/LowLatencyAudioConfigurator.java` |
| Lancement du jeu & traduction launcher | `launcher/src/runner.rs`, `launcher/src/i18n.rs`, `launcher/src/ui.html` |

## Mesures sur le PC de référence
Ryzen 5 5500, RTX 4060 (pilote 621.40), écran 2560x1440, distance 8, profil FPS, lobby BedWars d'Hypixel, version 1.0.12.

| Configuration | FPS |
|---|---|
| Vulkan, sans bordure +1px (2560x1441) | 944 |
| OpenGL, sans bordure +1px (2560x1441) | 1242 |
| OpenGL, sans bordure, +1px coupé | environ 1300 |
| OpenGL, fenêtre agrandie (2560x1417) | 988 |
| OpenGL, petite fenêtre (1280x720) | 720 |
| Autre launcher, conditions non vérifiées | 1600 |

Ce sont des relevés uniques : un lobby varie d'un moment à l'autre.

### Ce qu'on en déduit
- Quatre fois moins de pixels ne donne aucun gain : le remplissage de l'image par la carte graphique **n'est pas** le frein.
- Couper le +1px rapporte environ 5 %, mais bloque les captures d'écran et fige les streams Discord. Il doit rester activé.
- Le mode fenêtré est plus lent. La cause n'est pas prouvée (composition Windows probable).

### Répartition mesurée (1.0.13, OpenGL, sans bordure +1px, F3 ouvert, 1289 FPS affichés)
`1.54 ms | GPU 0.43 ms | world 0.76 + HUD 0.48 + tick 0.05 + display 0.18 + other 0.07`

Le processeur est donc le frein, pas la carte graphique. La demi-seconde mesurée était plus lente (1,54 ms) que la moyenne affichée. Le propriétaire a aussi vu un pic à 1700 FPS.

### Après le cache du HUD (1.0.14, mêmes réglages, même endroit)
`0.65 ms | GPU 0.37 ms | world 0.40 + HUD 0.04 + tick 0.02 + display 0.13 + other 0.06`

1340 FPS affichés avec F3, **1570 FPS sans F3**. Le HUD passe de 0,48 à 0,04 ms. Les autres postes ont aussi baissé alors que le code n'a pas changé : la demi-seconde mesurée en 1.0.13 était plus lente que la moyenne, les deux lignes ne se comparent donc pas poste par poste.

### Mesures 1.0.17 (PC de référence, OpenGL sans bordure, lobby BedWars Hypixel)
- **RD=8** : **1784.86 FPS** mesurés.
- **RD=16 (rotation 360° tout visible)** : **1773.60 FPS** mesurés (avec correctifs mouvement F1/F2/F3 et batchers 1.0.17).

### Mesures à ne pas utiliser
- Avec le menu pause ou un menu ouvert : le client ralentit exprès le rendu du monde.
- Avec le jeu en arrière-plan : le client se limite exprès à 60 FPS.
