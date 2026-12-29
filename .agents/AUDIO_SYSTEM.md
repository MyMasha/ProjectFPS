# Système Audio & Guide DSP Anti-IA-Slop

MashClient **n'embarque aucun fichier audio** (`.ogg`, `.wav`, `.mp3`). La CSP stricte du Launcher (`media-src 'none'; connect-src 'none'`) impose une synthèse 100 % procédurale côté WebView2, et le Mod Java pré-synthétise ses propres tampons PCM 44.1 kHz stéréo 16-bit pour OpenAL 2D.

Ce guide codifie la grammaire DSP **« Tactile, Organique & Sobre »** partagée entre `MashAudioEngine.java` et `MashSfx` (`launcher/src/ui.html`), ainsi que les règles de synchronisation volume/mute.

---

## 1. Architecture Audio Globale

| Composant | Fichier | Rôle exact |
| :--- | :--- | :--- |
| **Synthétiseur UI & Trou Noir (Java)** | `src/main/java/dev/purefps/client/audio/MashAudioEngine.java` | Pré-synthétise **8 tampons PCM stéréo 16-bit 44.1 kHz** (`CLIP_HOVER`, `CLIP_CLICK`, `CLIP_TOGGLE_ON`, `CLIP_TOGGLE_OFF`, `CLIP_MENU_OPEN`, `CLIP_JOIN`, `CLIP_EMERGENCE`, `CLIP_AMBIENT_LOOP`), lus sur OpenAL 2D (6 sources UI + 1 source boucle ambiante) avec fallback `javax.sound.sampled.Clip` avant `AL.create()`. |
| **Synthétiseur UI & Plunge (Launcher)** | `launcher/src/ui.html` (`MashSfx`) | Pré-génère les `AudioBuffer` Web Audio API au boot selon les mêmes équations DSP que Java, joués via `AudioBufferSourceNode` avec léger jitter `playbackRate` (0 allocation d'oscillateurs par clic, latence < 1 ms, compatible CSP `media-src 'none'`). |
| **OpenAL Soft WASAPI Basse Latence** | `src/main/java/dev/purefps/client/audio/LowLatencyAudioConfigurator.java` & `launcher/src/runner.rs` | Génère `config/mashclient_alsoft.ini` (`drivers=mmdevapi,dsound`, `periods=3`, `period_size=320`, `sources=256`), gère le switch de périphérique de sortie audio, le limiteur de rafales par tick (`wld_sound_limiter`), et les multiplicateurs de volume/pitch (`wld_footstep_vol`, `wld_portal_sound_mute`, `wld_wither_dragon_mute`, `hyp_mystery_dust_mute`, `pvp_sound_hit_confirm`). |
| **Hooks SoundManager / Reload** | `MixinSoundManager.java`, `MixinSoundHandler.java`, `FastResourcePackReload.java` | 64 canaux Paulscode, pré-décodage OGG combat/pas, rate-limit `playSound`, dédoublonnage `setListener`, court-circuit reload OpenAL si pack sans `.ogg`/`sounds.json`, et synchronisation du Master Volume Minecraft vers `MashAudioEngine`. |

---

## 2. Principes Acoustiques Anti-IA-Slop (RÈGLES DSP STRICTES)

### 2.1 Interdictions Absolues (Signatures « IA Slop » bannies)
1. **Zéro glissando sinusoïdal perceptible** : pas de sirènes `440 → 659 Hz` / `460 → 700 Hz` sur les toggles, ni de « piou/bloop » montants/descendants sur le hover.
2. **Zéro onde `triangle` / `sawtooth` nue non filtrée** : donne un timbre 8-bit/plastique « bwoop » agressif.
3. **Zéro accord musical ou carillon** : interdiction des arpèges majeurs (`A4-C#5-E5` type ascenseur/micro-ondes) sur les boutons de navigation.
4. **Zéro sinusoïde pure au-dessus de `320 Hz`** : au-delà de `320 Hz`, utiliser uniquement du **bruit filtré amorti** (biquad passe-bande) pour les transitoires mécaniques.
5. **Zéro filtre passe-bande sifflant haute-fréquence** (ex. `2200 Hz` à haut gain dans un transition sweep).

### 2.2 Modélisation Physique Micro-Percussive à 2 Couches
Tout son d'interface imite un **switch mécanique lubrifié / retour haptique mat** :
- **Couche A — Transitoire de contact (`0.2 – 3 ms`)** : impulsion très courte de bruit blanc/rose passant dans un **biquad passe-bande (`1.25 – 3.4 kHz`, `Q = 0.8 – 1.2`)**, attaque quasi-instantanée (`0.2 – 0.4 ms`), déclin exponentiel sec (`τ = 1.3 – 2.5 ms`). Produit le toucher physique sans hauteur musicale.
- **Couche B — Corps résonant amorti « Thock » (`5 – 20 ms`)** : mode grave très amorti (`130 – 285 Hz`, `τ = 4 – 12 ms`, léger *pitch settle* sur 4 ms maximum, jamais un glide audible), adouci par un soft-clipper `tanh` puis un passe-bas (`2.6 – 4.8 kHz`).

### 2.3 Zéro Clic DC & Boucles Sans Couture
- **Fin de buffer PCM à 0 LSB** : appliquer systématiquement une **fenêtre de fin demi-cosinus** `0.5 * (1 + cos(π * u))` sur les `2 – 8 ms` finales de chaque clip Java (amplitude finale garantie `<= 2 LSB`, jamais de coupure brute d'une exponentielle non nulle). En Web Audio, toujours ramener le gain à `0.0` exact (`linearRampToValueAtTime(0.0, ...)`).
- **Boucles ambiantes par crossfade circulaire (Overlap-Add)** :
  - **Interdiction absolue** d'appliquer un fade-in/fade-out vers `0.0` aux deux extrémités d'un buffer en boucle (`loop = true`) — cela crée un trou/pompage périodique audible toutes les 3 s !
  - Utiliser un **vrai crossfade circulaire overlap-add** (et un pré-chauffage circulaire des filtres IIR sur ≥ 8192 samples) afin que la jonction `frame[N-1] → frame[0]` ait une discontinuité `< 32 LSB`.
- **Micro-humanisation organique** : appliquer un jitter de pitch subtil `±2.5 %` (`0.975 – 1.025` via `AL10.AL_PITCH` en OpenAL et `playbackRate` en Web Audio) sur les actions répétées (`hover`, `click`).

---

## 3. Spécification des 8 Recettes DSP Unifiées

| Son | Durée cible | Recette DSP (Java & Launcher) | Pic crête cible | Notes & Contraintes |
| :--- | :---: | :--- | :---: | :--- |
| **`HOVER`** | `~11 ms` | Bruit filtré BP (`2400 Hz`, `Q = 1.05`, `τ = 1.8 ms`) + trace corps mat `220 Hz` (`τ = 2 ms`). Fin demi-cosinus `2 ms`. | `~0.020` (`-34 dBFS`) | Cooldown `>= 75 ms`. Dans `ui.html`, restreindre le `mouseover` aux éléments primaires (exclure `.win-btn`, `.modal-close-btn`, `.search-clear-btn`, `.toast-close`). |
| **`CLICK`** | `~20 ms` | Contact BP `2750 Hz` (`Q = 0.95`, `τ = 1.9 ms`) + thock `195 → 130 Hz` (settle 4.5 ms, `τ = 5.2 ms`) + `tanh` + LP `4200 Hz`. Fin cosinus `3 ms`. | `~0.082` (`-22 dBFS`) | Jitter pitch `±2.5 %`. |
| **`TOGGLE_ON`** | `~32 ms` | Double micro-impulsion sèche : pré-contact `t=0 ms` (BP `1800 Hz`, `τ=1.4 ms`) + verrouillage `t=9 ms` (BP `3200 Hz`, `τ=2 ms` + corps `285 Hz`, `τ=5 ms`) + LP `4800 Hz`. Pan centré `L=R`. | `~0.085` (`-21 dBFS`) | Clair et ferme sans hauteur chantante. |
| **`TOGGLE_OFF`** | `~32 ms` | Double micro-impulsion mate inversée : décrochage `t=0 ms` (BP `2300 Hz`, `τ=1.3 ms`) + repos `t=10 ms` (BP `1250 Hz`, `τ=2.3 ms` + corps `160 Hz`, `τ=5.8 ms`) + LP `2600 Hz`. Pan centré `L=R`. | `~0.078` (`-22 dBFS`) | Contraste organique clair/mat avec `TOGGLE_ON`. |
| **`MENU_OPEN`** | `~58 ms` | Micro-thock d'ancrage `165 Hz` (`τ=5.5 ms`) + souffle d'air rose filtré BP doux (`450 → 1050 Hz`, `Q=0.65`, enveloppe `sin²`). Fin cosinus `6 ms`. | `~0.055` (`-25 dBFS`) | Sec et discret sur `RSHIFT` / bouton Modules. |
| **`JOIN`** | `~68 ms` | Double-thock profond sobre : `t=0 ms` (BP `2500 Hz` + corps `140 Hz`, `τ=11 ms`) + `t=22 ms` (BP `1600 Hz` + corps `195 Hz`, `τ=12 ms`) + LP `3600 Hz`. Fin cosinus `8 ms`. | `~0.095` (`-20 dBFS`) | Remplace l'ancien carillon majeur `A-C#-E`. |
| **`AMBIENT_LOOP`** | **`6.00 s` exact** | Bruit brun/rose stéréo décorrélé, pré-chauffé circulairement, LP 2-pôles doux `70–125 Hz` (respiration lente `±8 %`) + air chaud BP `190–250 Hz` très bas + trace sub saturée `38 Hz` (`<= 0.018`). Crossfade circulaire overlap-add. | `~0.040` (`-28 dBFS`) | **Invariant test JUnit** : `MashAudioEngine.synthBlackHoleAmbientLoop()` doit rester `public static` et retourner exactement **`44100 * 6 * 4 = 1 058 400` octets**. |
| **`EMERGENCE` / `PLUNGE`** | Java `>= 2.40 s` / Launcher `~1.55 s` | Rumble cinéma bruit rose/brun stéréo filtré LP doux (`65 → 280 → 70 Hz`, `Q=0.7`) + sub calme `36 → 46 → 34 Hz` + `tanh` doux. Fin cosinus propre. | `0.13 – 0.22` | **Invariant test JUnit** : `MashAudioEngine.synthBlackHoleEmergence()` doit rester `public static`, `length > 400_000` octets (`>= 2.40 s = 423 360` octets) et `length % 4 == 0`. |

---

## 4. Synchronisation Master Volume, `sfxEnabled` & `blackHoleMenuSound`

Trois règles de plomberie sont obligatoires pour qu'aucun son ne joue quand l'utilisateur l'a coupé :

1. **Master Volume Minecraft → `MashAudioEngine.setMasterVolume(float)`** :
   - Dans `MixinSoundManager.updateAllSounds(...)`, lire `mc.gameSettings.getSoundLevel(SoundCategory.MASTER)` et appeler `MashAudioEngine.setMasterVolume(vol)` dès que la valeur varie (`|vol - lastSynced| > 1e-4F`, zéro allocation).
   - Dans `MashHudRenderer` (`wld_mute_unfocused`), synchroniser également `MashAudioEngine.setMasterVolume(targetBgVol)` à la perte de focus et restaurer au retour.
   - Si `SoundCategory.MASTER == 0.0F`, tous les sons UI et ambiants `MashAudioEngine` sont totalement silencieux.
2. **Synchronisation `sfxEnabled` (Java ↔ Rust ↔ `ui.html`)** :
   - `PureFPSConfig.sfxEnabled` (`sfxEnabled` dans `config/purefps.properties`) est mappé dans `launcher/src/config.rs` (`PureClientSettings.sfx_enabled` dans `for_each_pure_setting!`).
   - Dans `launcher/src/ui.html`, le bouton son UI (`btn-sfx-toggle`) lit `state.settings.sfx_enabled` et envoie `set_setting` (`key: "sfx_enabled"`) via IPC (fallback `localStorage` uniquement hors IPC). Couper les sons UI dans le Launcher coupe immédiatement ceux du jeu et inversement.
3. **Respect strict de `blackHoleMenuSound` partout** :
   - `MashAudioEngine.updateMenuAmbientLoop(...)` vérifie `PureFPSConfig.enabled && PureFPSConfig.sfxEnabled && PureFPSConfig.blackHoleMenuSound`.
   - `MashAudioEngine.playBlackHoleEmergenceOnce()` vérifie aussi `!PureFPSConfig.enabled || !PureFPSConfig.sfxEnabled || !PureFPSConfig.blackHoleMenuSound` (jamais de contournement !).
   - `MashSfx.playPlunge()` dans `ui.html` vérifie `muted || state.settings.black_hole_menu_sound === false`.
   - `BlackHoleEmergenceRenderer` déclenche l'émergence uniquement sur la 1re frame réelle du menu (OpenAL initialisé), jamais prématurément sur le thread Splash pré-OpenAL.
