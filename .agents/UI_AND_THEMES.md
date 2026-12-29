# Système UI & Thèmes — Standard « Opti Client »

MashClient applique une identité visuelle **« Opti Client »** unifiée entre les écrans in-game (menu principal, Mod Menu `RSHIFT`, éditeur HUD, widgets HUD) et le Launcher Bureau Rust/WebView2 (`launcher/src/ui.html`).

---

## 1. Principes de Design « Opti Client » (Zéro Slop)

- **Surfaces mates & micro-grille** : fond sombre/clair uniforme (`canvasBg`) habillé d'une micro-grille discrète (`gridLine`), panneaux flottants mats (`shellBg`) et cartes denses (`cardBg` / `cardBgHover` / `cardBgActive`).
- **Bordures hairline `1px` nettes** : séparation structurelle par `shellBorder`, `cardBorder`, `cardBorderHover`, `cardBorderActive` — **zéro halo néon excessif, zéro dégradé multicolore générique**.
- **Switches pilules propres** : piste (`toggleTrackOff` / `toggleTrackOn`) + pastille (`toggleKnobOff` / `toggleKnobOn`) à contraste net.
- **Hiérarchie typographique stricte** : 3 niveaux de texte (`textPrimary`, `textSecondary`, `textMuted`) + `textOnAccent` lisible sur les surfaces accentuées (y compris en mode clair `arctic_light` et sur l'accent blanc de `carbon`).
- **Icônes vectorielles uniquement** :
  - En jeu : primitives SDF de `NanoUiRenderer` (`drawBrandLogo`, `drawPlayIcon`, `drawSlidersIcon`, `drawStarIcon`, `drawSoundIcon`, `drawCloseIcon`, `drawVortexIcon`, `drawGridIcon`, `drawCategoryIcon`, etc.).
  - Dans le Launcher : SVG inline dans `ui.html`.
  - **Zéro emoji Unicode** dans les contrôles UI.
- **Viewport Bureau indépendant du `GuiScale` Minecraft** : `NanoUiRenderer.beginDesktopViewport()` projette les menus sur une base logique `1280×720` avec scissor GPU (`enableDesktopScissor`) et `SmoothFontRenderer` TrueType (atlas 270 glyphes, zéro frange noire).
- **Couleurs centralisées** : interdiction d'introduire des littéraux hex ARGB ou CSS hardcodés pour les surfaces, bordures, textes ou accents — toujours lire `UiThemePalette.current()` en Java et les variables CSS `[data-theme]` dans `ui.html`.

---

## 2. Layout du Mod Menu (`GuiMashClientMenu`) & Grille 4 Colonnes

- **Structure de la fenêtre (`RSHIFT`)** :
  - **Top Bar** : logo + `MASHCLIENT`, onglets catégories pilules (`ALL`, `ACTIVE`, `FAVORITES`, `HUD`, `PVP`, `VISUAL`, `HYPIXEL`, `WORLD`, `ENGINE`), sélecteur de thème rapide, bouton Fermer.
  - **Sub Header** : compteur de modules, recherche bilingue FR/EN temps réel (`Ctrl+F`, garde anti-ZQSD), bouton `Edit HUD`.
  - **Grille scrollable (`GL_SCISSOR_TEST`)** : **4 colonnes** en vue standard (réduite dynamiquement quand le tiroir Inspecteur `336 px` est ouvert).
  - **Tiroir Inspecteur** : switch global, preview live dédiée pour `pvp_crosshair`, réglages typés (`Boolean`, `Number`, `Mode`, `Keybind`, `Color` HSB+Alpha+Chroma), bouton `Reset`.
  - **Footer** : profils `FPS` / `Balanced` / `Quality`, `Snap: ON/OFF`, sélecteur `Theme`, `Lang: EN/FR`, télémétrie live.
- **Invariant de hit-testing (`getGridColumns()`)** :
  - **TOUJOURS** passer par le helper partagé `getGridColumns()` dans `GuiMashClientMenu` à la fois pour le rendu des cartes, le calcul de hauteur scrollable et `mouseClicked(...)`. Ne jamais coder en dur `int cols = 3` ou `int cols = 4` dans une seule des deux méthodes (source historique de clics décalés quand l'Inspecteur est ouvert).
- **Éditeur HUD intégré** :
  - Modes *peek* (`TAB`) et *canvas* (`Edit HUD`), drag + poignée de redimensionnement, déplacement clavier `1 px` (`5 px` avec `Shift`), aimantation magnétique `HudSnapEngine`.
  - Rendu HUD (`MashHudRenderer`) en 3 passes batchées : (1) `NanoUiRenderer`, (2) `SmoothFontRenderer.small()`, (3) `RenderItem`.

---

## 3. Les 6 Thèmes Officiels (`UiThemePalette`)

Définis dans `src/main/java/dev/purefps/client/ui/UiThemePalette.java` (`UiThemePalette.ALL`) et reflétés à l'identique dans `launcher/src/ui.html` (`[data-theme="..."]`) :

| # | ID normalisé | Nom affiché | Mode | `canvasBg` | `shellBg` | `shellBorder` | `accent` | `textOnAccent` | `shaderTint (R, G, B)` |
| :-: | :--- | :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| 1 | **`carbon`** *(défaut)* | Carbon | Dark | `0xEA09090B` | `0xF2111114` | `0xFF27272A` | `0xFFFFFFFF` | `0xFF09090B` | `(0.94, 0.95, 0.98)` |
| 2 | **`obsidian_gold`** | Obsidian Gold | Dark | `0xEA080A0F` | `0xF20D1017` | `0xFF262A36` | `0xFFE8C15A` | `0xFF0B0D12` | `(1.00, 0.82, 0.45)` |
| 3 | **`nord_slate`** | Nord Slate | Dark | `0xEA0C1119` | `0xF2121924` | `0xFF263345` | `0xFF7DD3FC` | `0xFF0B111A` | `(0.55, 0.84, 1.00)` |
| 4 | **`crimson_noir`** | Crimson Noir | Dark | `0xEA0C090B` | `0xF2140F12` | `0xFF2F2127` | `0xFFF43F5E` | `0xFFFFFFFF` | `(0.98, 0.34, 0.45)` |
| 5 | **`emerald_matte`** | Emerald Matte | Dark | `0xEA080E0C` | `0xF20E1714` | `0xFF1F332B` | `0xFF34D399` | `0xFF06120E` | `(0.36, 0.90, 0.68)` |
| 6 | **`arctic_light`** | Arctic Light | **Light** | `0xEFF5F5F7` | `0xF7FFFFFF` | `0xFFD8D8DF` | `0xFF111114` | `0xFFFFFFFF` | `(0.86, 0.90, 0.96)` |

### Tokens complets exposés par `UiThemePalette`
- **Structure** : `canvasBg`, `gridLine`, `shellBg`, `shellBorder`
- **Cartes** : `cardBg`, `cardBgHover`, `cardBgActive`, `cardBorder`, `cardBorderHover`, `cardBorderActive`
- **Contrôles** : `pillBg`, `pillBgActive`, `inputBg`, `inputBorder`, `inputBorderFocus`, `toggleTrackOff`, `toggleTrackOn`, `toggleKnobOff`, `toggleKnobOn`
- **Typographie & Accents** : `textPrimary`, `textSecondary`, `textMuted`, `textOnAccent`, `accent`, `accentSoft`
- **HUD** : `hudBg`, `hudBorder`, `hudText`, `hudSubtext`, `hudKeyActiveBg`, `hudKeyActiveText`
- **Sémantique** : `danger`, `success`, `warning`
- **Shader Trou Noir** : `shaderTintR`, `shaderTintG`, `shaderTintB`

---

## 4. Pipeline de Synchronisation Multi-Couches

```text
  [Sélecteur Thème In-Game (GuiMashClientMenu / GuiPureMainMenu)]
       │  UiThemePalette.nextTheme()  ou  PureFPSConfig.uiTheme = id
       ▼
  [PureFPSConfig.uiTheme]  <── normalizeUiTheme(raw) ──>  config/purefps.properties (uiTheme=<id>)
       │                                                                ▲
       ├─> UiThemePalette.current() -> Menus & MashHudRenderer          │
       └─> shaderTintR/G/B          -> BlackHoleEmergenceRenderer       │
                                                                        ▼
  [Launcher ui.html] ── IpcCommand::SetTheme { theme } ──> [Rust main.rs + config.rs]
       ▲                                                      PureClientSettings.ui_theme
       └────────── WebviewPushPayload (state.settings.ui_theme) ────────┘
       │
       ├─> document.documentElement.setAttribute("data-theme", themeId)
       └─> Uniformes de teinte du shader WebGL2 Trou Noir
```

### Règles de contrat à respecter lors d'une évolution de thème
1. **Normalisation tolérante** : `PureFPSConfig.normalizeUiTheme(raw)` (et son pendant Rust dans `launcher/src/config.rs`) normalise les alias (`obsidian-gold`/`gold`, `nord`, `crimson`, `emerald`, `light`, etc.) et retombe toujours sur `"carbon"` pour toute valeur inconnue ou nulle.
2. **IPC Launcher** : la commande est exactement `{ "cmd": "set_theme", "theme": "<id>" }` → `IpcCommand::SetTheme { theme: String }` (`launcher/src/events.rs`), qui met à jour `PureClientSettings.ui_theme`, persiste `purefps.properties` (en respectant l'ordre de sauvegarde avec `mashclient_modules.json`), puis pousse l'état mis à jour vers WebView2.
3. **Shader Trou Noir** : en Java (`BlackHoleEmergenceRenderer`) comme en JS WebGL2 (`ui.html`), le disque d'accrétion applique une teinte subtile dérivée du thème actif (`shaderTintR/G/B`) sans dénaturer l'ACES tone mapping ni le contraste du menu principal.
4. **Accessibilité & contraste mode clair (`arctic_light`)** : toujours vérifier que les boutons actifs utilisent `textOnAccent` (et non `0xFFFFFFFF` en dur) et que les fonds translucides HUD (`hudBg`, `hudBorder`, `hudText`) restent lisibles sur le ciel lumineux comme sur un fond sombre.
