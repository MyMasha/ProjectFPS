# Compatibilité Hypixel & Inventaire Exhaustif des 168 Modules MashClient

**Version auditée :** MashClient `v1.0.19` (Minecraft Forge `1.8.9`)  
**Serveurs couverts par les règles Hypixel :** `hypixel.net` et `*.hypixel.net` (dont `mc.hypixel.net`)  
**Sources de vérité :** `MashModules.java`, `MashEnglishCatalog.java`, `ClientEventBridge.java`, `MixinGuiNewChat.java`, `HypixelChatTabsHelper.java`, `TntTimerRenderer.java`

---

## 1. Politique MashClient — 100 % des 168 Modules Actifs & Non Bloqués

MashClient applique trois principes stricts et transparents :

1. **Zéro suppression, zéro blocage client :** **100 % des 168 modules (dont `pvp_freelook`) sont actifs, visibles, configurables et non bloqués par le client, y compris sur Hypixel** (`RSHIFT` et launcher Windows `MashClient.exe`). Aucun module n'est supprimé, masqué ni bloqué automatiquement selon l'adresse du serveur.
2. **Avertissement transparent sur le règlement Hypixel :** les règles d'Hypixel interdisent *Perspective Mod / Freelook* (`pvp_freelook`) depuis août 2021. Bien que MashClient laisse `pvp_freelook` **débloqué partout (y compris sur `hypixel.net` / `*.hypixel.net`)**, son utilisation sur Hypixel se fait **strictement à vos propres risques** (désactivez le module dans `RSHIFT` ou dans le launcher si vous souhaitez respecter strictement les règles d'Hypixel).
3. **Zéro paquet de triche & zéro placebo :** aucun des 168 modules ne modifie les paquets de mouvement, de combat ou de portée envoyés au serveur ; tous les 168 modules disposent d'un consommateur runtime réel (parité 100 % entre `MashModules.java`, `MashEnglishCatalog.java` et `launcher/src/ui.html`).

### Synthèse des 168 modules par catégorie

| Catégorie | Préfixe | Total | Défaut ON | Défaut OFF | Comportement sur `mc.hypixel.net` |
| :--- | :--- | :---: | :---: | :---: | :--- |
| **HUD** | `hud_` | **66** | 6 | 60 | 66/66 **Autorisé** (widgets d'affichage passifs 100 % locaux) |
| **PVP** | `pvp_` | **22** | 11 | 11 | 21 **Autorisé**, 1 **Débloqué — À vos risques sur Hypixel** (`pvp_freelook`, actif sans blocage client) |
| **VISUAL** | `vis_` | **24** | 18 | 6 | 23 **Autorisé**, 1 **Adapté Hypixel** (`vis_tnt_timer` : détection auto BedWars `2.60 s`) |
| **HYPIXEL** | `hyp_` | **12** | 6 | 6 | 1 **Spécifique Hypixel** (`hyp_autogg`), 1 **Adapté Hypixel** (`hyp_chat_tabs`), 10 **Dédié Hypixel (Autorisé)** |
| **WORLD** | `wld_` | **16** | 11 | 5 | 16/16 **Autorisé** (fenêtre, audio, confort client, zéro altération gameplay) |
| **ENGINE** | `eng_` | **28** | 28 | 0 | 28/28 **Autorisé** (optimisations OpenGL/Vulkan/CPU purement locales) |
| **TOTAL** | — | **168** | **80** | **88** | **168/168 actifs et non bloqués** — **0 supprimé** — **1 à vos risques sur Hypixel (`pvp_freelook`)** |

### Légende des statuts Hypixel

- **Autorisé** : module 100 % client-side (HUD, rendu, audio ou confort), sans aucune modification de paquets serveur ni restriction sur Hypixel.
- **Débloqué — À vos risques sur Hypixel** : module pleinement actif et non bloqué par le client (y compris sur `hypixel.net` / `*.hypixel.net`), mais interdit par le règlement Hypixel — à utiliser sous votre propre responsabilité ou à désactiver avant de rejoindre Hypixel.
- **Spécifique Hypixel** : module qui ne s'exécute que lorsque le client est connecté à `hypixel.net` / `*.hypixel.net`.
- **Adapté Hypixel** : module actif partout avec détection et adaptation automatique dédiée à Hypixel (routage chat ou durée de mèche TNT BedWars).
- **Dédié Hypixel (Autorisé)** : module conçu pour les lobbys, le chat ou la Tablist Hypixel (100 % local, également utilisable sur tout autre serveur).

---

## 2. Adaptations & Comportements Spécifiques sur Hypixel (`hypixel.net` / `*.hypixel.net`)

### 2.1 Détection stricte du domaine Hypixel

La détection du serveur repose exclusivement sur `ClientEventBridge.isHypixelServerAddress(rawServerIp)` (`src/main/java/dev/purefps/client/ClientEventBridge.java:258-352`), utilisée uniquement par `hyp_autogg` et `hyp_chat_tabs` :

- Valide strictement `hypixel.net` ou `<label>(.<label>)*.hypixel.net` selon RFC 1123 (insensible à la casse, port optionnel `:1..65535`, point final DNS FQDN optionnel ex. `MC.HYPIXEL.NET.`).
- Rejette systématiquement les domaines trompeurs ou malformés (`evilhypixel.net`, `hypixel.net.evil.com`, caractères de contrôle, `@`, `/`, `..`), vérifié par les tests unitaires (`PureFPSCoreTest.java:2481-2491`).

### 2.2 `pvp_freelook` (Freelook / Caméra libre 360°)

- **Statut :** **Débloqué — À vos risques sur Hypixel** (`ClientEventBridge.java:814-863`).
- **Comportement client :**
  - Le module est **100 % actif et non bloqué par le client sur tous les serveurs, y compris `hypixel.net` et `*.hypixel.net`** (ainsi qu'en Solo), en mode *Maintenir* (`Hold`) comme en mode *Basculer* (`Toggle`), avec touche `LALT` et support `AltGr` AZERTY.
  - Aucun blocage automatique, aucun reset forcé et aucun refus d'activation n'est appliqué côté client.
  - Effet 100 % caméra locale : aucun paquet serveur de mouvement ou d'orientation n'est altéré.
- **Avertissement règlement Hypixel :**
  - Hypixel interdit explicitement *Perspective Mod / Freelook* depuis août 2021 (vision périphérique 360° découplée de la direction de course — susceptible d'entraîner une sanction Watchdog ou modération).
  - **À utiliser à vos propres risques sur Hypixel.** Si vous souhaitez rester strictement conforme au règlement Hypixel, désactivez `pvp_freelook` dans le menu `RSHIFT` ou dans le launcher avant de jouer sur Hypixel.
- **Note documentaire :** `README.md` et `docs/hypixel-modules-compatibility.md` sont alignés sur la version `v1.0.19` (168/168 modules actifs sans blocage client, avertissement explicite « À vos risques sur Hypixel » pour `pvp_freelook`).

### 2.3 `pvp_snaplook` (Snaplook / Vue arrière)

- **Statut :** **Autorisé / Sans blocage** (`ClientEventBridge.java:866-878`, `OFF` par défaut, touche `V`).
- **Raison :** simple raccourci de maintien qui bascule temporairement `mc.gameSettings.thirdPersonView = 2` tant que la touche est pressée, puis restaure immédiatement la vue précédente au relâchement (`restoreSnaplookState`).
- **Impact exact :** strict équivalent de la touche `F5` vanilla de Minecraft (aucune caméra libre découplée de l'orientation du joueur, aucun paquet altéré).

### 2.4 `hyp_autogg` (AutoGG)

- **Statut :** **Spécifique Hypixel (OFF par défaut)** (`MixinGuiNewChat.java:540-552`, `ClientEventBridge.java:364-420,962-972`).
- **Déclenchement strict :**
  - Ne s'active **que** sur `hypixel.net` / `*.hypixel.net` (vérification double : à la réception de la bannière dans `MixinGuiNewChat` ET au moment effectif de l'envoi dans `ClientEventBridge.onClientTick`).
  - Exige une **bannière système authentique de fin de partie** (`winner:`, `winners:`, `winner -`, `winners -`, `1st killer -`, `1st place -`, `winning team -`, `reward summary`), en excluant tout message issu d'un joueur (`<...>`, `from `, `to `, `party >`, `guild >`, `officer >`, `co-op >`, `[shout]`, `[team]`, `[party]`, `[guild]`, `[spectator]`, `»`, ` > `, `: `).
  - Respecte le délai configurable `delay_s` (`0.5` à `3.0 s`, défaut `1.2 s`), envoie `/ac <phrase>` (`gg`, `gf` ou `Good Game`), applique un cooldown anti-doublon de `8 s`, et vide la file en attente en cas de déconnexion ou changement de monde.

### 2.5 `hyp_chat_tabs` (Onglets Chat Hypixel — All / Team / Party)

- **Statut :** **Adapté automatiquement sur Hypixel (ON par défaut)** (`HypixelChatTabsHelper.java:137-155,210,383-408`, `MixinGuiChat.java`, `MixinGuiNewChat.java:554-578`).
- **Comportement exact :**
  - Affiche trois onglets cliquables (`ALL`, `TEAM`, `PARTY`) avec compteurs de messages non lus (max `99`) au-dessus de la barre de chat et changement rapide au clavier (`Ctrl+Tab` / `Ctrl+Shift+Tab`).
  - Sur Hypixel, détecte automatiquement l'entrée dans une partie d'équipe sur les préfixes `[TEAM]` / `[SHOUT]` (et réinitialise `teamGameDetected` sur `joined the lobby!`, `a rejoint le lobby !`, `sending you to mini`, `sending you to lobby`, `welcome to hypixel` ou changement de serveur).
  - Avec `auto_prefix` activé (défaut `ON`), route automatiquement les messages non-commandes (les messages commençant par `/` ne sont jamais altérés) :
    - `PARTY` → `/pc <message>`
    - `TEAM` → `/ac <message>` (sur Hypixel, `/tc` n'existant pas, `/ac` écrit dans le chat d'équipe en jeu d'équipe même après `/chat p`)
    - `ALL` → `/shout <message>` en partie d'équipe détectée, sinon `/ac <message>` en lobby
  - Avec `filter_chat` activé (défaut `ON`), filtre localement l'affichage des lignes de chat par canal tout en conservant l'historique complet dans `chatLines`.

### 2.6 `vis_tnt_timer` (TNT Timer)

- **Statut :** **Adapté automatiquement BedWars Hypixel (ON par défaut)** (`TntTimerRenderer.java:106-127,385-410`).
- **Comportement exact :**
  - En mode `Auto` (`fuse_mode = 0`, défaut), inspecte le titre du scoreboard latéral (mis en cache `1 s`) à la recherche de `BED WARS` ou `BEDWARS`.
  - Si BedWars est détecté (et `fuseTicks + ticksExisted >= 68`), calibre automatiquement le compte à rebours à **52 ticks (`2.60 s`)** au lieu des **80 ticks (`4.00 s`)** Vanilla / SkyWars.
  - Les modes manuels `Vanilla 4s` (`1`) et `BedWars 2.6s` (`2`) restent sélectionnables. Rendu purement local (interpolation `partialTicks`, couleur dynamique vert → jaune → orange → rouge).

### 2.7 Synthèse des 12 modules dédiés Hypixel (`hyp_*`)

| ID | Défaut | Rôle exact sur Hypixel & implémentation |
| :--- | :---: | :--- |
| `hyp_chat_pro` | **ON** | Fond de chat transparent optionnel, horodatage local `[HH:mm]` et ombre du texte (`MixinGuiNewChat.java`). |
| `hyp_chat_tabs` | **ON** | Onglets `ALL`/`TEAM`/`PARTY`, filtrage local et routage `/pc`, `/ac`, `/shout` (`HypixelChatTabsHelper.java`, `MixinGuiChat.java`, `MixinGuiNewChat.java`). |
| `hyp_autogg` | OFF | Envoi différé `/ac gg|gf|Good Game` restreint à `*.hypixel.net` sur bannière système authentique (`MixinGuiNewChat.java`, `ClientEventBridge.java`). |
| `hyp_nick_hider` | OFF | Remplace localement votre pseudo par un alias (`MashPlayer`, `You`/`Vous`, `Mash`, `Player`/`Joueur`) dans les textes rendus (chat, Tab, scoreboard, HUD, Target HUD) via `FastFontCaches.applyNickHider` — aucun paquet envoyé. |
| `hyp_levelhead_tab` | **ON** | Seuil vert de coloration du ping numérique dans la Tablist (`good_ms`, défaut `55 ms`, `MixinGuiPlayerTabOverlay.java:828-840`). |
| `hyp_uhc_overlay` | OFF | Agrandit localement l'échelle visuelle (`1.05x–1.80x`, défaut `1.35x`) des pommes d'or, lingots d'or et pépites d'or au sol (`MixinRenderEntityItem.java:44-61`). |
| `hyp_compact_join_leave` | OFF | Masque localement les annonces d'entrée en lobby (`joined the lobby!`, `a rejoint le lobby !`, `>>> ...!`, `[+] ...`) tout en préservant amis/groupe/guilde si `keep_friends=true` (`MixinGuiNewChat.java:507-525`). |
| `hyp_mystery_dust_mute` | OFF | Atténue le volume des effets `fireworks.*` en lobby (`vol`, défaut `25 %`, `LowLatencyAudioConfigurator.java:558-560`). |
| `hyp_hide_lobby_npcs_tags` | **ON** | Coupe l'affichage des hologrammes `EntityArmorStand` et étiquettes PNJ de lobby (UUID v2) au-delà de `max_dist` (défaut `24 m`, `FastNametagRenderer.java:193-210`). |
| `hyp_tablist_ping_sort_col` | **ON** | Définit le seuil rouge de latence dans la Tablist (`red_ms`, défaut `150 ms`, `MixinGuiPlayerTabOverlay.java:828-840`). |
| `hyp_guild_motd_clean` | OFF | Fusionne les séparateurs horizontaux et lignes vides consécutifs dans le chat à la connexion (`MixinGuiNewChat.java:490-505`). |
| `hyp_gg_filter` | **ON** | Regroupe/filtre localement les messages courts répétés `gg`/`gf`/`wp`/`glhf` dans une fenêtre de `window_s` (défaut `4 s`, `MixinGuiNewChat.java:528-538`). |

### 2.8 Garanties complémentaires Watchdog & Screenshare

- **Toggle Sneak sécurisé (`pvp_toggle_sprint`)** : le sous-réglage `sneak_on` est `OFF` par défaut et se désactive automatiquement dès l'ouverture d'un inventaire/GUI (`ClientEventBridge.java:494`) ou en vol (`ClientEventBridge.java:1018`) — aucun maintien de *sneak* en inventaire susceptible d'alerter Watchdog.
- **Animations 1.7 100 % visuelles (`pvp_old_animations`)** : le swing visuel en *block-hit* / minage n'envoie aucun paquet `C0APacketAnimation` supplémentaire (`ClientEventBridge.java:902-907`).
- **Estimation du ping réel (`RealPingEstimator.java`)** : utilisée par `hud_ping` et `vis_tab_list` uniquement si le serveur renvoie un ping Tab `<= 1 ms` ; effectue au maximum une requête standard Minecraft 1.8.9 *Server List Ping* toutes les `7 s` (backoff `25 s` après 3 échecs), entièrement passive vis-à-vis de la session de jeu.
- **Lecture passive des métadonnées (`hud_target_hud`, `hud_reach`, `hud_tps`)** : affichent uniquement des données déjà reçues par le client vanilla (`mc.objectMouseOver`, `AttackEntityEvent`, `getTotalWorldTime()`) ; sur Hypixel, si un mini-jeu masque la vie réelle des adversaires côté serveur, `hud_target_hud` n'affiche que la valeur transmise par le serveur.
- **Note Backend Vulkan Bêta (`Mesa3D Zink`)** : le mode Vulkan est un backend graphique (et non un module). Il n'affecte pas Watchdog, mais utilise une redirection DLL locale (`javaw.exe.local`) et un patch IAT (`VulkanBackendHelper.java`) pouvant déclencher des faux positifs sur des contrôles *screenshare* PvP stricts ; privilégier le mode OpenGL standard (`1.8.9 PureFPS`) dans ce contexte (`README.md:63`).

### 2.9 Fonctionnalités explicitement absentes de MashClient

Pour éviter toute ambiguïté auprès des joueurs Hypixel :

- **Zéro AutoText / macros clavier génériques :** aucun module d'envoi automatisé de commandes ou messages arbitraires par raccourci clavier n'existe dans MashClient (seul `hyp_autogg`, `OFF` par défaut, envoie `gg`/`gf`/`Good Game` sur bannière système de fin de partie Hypixel).
- **Zéro Hypixel ModAPI / Lunar Apollo / Badlion Client API :** aucun canal réseau propriétaire (`hypixel:*`, `apollo:*`, `badlion:*`) n'est implémenté ; toutes les adaptations reposent sur `ServerData.serverIP` et la lecture passive du chat/scoreboard.
- **Zéro module de triche ou d'automatisation gameplay :** aucun KillAura, modification de portée (*Reach hack*), Velocity/AntiKB, Autoclicker, FastPlace, Scaffold, InventoryWalk, AutoArmor, AutoTool, X-Ray, ESP, Tracers, Radar d'entités ou Minimap.
- **Zéro module placebo :** les 38 anciens modules non implémentés ont été supprimés du projet ; 100 % des 168 modules listés ci-dessous sont réellement câblés.

---

## 3. Inventaire Complet des 168/168 Modules MashClient

### 3.1 HUD (`hud_*` — 66 modules)

Tous les 66 widgets HUD sont rendus localement via `MashHudRenderer.java` (mises en cache 4 Hz et FBO `HudCache`). Ils n'envoient aucun paquet de gameplay et sont **100 % autorisés sur Hypixel**.

| # | ID | Nom (EN / FR) | Défaut (ON/OFF) | Statut Hypixel | Notes / Impact |
| :-: | :--- | :--- | :-: | :--- | :--- |
| 1 | `hud_watermark` | Watermark / Badge Client | **ON** | Autorisé | Badge texte client purement cosmétique en coin d'écran. |
| 2 | `hud_fps` | FPS Counter / FPS | **ON** | Autorisé | Compteur FPS temps réel 100 % local. |
| 3 | `hud_cps` | CPS Counter / CPS | **ON** | Autorisé | Compteur local de clics gauche/droit (`CpsTracker`), zéro automatisation de clic. |
| 4 | `hud_ping` | Ping Display / Ping | **ON** | Autorisé | Latence Tablist ; utilise la sonde SLP Watchdog-safe (`RealPingEstimator`, <= 1 req/7 s) si ping Tab <= 1 ms. |
| 5 | `hud_sprint` | Toggle Sprint HUD / État du sprint | **ON** | Autorisé | Indicateur visuel local de l'état de `pvp_toggle_sprint`. |
| 6 | `hud_keystrokes` | Keystrokes / Keystrokes | OFF | Autorisé | Affiche les touches ZQSD/WASD, clics et barre espace pressés localement. |
| 7 | `hud_armor` | Armor Status / Armure | **ON** | Autorisé | Lit uniquement votre propre équipement équipé et sa durabilité. |
| 8 | `hud_potions` | Potion Effects / Effets actifs | OFF | Autorisé | Affiche vos propres effets de potion actifs (équivalent inventaire vanilla). |
| 9 | `hud_coords` | Coordinates / Coordonnées | OFF | Autorisé | Affiche vos coordonnées locales X, Y, Z (équivalent écran F3). |
| 10 | `hud_direction` | Direction HUD / Boussole | OFF | Autorisé | Affiche votre cap cardinal et angle yaw (équivalent F3). |
| 11 | `hud_reach` | Reach Display / Portée (Reach) | OFF | Autorisé | Mesure passive locale de la distance du dernier coup porté (`AttackEntityEvent`), ne modifie jamais la portée. |
| 12 | `hud_combo` | Combo Counter / Combo | OFF | Autorisé | Compte localement les coups consécutifs portés avant de subir des dégâts. |
| 13 | `hud_speed` | Speedometer / Vitesse | OFF | Autorisé | Calcule votre vitesse de déplacement locale (m/s, km/h ou blocs/tick). |
| 14 | `hud_clock` | Clock / Heure système | OFF | Autorisé | Affiche l'horloge locale du PC. |
| 15 | `hud_game_time` | Game Time / Heure du monde | OFF | Autorisé | Affiche l'heure du cycle jour/nuit de la carte locale. |
| 16 | `hud_memory` | Memory Usage / Mémoire RAM | OFF | Autorisé | Affiche l'utilisation mémoire JVM (équivalent F3). |
| 17 | `hud_frametime` | Frametime / Frametime | OFF | Autorisé | Mesure locale du temps de rendu par image en ms. |
| 18 | `hud_fps_graph` | FPS Graph / Courbe FPS | OFF | Autorisé | Graphique local de l'historique des FPS. |
| 19 | `hud_cps_graph` | CPS Graph / Courbe CPS | OFF | Autorisé | Graphique local de votre cadence de clic. |
| 20 | `hud_server_ip` | Server Address / Serveur | OFF | Autorisé | Affiche `ServerData.serverIP` (masque les IP numériques si `wld_discord_status_fmt` est actif). |
| 21 | `hud_tps` | Server TPS / TPS Serveur | OFF | Autorisé | Estimation passive via `World.getTotalWorldTime()`, zéro paquet envoyé. |
| 22 | `hud_pack_display` | Pack Display / Pack actif | OFF | Autorisé | Affiche le nom du Resource Pack actif localement. |
| 23 | `hud_biome` | Biome Display / Biome | OFF | Autorisé | Affiche le biome de votre position (équivalent F3). |
| 24 | `hud_held_item` | Held Item / Objet tenu | OFF | Autorisé | Affiche l'icône, le nom et la durabilité de votre objet en main. |
| 25 | `hud_arrow_count` | Arrow Counter / Flèches | OFF | Autorisé | Compte les flèches dans votre propre inventaire. |
| 26 | `hud_pot_count` | Potion Counter / Potions de soin | OFF | Autorisé | Compte vos potions Splash Instant Heal en inventaire. |
| 27 | `hud_gapple_count` | Golden Apple Counter / Pommes d'or | OFF | Autorisé | Compte vos pommes dorées en inventaire. |
| 28 | `hud_pearl_count` | Ender Pearl Counter / Ender Pearls | OFF | Autorisé | Compte vos Ender Pearls en inventaire. |
| 29 | `hud_soup_count` | Soup Counter / Soupes | OFF | Autorisé | Compte vos soupes de champignons en inventaire. |
| 30 | `hud_totem_block` | Block Counter / Blocs | OFF | Autorisé | Compte le total des blocs posables dans votre inventaire (laine, etc.). |
| 31 | `hud_fireball_count` | Fireball & TNT Counter / Fireballs & TNT | OFF | Autorisé | Compte vos fireballs et TNT en inventaire (utile en BedWars). |
| 32 | `hud_bw_resources` | BedWars Resources / Ressources BedWars | OFF | Autorisé | Compte votre fer, or, diamant et émeraude en inventaire (lecture 100 % locale). |
| 33 | `hud_session_timer` | Session Timer / Session | OFF | Autorisé | Chronomètre local depuis le lancement du client. |
| 34 | `hud_stopwatch` | Stopwatch / Chronomètre | OFF | Autorisé | Chronomètre manuel local (touches `P` démarrage/pause, `O` reset). |
| 35 | `hud_pitch_yaw` | Pitch & Yaw / Angles caméra | OFF | Autorisé | Affiche vos angles caméra Yaw/Pitch (équivalent F3). |
| 36 | `hud_light_level` | Light Level / Luminosité | OFF | Autorisé | Niveau de lumière du bloc courant (équivalent F3). |
| 37 | `hud_saturation` | Saturation / Saturation | OFF | Autorisé | Affiche la valeur locale de saturation de `EntityPlayerSP`. |
| 38 | `hud_absorption` | Absorption / Absorption | OFF | Autorisé | Affiche vos demi-cœurs d'absorption actifs. |
| 39 | `hud_xp_info` | XP Progress / Niveau XP | OFF | Autorisé | Affiche votre niveau et pourcentage d'XP local. |
| 40 | `hud_day_counter` | Day Counter / Jour | OFF | Autorisé | Nombre de jours écoulés dans le monde (équivalent F3). |
| 41 | `hud_chunk_coords` | Chunk Coordinates / Position chunk | OFF | Autorisé | Indices de chunk et coordonnées locales (équivalent F3). |
| 42 | `hud_entity_count` | Entity Counter / Entités visibles | OFF | Autorisé | Compteur local d'entités rendues/ignorées (équivalent F3). |
| 43 | `hud_vbo_stats` | GPU MultiDraw Stats / Régions GPU | OFF | Autorisé | Télémétrie locale des lots GPU MultiDraw. |
| 44 | `hud_cps_ratio` | Click Ratio / Ratio G/D | OFF | Autorisé | Ratio local entre vos clics gauche et droit. |
| 45 | `hud_hit_counter` | Hit Counter / Coups portés | OFF | Autorisé | Total local des coups portés durant la session. |
| 46 | `hud_damage_taken` | Last Damage Taken / Dernier dégât | OFF | Autorisé | Dernière perte de PV subie par votre joueur. |
| 47 | `hud_target_hud` | Target HUD / Cible | OFF | Autorisé | Affiche le nom, la vie et la distance de la cible visée/frappée (3.5 s, exclut ArmorStands) uniquement d'après les données déjà synchronisées par le serveur. |
| 48 | `hud_mouse_stroker` | Mouse Strokes / Mouvement souris | OFF | Autorisé | Visualise localement le déplacement relatif de la souris. |
| 49 | `hud_wasd_mini` | Mini Keystrokes / Touches compactes | OFF | Autorisé | Indicateur compact local des touches directionnelles. |
| 50 | `hud_sneak_badge` | Sneak Indicator / Accroupi | OFF | Autorisé | Indicateur visuel local de l'état Sneak. |
| 51 | `hud_fly_speed` | Fly Speed / Vitesse de vol | OFF | Autorisé | Affiche localement `capabilities.getFlySpeed()` (créatif/lobby/spectateur). |
| 52 | `hud_ping_graph` | Ping Graph / Courbe Ping | OFF | Autorisé | Historique graphique local de votre latence. |
| 53 | `hud_packet_rate` | Client Tick Rate / Cadence client | OFF | Autorisé | Mesure locale des 20 ticks client par seconde (`ClientEventBridge.getMeasuredClientTps`). |
| 54 | `hud_weather_badge` | Weather Display / Météo | OFF | Autorisé | Affiche l'état météo courant de la carte. |
| 55 | `hud_moon_phase` | Moon Phase / Phase lunaire | OFF | Autorisé | Affiche la phase lunaire du monde courant. |
| 56 | `hud_durability_helmet` | Helmet Durability / Casque | OFF | Autorisé | Durabilité restante de votre casque. |
| 57 | `hud_durability_chest` | Chestplate Durability / Plastron | OFF | Autorisé | Durabilité restante de votre plastron. |
| 58 | `hud_durability_legs` | Leggings Durability / Jambières | OFF | Autorisé | Durabilité restante de vos jambières. |
| 59 | `hud_durability_boots` | Boots Durability / Bottes | OFF | Autorisé | Durabilité restante de vos bottes. |
| 60 | `hud_weapon_dura` | Weapon Durability / Arme | OFF | Autorisé | Durabilité de l'arme/outil tenu en main. |
| 61 | `hud_hotbar_mirror` | Hotbar Mirror / Barre rapide | OFF | Autorisé | Miroir visuel repositionnable de vos 9 slots de hotbar. |
| 62 | `hud_inventory_grid` | Inventory HUD / Inventaire (9x3) | OFF | Autorisé | Aperçu visuel local de vos 27 cases d'inventaire (aucune interaction directe). |
| 63 | `hud_pearl_cooldown` | Ender Pearl Cooldown / Délai Ender Pearl | OFF | Autorisé | Décompte visuel local configurable après un lancer d'Ender Pearl. |
| 64 | `hud_gapple_cooldown` | Golden Apple Cooldown / Régénération Pomme | OFF | Autorisé | Décompte visuel local configurable après consommation d'une pomme d'or. |
| 65 | `hud_custom_label` | Custom Text / Texte libre | OFF | Autorisé | Étiquette texte locale prédéfinie à l'écran. |
| 66 | `hud_music` | Music / Musique | OFF | Autorisé | Affiche titre, artiste, barre de progression et paroles synchronisées (Spotify / Apple Music) via le pont local `cache/now_playing.json` (100 % client-side). |

### 3.2 PVP (`pvp_*` — 22 modules)

| # | ID | Nom (EN / FR) | Défaut (ON/OFF) | Statut Hypixel | Notes / Impact |
| :-: | :--- | :--- | :-: | :--- | :--- |
| 1 | `pvp_crosshair` | Custom Crosshair / Réticule | OFF | Autorisé | Viseur personnalisé local (forme, couleur, surbrillance sur entité visée via `objectMouseOver`). |
| 2 | `pvp_fov` | FOV Changer / Champ de vision (FOV) | OFF | Autorisé | Réglage purement visuel du FOV local (base, Speed I/II, sprint, arc, vol, anti-slowness). |
| 3 | `pvp_zoom` | Zoom / Zoom | **ON** | Autorisé | Zoom optique local (touche `C` + molette optionnelle, équivalent OptiFine Zoom). |
| 4 | `pvp_toggle_sprint` | Toggle Sprint / Toggle Sprint | **ON** | Autorisé | Toggle Sprint standard (équivalent 1.15+) ; Toggle Sneak (`sneak_on`) est `OFF` par défaut et se coupe automatiquement en GUI/inventaire et en vol (`ClientEventBridge.java:494,1018`). |
| 5 | `pvp_hit_color` | Hit Color / Couleur de coup | OFF | Autorisé | Personnalise la teinte de flash de dégâts sur entités/armures (`MixinRendererLivingEntity`, `MixinLayerArmorBase`). |
| 6 | `pvp_low_fire` | Low Fire / Feu bas | **ON** | Autorisé | Abaisse l'overlay de feu en 1re personne (cosmétique, équivalent Resource Pack Low Fire). |
| 7 | `pvp_no_hurtcam` | No Hurt Cam / HurtCam | OFF | Autorisé | Réduit ou annule l'inclinaison visuelle caméra aux dégâts (`MixinEntityRenderer`). |
| 8 | `pvp_viewmodel` | Item Viewmodel / Position en main | OFF | Autorisé | Décalage XYZ et échelle locale de l'objet tenu en 1re personne. |
| 9 | `pvp_old_animations` | 1.7 Visuals / Animations 1.7 | **ON** | Autorisé | Animations visuelles 1.7 (block-hit, arc, nourriture) 100 % locales, zéro paquet `C0APacketAnimation` supplémentaire. |
| 10 | `pvp_hitbox` | Hitboxes / Hitboxes | OFF | Autorisé | Personnalise l'apparence des boîtes `F3+B` déjà natives dans Minecraft (`ComfortModules.renderHitbox`), sans jamais agrandir les collisions. |
| 11 | `pvp_particles_mult` | Particle Multiplier / Particules de coup | OFF | Autorisé | Multiplie localement les particules Crit/Sharpness à l'impact (`ClientEventBridge.spawnExtraHitParticles`). |
| 12 | `pvp_freelook` | Freelook / Freelook | **ON** | **Débloqué — À vos risques sur Hypixel** | **Actif et non bloqué par le client sur tous les serveurs, y compris Hypixel** (touche `LALT` / `AltGr`, modes Hold & Toggle, `ClientEventBridge.java:814-863`). **Attention :** interdit par le règlement Hypixel depuis août 2021 — à utiliser à vos propres risques sur `hypixel.net` / `*.hypixel.net` (désactivable dans `RSHIFT` / launcher). |
| 13 | `pvp_snaplook` | Snaplook / Vue arrière | OFF | Autorisé | Maintien de `thirdPersonView = 2` (touche `V`, `ClientEventBridge.java:866-878`), strict équivalent F5 vanilla, aucune caméra découplée. |
| 14 | `pvp_bow_charge_tint` | Bow Charge / Jauge d'arc | **ON** | Autorisé | Jauge visuelle locale de tension d'arc sous le viseur. |
| 15 | `pvp_damage_tint` | Damage Tint / Alerte PV bas | OFF | Autorisé | Vignette rouge locale lorsque votre vie passe sous le seuil configuré. |
| 16 | `pvp_minimal_bobbing` | Minimal View Bobbing / Mouvement de marche réduit | **ON** | Autorisé | Stabilise le tremblement caméra en marche tout en gardant le balancement du bras. |
| 17 | `pvp_sound_hit_confirm` | Hit Sound Pitch / Son d'impact | OFF | Autorisé | Ajuste localement le pitch des sons de coup (`LowLatencyAudioConfigurator.computeModulePitchScale`). |
| 18 | `pvp_cursor_lock_fix` | Raw Mouse Fix / Recentrage souris | **ON** | Autorisé | Purge `Mouse.getDX()/getDY()` à la reprise de focus pour éviter les sauts caméra en sortie d'inventaire (`MixinMinecraft.java:332`). |
| 19 | `pvp_sprint_particles` | Hide Sprint Particles / Masquer particules de course | OFF | Autorisé | Cache localement vos propres particules de pas en 1re personne. |
| 20 | `pvp_bow_trajectory_fov` | Bow Aim Stabilizer / Sensibilité à l'arc | **ON** | Autorisé | Adoucit localement la sensibilité souris lorsque vous bandez un arc. |
| 21 | `pvp_clean_water_overlay` | Clear Water / Eau claire | **ON** | Autorisé | Allège l'opacité du filtre visuel sous-marin. |
| 22 | `pvp_clean_pumpkin` | Clear Pumpkin / Masque citrouille | **ON** | Autorisé | Réduit ou masque l'overlay de citrouille équipée (équivalent Resource Pack). |

### 3.3 VISUAL (`vis_*` — 24 modules)

| # | ID | Nom (EN / FR) | Défaut (ON/OFF) | Statut Hypixel | Notes / Impact |
| :-: | :--- | :--- | :-: | :--- | :--- |
| 1 | `vis_fullbright` | Fullbright / Fullbright | **ON** | Autorisé | Luminosité maximale locale (équivalent `gamma` élevé dans `options.txt`, toléré sur Hypixel). |
| 2 | `vis_block_overlay` | Block Outline / Contour de bloc | OFF | Autorisé | Personnalise la bordure et le remplissage du bloc visé (`ComfortModules.onBlockHighlight`). |
| 3 | `vis_time_changer` | Time Changer / Heure client | OFF | Autorisé | Fixe l'heure du ciel uniquement côté client (`MixinWorld`). |
| 4 | `vis_weather_changer` | Weather Changer / Météo client | OFF | Autorisé | Contrôle localement l'affichage de la pluie/orage. |
| 5 | `vis_nametags` | Nametags / Pseudos (Nametags) | **ON** | Autorisé | Affiche votre propre pseudo en F5 et règle fond/ombre des étiquettes (`FastNametagRenderer`). |
| 6 | `vis_scoreboard` | Scoreboard / Scoreboard | **ON** | Autorisé | Masque les chiffres rouges, ajuste l'offset Y ou masque la sidebar (`FastScoreboardRenderer`). |
| 7 | `vis_bossbar` | Bossbar / Barre de boss | **ON** | Autorisé | Redimensionne ou masque la barre de boss (`ComfortModules`). |
| 8 | `vis_tab_list` | Tab Editor / Liste Tab | **ON** | Autorisé | Ping numérique en ms et option d'en-tête/pied de page dans la Tablist (`MixinGuiPlayerTabOverlay`). |
| 9 | `vis_tnt_timer` | TNT Timer / TNT Timer | **ON** | **Adapté Hypixel** | Compte à rebours visuel au-dessus des TNT amorcées ; détecte automatiquement Hypixel BedWars via scoreboard (`2.60 s` / 52 ticks vs `4.00 s` / 80 ticks vanilla, `TntTimerRenderer.java:106-127,385-410`). |
| 10 | `vis_item_physics` | Item Physics / Objets au sol | **ON** | Autorisé | Ajuste localement la vitesse de rotation des objets au sol (`MixinRenderEntityItem`). |
| 11 | `vis_inv_shift_fix` | Centered Inventory / Inventaire centré | **ON** | Autorisé | Empêche les effets de potion de décaler l'écran d'inventaire (`MixinGuiContainer`). |
| 12 | `vis_sky_color` | Custom Sky / Couleur du ciel | OFF | Autorisé | Personnalise la teinte locale du zénith (`SkyColorCache`). |
| 13 | `vis_fog_customizer` | Fog Customizer / Brouillard | **ON** | Autorisé | Ajuste ou supprime le brouillard de distance côté client (`MixinEntityRenderer`). |
| 14 | `vis_vignette_ctrl` | No Vignette / Sans vignette | **ON** | Autorisé | Désactive l'assombrissement des coins d'écran (garde l'alerte WorldBorder si souhaité). |
| 15 | `vis_titles_scale` | Titles / Taille des titres | **ON** | Autorisé | Réduit localement la taille des titres centraux envoyés par le serveur. |
| 16 | `vis_crosshair_f3` | F3 Crosshair / Axes F3 réduits | **ON** | Autorisé | Réduit la taille du repère XYZ en vue debug F3. |
| 17 | `vis_rain_splash` | Minimal Rain / Pluie allégée | **ON** | Autorisé | Réduit la densité visuelle des gouttes de pluie au sol. |
| 18 | `vis_cloud_height` | Cloud Height / Hauteur des nuages | OFF | Autorisé | Rehausse localement la couche des nuages (`MixinWorldProvider`). |
| 19 | `vis_cape_physics` | Smooth Capes / Portée des capes | **ON** | Autorisé | Limite la distance de rendu des capes joueurs (`MixinLayerCape`). |
| 20 | `vis_armor_glint_toggle` | Distant Armor Readability / Reflet d'armure limité | **ON** | Autorisé | Coupe le reflet d'enchantement des armures distantes pour mieux lire les couleurs d'équipe (`MixinLayerArmorBase`). |
| 21 | `vis_bed_hide_plates` | Smart Sign Text / Portée des panneaux | **ON** | Autorisé | Limite la distance de rendu du texte des pancartes (`MixinTileEntitySignRenderer`). |
| 22 | `vis_fireworks_ctrl` | Firework Limiter / Feux d'artifice limités | **ON** | Autorisé | Plafonne les particules de feux d'artifice de victoire/lobby (`MixinEffectRenderer`). |
| 23 | `vis_gui_font_hd` | Smooth Font / Police lissée | **ON** | Autorisé | Police vectorielle lissée sur le HUD et les menus MashClient. |
| 24 | `vis_custom_pointer` | Custom Mouse Pointer / Pointeur personnalisé | OFF | Autorisé | Remplace optionnellement le curseur dans les menus uniquement (`MenuCursorRenderer`). |

### 3.4 HYPIXEL (`hyp_*` — 12 modules)

| # | ID | Nom (EN / FR) | Défaut (ON/OFF) | Statut Hypixel | Notes / Impact |
| :-: | :--- | :--- | :-: | :--- | :--- |
| 1 | `hyp_chat_pro` | Chat / Chat | **ON** | Dédié Hypixel (Autorisé) | Fond de chat transparent optionnel, horodatage `[HH:mm]` et ombre de texte (`MixinGuiNewChat`). |
| 2 | `hyp_chat_tabs` | Chat Channel Tabs (All/Team/Party) / Onglets Chat (All/Team/Party) | **ON** | **Adapté Hypixel** | Onglets `ALL`/`TEAM`/`PARTY`, filtrage par canal et routage auto `/pc`, `/ac`, `/shout` sur Hypixel selon lobby/jeu d'équipe (`HypixelChatTabsHelper.java:137-155,383-408`). |
| 3 | `hyp_autogg` | AutoGG / Auto GG | OFF | **Spécifique Hypixel** | OFF par défaut ; actif uniquement sur `*.hypixel.net` sur bannière système authentique, envoi `/ac gg|gf|Good Game` après `delay_s` (`0.5–3.0 s`, défaut `1.2 s`, `MixinGuiNewChat.java:540-552`). |
| 4 | `hyp_nick_hider` | Nick Hider / Nick Hider | OFF | Dédié Hypixel (Autorisé) | Masque votre pseudo localement (mode streamer) dans le rendu texte, chat, Tablist, scoreboard et Target HUD (`FastFontCaches`). |
| 5 | `hyp_levelhead_tab` | LevelHead / Ping Color / Couleur Ping Tab | **ON** | Dédié Hypixel (Autorisé) | Colore les pings numériques dans la Tablist selon le seuil `good_ms` (défaut `55 ms`, `MixinGuiPlayerTabOverlay`). |
| 6 | `hyp_uhc_overlay` | UHC Overlay / UHC Overlay | OFF | Dédié Hypixel (Autorisé) | Agrandit visuellement (`1.35x` défaut) les pommes d'or, lingots et pépites d'or au sol (`MixinRenderEntityItem`). |
| 7 | `hyp_compact_join_leave` | Lobby Spam Filter / Filtre connexions lobby | OFF | Dédié Hypixel (Autorisé) | Filtre localement les annonces d'entrée en lobby tout en gardant amis, groupe et guilde (`keep_friends=true`, `MixinGuiNewChat.java:507-525`). |
| 8 | `hyp_mystery_dust_mute` | Quiet Lobby / Sons de lobby réduits | OFF | Dédié Hypixel (Autorisé) | Réduit le volume des effets `fireworks.*` dans les lobbys (`LowLatencyAudioConfigurator.java:558-560`). |
| 9 | `hyp_hide_lobby_npcs_tags` | Hologram Culling / Portée hologrammes | **ON** | Dédié Hypixel (Autorisé) | Limite la distance d'affichage des hologrammes `ArmorStand` et PNJ de lobby (UUID v2, défaut `24 m`, `FastNametagRenderer.java:193-210`). |
| 10 | `hyp_tablist_ping_sort_col` | Ping Thresholds / Seuil ping élevé | **ON** | Dédié Hypixel (Autorisé) | Configure le seuil rouge (`red_ms`, défaut `150 ms`) pour le ping numérique dans la Tablist (`MixinGuiPlayerTabOverlay`). |
| 11 | `hyp_guild_motd_clean` | Clean MOTD / Messages d'accueil compacts | OFF | Dédié Hypixel (Autorisé) | Fusionne localement les lignes vides et séparateurs répétés des bannières de connexion/guilde (`MixinGuiNewChat.java:490-505`). |
| 12 | `hyp_gg_filter` | Compact Chat / Regrouper les GG | **ON** | Dédié Hypixel (Autorisé) | Anti-flood local des messages courts `gg`/`gf`/`wp` dans une fenêtre configurable (`4 s` défaut, `MixinGuiNewChat.java:528-538`). |

### 3.5 WORLD (`wld_*` — 16 modules)

| # | ID | Nom (EN / FR) | Défaut (ON/OFF) | Statut Hypixel | Notes / Impact |
| :-: | :--- | :--- | :-: | :--- | :--- |
| 1 | `wld_borderless` | Borderless Fullscreen / Plein écran sans bordure | **ON** | Autorisé | Gestion fenêtre Win32 (`F11` sans écran noir, option `+1 px` DWM). |
| 2 | `wld_mute_unfocused` | Mute Unfocused / Muet en arrière-plan | OFF | Autorisé | Atténue ou coupe le volume audio quand la fenêtre est hors focus. |
| 3 | `wld_async_screenshots` | Async Screenshots / Captures F2 asynchrones | **ON** | Autorisé | Encode les captures `F2` sur thread secondaire sans lag. |
| 4 | `wld_sound_limiter` | Sound Limiter / Limite de sons simultanés | **ON** | Autorisé | Plafonne les occurrences d'un même son par tick (explosions TNT/Fireballs, `LowLatencyAudioConfigurator`). |
| 5 | `wld_footstep_vol` | Footstep Clarity / Volume des pas | **ON** | Autorisé | Ajuste le volume relatif des bruits de pas dans la plage `50–100 %` (atténuation/équilibre local, jamais > 100 %). |
| 6 | `wld_portal_sound_mute` | Quiet Portals / Volume des portails | OFF | Autorisé | Réduit localement le volume ambiant des portails du Nether. |
| 7 | `wld_wither_dragon_mute` | Boss Sound Limiter / Sons de boss réduits | **ON** | Autorisé | Atténue localement les rugissements du Wither et de l'Ender Dragon. |
| 8 | `wld_f3_enhancer` | Enhanced F3 / Infos GPU dans F3 | **ON** | Autorisé | Ajoute les métriques locales GPU/culling/frametime dans l'écran F3. |
| 9 | `wld_waypoints_local` | Death Coordinates / Coordonnées de mort | **ON** | Autorisé | Affiche dans votre chat local les coordonnées XYZ à l'ouverture de l'écran de mort (`ComfortModules.onDeathScreen`). |
| 10 | `wld_chunk_borders` | Chunk Borders / Bordures de chunks | OFF | Autorisé | Grille visuelle locale 16×16 des chunks (équivalent natif `F3+G` en 1.10+, `ComfortModules.onRenderWorldLast`). |
| 11 | `wld_disconnect_confirm` | Disconnect Confirm / Confirmation déconnexion | OFF | Autorisé | Demande un double clic (fenêtre 4 s) sur « Déconnexion » dans le menu Échap (`ComfortModules.onPauseMenuButton`). |
| 12 | `wld_server_reconnect` | Auto Reconnect / Bouton Reconnecter | **ON** | Autorisé | Ajoute un bouton manuel « Reconnecter » sur l'écran `GuiDisconnected` (aucune reconnexion automatique non sollicitée). |
| 13 | `wld_memory_cleaner` | Memory Cleaner / Vider les caches | **ON** | Autorisé | Purge prudente des caches locaux (têtes, cartes, ciel) en cas de forte pression RAM (`ClientEventBridge.runMemoryCleanerCheck`). |
| 14 | `wld_custom_main_menu` | MashClient Main Menu / Menu principal MashClient | **ON** | Autorisé | Menu principal 3D trou noir + bouton accès rapide `mc.hypixel.net` (`GuiPureMainMenu`). |
| 15 | `wld_discord_status_fmt` | Server Privacy / Masquer les IP privées | OFF | Autorisé | Remplace les IP numériques privées par « Serveur Privé » dans le widget `hud_server_ip`. |
| 16 | `wld_auto_sprint_resume` | Inventory Move Sync / Reprise des touches | **ON** | Autorisé | Resynchronise l'état physique de vos touches ZQSD/Saut/Sprint *uniquement après* fermeture d'un GUI (`MixinMinecraft.java:335`, jamais de déplacement pendant un inventaire ouvert). |

### 3.6 ENGINE (`eng_*` — 28 modules)

Tous les 28 modules moteur sont activés par défaut (`ON`), strictement dédiés aux performances de rendu GPU/CPU côté client, et **100 % autorisés sur Hypixel** (zéro altération de physique serveur, de hitbox ou de paquets réseau).

| # | ID | Nom (EN / FR) | Défaut (ON/OFF) | Statut Hypixel | Notes / Impact |
| :-: | :--- | :--- | :-: | :--- | :--- |
| 1 | `eng_region_multidraw` | Region GPU MultiDraw / Régions GPU (EBO) | **ON** | Autorisé | Batching terrain GPU (`GL14.glMultiDrawArrays` / EBO), strictement équivalent au rendu terrain vanilla. |
| 2 | `eng_island_core_cull` | Island Core Unloading / Intérieur des îles | **ON** | Autorisé | Ignore uniquement les faces de blocs totalement entourés de blocs opaques (préserve lits, coffres et cavités visibles ; aucun effet X-Ray). |
| 3 | `eng_smart_chunk_updates` | Smart Dynamic Chunks / Priorité des chunks | **ON** | Autorisé | Priorise le rebuild visuel des chunks modifiés près du joueur, des lits, générateurs et explosions (`S27PacketExplosion`). |
| 4 | `eng_menu_world_unload` | Max Menu Unloading / Allègement en menu | **ON** | Autorisé | Allège le rendu monde et les reflets en boutique/inventaire ouvert (`MenuUnloadManager`). |
| 5 | `eng_lazy_terrain_bfs` | Lazy Chunk Loading / Visibilité terrain | **ON** | Autorisé | Évite de recalculer le graphe BFS des chunks visibles lorsque la caméra reste immobile. |
| 6 | `eng_frustum_pvertex` | Fast Frustum Culling / Frustum rapide | **ON** | Autorisé | Test frustum P-vertex mathématiquement équivalent au test AABB 8 sommets. |
| 7 | `eng_fbo_blit_gl30` | Hardware FBO Blit / Copie FBO directe | **ON** | Autorisé | Copie matérielle `GL30.glBlitFramebuffer` du framebuffer final. |
| 8 | `eng_no_gl_error` | No glGetError Stalls / Sans glGetError | **ON** | Autorisé | Supprime les appels bloquants `glGetError()` par frame côté pilote GPU. |
| 9 | `eng_smart_animations` | Smart Animations / Textures visibles | **ON** | Autorisé | Met à jour uniquement les textures animées visibles à l'écran (eau, lave, feu). |
| 10 | `eng_entity_culling` | Entity Culling / Culling d'entités | **ON** | Autorisé | Masque uniquement les entités trop lointaines (`max_dist`, plancher 48 m pour les joueurs) ou cachées derrière des murs opaques (`OcclusionCuller` > 10 m, jamais de vision à travers les murs). |
| 11 | `eng_item_frame_opt` | Fast Item Frames / Cadres d'objets | **ON** | Autorisé | Limite la distance et le coût de rendu des cadres d'objets (`EntityItemFrame`). |
| 12 | `eng_player_opt` | Player LOD / Joueurs distants | **ON** | Autorisé | Allège les couches secondaires (flèches/détails) sur les joueurs éloignés en lobby. |
| 13 | `eng_baked_items` | Fast Item Rendering / Modèles d'objets | **ON** | Autorisé | Cache et fusionne localement les listes de quads des objets 3D. |
| 14 | `eng_tile_culling` | TileEntity Culling / Coffres et blocs | **ON** | Autorisé | Culling frustum et distance des coffres, lits et blocs spéciaux hors champ. |
| 15 | `eng_skull_cache` | Fast Skull Cache / Cache des têtes | **ON** | Autorisé | Met en cache les géométries/skins de têtes décoratives (`StaticSkullVbo`, très utile dans les lobbys Hypixel). |
| 16 | `eng_fast_font` | Fast Font Cache / Police rapide | **ON** | Autorisé | Cache O(1) des largeurs de chaînes et batching VBO/VAO (`FastFontBatcher`). |
| 17 | `eng_fast_scoreboard_gpu` | GPU Scoreboard Batch / Scoreboard groupé | **ON** | Autorisé | Rend le fond et le texte du scoreboard en un lot OpenGL zéro-allocation. |
| 18 | `eng_particle_engine` | Particle Culling / Limite de particules | **ON** | Autorisé | Ignore les particules hors frustum et plafonne le nombre actif par couche. |
| 19 | `eng_armor_stand_opt` | Armor Stand Optimizer / Supports d'armure | **ON** | Autorisé | Optimise le rendu et saute les lookups inutiles sur les hologrammes `ArmorStand` en lobby. |
| 20 | `eng_biome_cache` | Biome Color Cache / Couleurs de biomes | **ON** | Autorisé | Cache local des teintes de biome (herbe, feuillage, eau). |
| 21 | `eng_smooth_lighting_zero` | Zero-Alloc Smooth Lighting / Lumière sans alloc | **ON** | Autorisé | Tampons thread-local sans allocation pour l'éclairage ambiant (AO). |
| 22 | `eng_quad_radix_sort` | Fast Translucent Sort / Tri translucide | **ON** | Autorisé | Tri rapide sur tableaux primitifs pour l'eau et les vitres (`MixinWorldRenderer`). |
| 23 | `eng_chunk_threads` | Multi-Core Chunk Threads / Threads de chunks | **ON** | Autorisé | Parallélise la compilation des meshes de chunks sur plusieurs cœurs CPU. |
| 24 | `eng_skin_pacing` | Skin Upload Pacing / Chargement des skins | **ON** | Autorisé | Limite l'upload GPU à 1 skin joueur/frame pour supprimer les saccades en lobby Hypixel. |
| 25 | `eng_distant_glint` | Distant Glint Culling / Reflet à distance | **ON** | Autorisé | Coupe le reflet d'enchantement d'objets/items au-delà de 20 blocs. |
| 26 | `eng_void_fog_skip` | Disable Void Fog Loop / Sans brouillard vide | **ON** | Autorisé | Supprime les 1 000 échantillonnages/tick de particules de brouillard du vide côté client. |
| 27 | `eng_world_gc_guard` | Anti-Freeze GC Guard / Sans pause GC | **ON** | Autorisé | Évite les pauses `System.gc()` bloquantes lors des changements de lobby/serveur. |
| 28 | `eng_unfocused_saver` | Unfocused FPS Saver / Limite hors focus | **ON** | Autorisé | Plafonne les FPS (défaut `30 FPS`) lorsque la fenêtre du jeu est inactive. |

---

## 4. Vérification de Parité

- **Parité source Java (`MashModules.java` & `MashEnglishCatalog.java`) ↔ Documentation (`docs/hypixel-modules-compatibility.md`) :** **168/168 IDs exacts** (`66 HUD + 22 PVP + 24 VISUAL + 12 HYPIXEL + 16 WORLD + 28 ENGINE`), zéro module manquant, zéro doublon, zéro module supprimé, zéro blocage client.
- **Alignement `README.md` (`v1.0.19`) :** `README.md` et `docs/hypixel-modules-compatibility.md` documentent conjointement les **168 modules actifs et non bloqués** (dont `pvp_freelook` avec l'avertissement explicite **Débloqué — À vos risques sur Hypixel**).
