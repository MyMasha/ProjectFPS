# Catalogue des Modules — 168 Modules Réels (Zéro Placebo)

MashClient embarque exactement **168 modules 100 % câblés et fonctionnels** : **66 modules HUD** + **102 modules non-HUD** (`22 PvP`, `24 Visual`, `12 Hypixel`, `16 World`, `28 Engine`).

> **Politique Zéro Placebo** : les **38 anciens modules non implémentés** ont été supprimés de `MashModules.java`, `MashEnglishCatalog.java` et `launcher/src/ui.html`. Les 2 modules `wld_waypoints_local` (coordonnées de mort) et `wld_disconnect_confirm` (confirmation de déconnexion) sont bel et bien implémentés et câblés via `dev.purefps.client.ComfortModules`. **Il est strictement interdit d'ajouter un module déclaratif sans consommateur runtime réel.**

---

## 1. Répartition Officielle des 168 Modules

| Catégorie (`MashCategory`) | Préfixe | Nombre | Consommateur principal |
| :--- | :--- | :---: | :--- |
| **HUD** | `hud_` | **66** | `MashHudRenderer.emitHudWidget(...)` (+ `MusicHudBridge` pour `hud_music`) |
| **PvP** | `pvp_` | **22** | `ClientEventBridge`, `ComfortModules` (`pvp_hitbox`), `ZoomController`, `MashHudRenderer`, Mixins (`EntityRenderer`, `ItemRenderer`, `RenderManager`, `RendererLivingEntity`, `GuiIngame`, `EffectRenderer`, `Entity`, `Minecraft`, `SoundManager`) |
| **Visual** | `vis_` | **24** | `ComfortModules` (`vis_block_overlay`, `vis_bossbar`), `FastNametagRenderer`, `TntTimerRenderer`, `FastScoreboardRenderer`, `MenuCursorRenderer`, Mixins (`RenderGlobal`, `EntityRenderer`, `World`, `GuiIngame`, `GuiPlayerTabOverlay`, `LayerCape`, `LayerArmorBase`, `TileEntitySignRenderer`, `RenderEntityItem`, `GuiContainer`, `EffectRenderer`) |
| **Hypixel** | `hyp_` | **12** | `HypixelChatTabsHelper`, `FastFontCaches`, `FastNametagRenderer`, `LowLatencyAudioConfigurator`, Mixins (`GuiNewChat`, `GuiChat`, `GuiPlayerTabOverlay`, `RenderEntityItem`) |
| **World** | `wld_` | **16** | `ComfortModules` (`wld_waypoints_local`, `wld_disconnect_confirm`, `wld_chunk_borders`), `BorderlessWindowHelper`, `AsyncScreenshotManager`, `LowLatencyAudioConfigurator`, `ClientEventBridge`, `MashHudRenderer`, Mixins (`Minecraft`, `ScreenShotHelper`, `SoundManager`, `GuiOverlayDebug`, `RenderGlobal`) |
| **Engine** | `eng_` | **28** | `PureFPSConfig` → moteurs `dev.purefps.core.*` & Mixins de performance |
| **TOTAL** | — | **168** | **100 % câblés & paritaires Java / Rust / HTML** |

---

## 2. Liste Canonique des 168 IDs de Modules

### 2.1 HUD (66)
`hud_watermark`, `hud_fps`, `hud_cps`, `hud_ping`, `hud_sprint`, `hud_keystrokes`, `hud_armor`, `hud_potions`, `hud_coords`, `hud_direction`, `hud_reach`, `hud_combo`, `hud_speed`, `hud_clock`, `hud_game_time`, `hud_memory`, `hud_frametime`, `hud_fps_graph`, `hud_cps_graph`, `hud_server_ip`, `hud_tps`, `hud_pack_display`, `hud_biome`, `hud_held_item`, `hud_arrow_count`, `hud_pot_count`, `hud_gapple_count`, `hud_pearl_count`, `hud_soup_count`, `hud_totem_block`, `hud_fireball_count`, `hud_bw_resources`, `hud_session_timer`, `hud_stopwatch`, `hud_pitch_yaw`, `hud_light_level`, `hud_saturation`, `hud_absorption`, `hud_xp_info`, `hud_day_counter`, `hud_chunk_coords`, `hud_entity_count`, `hud_vbo_stats`, `hud_cps_ratio`, `hud_hit_counter`, `hud_damage_taken`, `hud_target_hud`, `hud_mouse_stroker`, `hud_wasd_mini`, `hud_sneak_badge`, `hud_fly_speed`, `hud_ping_graph`, `hud_packet_rate`, `hud_weather_badge`, `hud_moon_phase`, `hud_durability_helmet`, `hud_durability_chest`, `hud_durability_legs`, `hud_durability_boots`, `hud_weapon_dura`, `hud_hotbar_mirror`, `hud_inventory_grid`, `hud_pearl_cooldown`, `hud_gapple_cooldown`, `hud_custom_label`, `hud_music`

### 2.2 PvP (22)
`pvp_crosshair`, `pvp_fov`, `pvp_zoom`, `pvp_toggle_sprint`, `pvp_hit_color`, `pvp_low_fire`, `pvp_no_hurtcam`, `pvp_viewmodel`, `pvp_old_animations`, `pvp_hitbox`, `pvp_particles_mult`, `pvp_freelook`, `pvp_snaplook`, `pvp_bow_charge_tint`, `pvp_damage_tint`, `pvp_minimal_bobbing`, `pvp_sound_hit_confirm`, `pvp_cursor_lock_fix`, `pvp_sprint_particles`, `pvp_bow_trajectory_fov`, `pvp_clean_water_overlay`, `pvp_clean_pumpkin`

### 2.3 Visual (24)
`vis_fullbright`, `vis_block_overlay`, `vis_time_changer`, `vis_weather_changer`, `vis_nametags`, `vis_scoreboard`, `vis_bossbar`, `vis_tab_list`, `vis_tnt_timer`, `vis_item_physics`, `vis_inv_shift_fix`, `vis_sky_color`, `vis_fog_customizer`, `vis_vignette_ctrl`, `vis_titles_scale`, `vis_crosshair_f3`, `vis_rain_splash`, `vis_cloud_height`, `vis_cape_physics`, `vis_armor_glint_toggle`, `vis_bed_hide_plates`, `vis_fireworks_ctrl`, `vis_gui_font_hd`, `vis_custom_pointer`

### 2.4 Hypixel (12)
`hyp_chat_pro`, `hyp_chat_tabs`, `hyp_autogg`, `hyp_nick_hider`, `hyp_levelhead_tab`, `hyp_uhc_overlay`, `hyp_compact_join_leave`, `hyp_mystery_dust_mute`, `hyp_hide_lobby_npcs_tags`, `hyp_tablist_ping_sort_col`, `hyp_guild_motd_clean`, `hyp_gg_filter`

### 2.5 World (16)
`wld_borderless`, `wld_mute_unfocused`, `wld_async_screenshots`, `wld_sound_limiter`, `wld_footstep_vol`, `wld_portal_sound_mute`, `wld_wither_dragon_mute`, `wld_f3_enhancer`, `wld_waypoints_local`, `wld_chunk_borders`, `wld_disconnect_confirm`, `wld_server_reconnect`, `wld_memory_cleaner`, `wld_custom_main_menu`, `wld_discord_status_fmt`, `wld_auto_sprint_resume`

- `wld_waypoints_local` (*Coordonnées de mort*) : câblé via `ComfortModules.onDeathScreen` (`GuiOpenEvent` sur `GuiGameOver`, affiche la position `X / Y / Z` de mort dans le chat).
- `wld_disconnect_confirm` (*Confirmation déconnexion*) : câblé via `ComfortModules.onPauseMenuButton` (`GuiScreenEvent.ActionPerformedEvent.Pre` sur `GuiIngameMenu`, fenêtre de double-clic 4 s + option `pvp_only`).

### 2.6 Engine (28)
`eng_region_multidraw`, `eng_island_core_cull`, `eng_smart_chunk_updates`, `eng_menu_world_unload`, `eng_lazy_terrain_bfs`, `eng_frustum_pvertex`, `eng_fbo_blit_gl30`, `eng_no_gl_error`, `eng_smart_animations`, `eng_entity_culling`, `eng_item_frame_opt`, `eng_player_opt`, `eng_baked_items`, `eng_tile_culling`, `eng_skull_cache`, `eng_fast_font`, `eng_fast_scoreboard_gpu`, `eng_particle_engine`, `eng_armor_stand_opt`, `eng_biome_cache`, `eng_smooth_lighting_zero`, `eng_quad_radix_sort`, `eng_chunk_threads`, `eng_skin_pacing`, `eng_distant_glint`, `eng_void_fog_skip`, `eng_world_gc_guard`, `eng_unfocused_saver`

### 2.7 Modules Retirés Définitivement (38 ex-placebos — ne pas réintroduire sans implémentation complète)
- **PvP (8)** : `pvp_shield_sword_pos`, `pvp_rod_tracer_vis`, `pvp_potion_glint_col`, `pvp_tall_grass_clear`, `pvp_team_marker`, `pvp_respawn_fast_ui`, `pvp_hotbar_lock`, `pvp_low_shield_fire_ext`
- **Visual (12)** : `vis_motion_blur`, `vis_menu_blur`, `vis_scrollable_tooltips`, `vis_clear_glass`, `vis_hurt_flash_sky`, `vis_void_tint`, `vis_glint_particles`, `vis_saturation_color`, `vis_hotbar_style`, `vis_xp_bar_clean`, `vis_beacon_beam`, `vis_falling_blocks`
- **Hypixel (14)** : `hyp_autotip_reminder`, `hyp_bedwars_team_color`, `hyp_skywars_perk_timer`, `hyp_bridge_goal_alert`, `hyp_chat_copy`, `hyp_friend_highlight`, `hyp_party_chat_badge`, `hyp_bed_destroy_alert`, `hyp_sumo_border_warn`, `hyp_quick_play_menu`, `hyp_kill_counter`, `hyp_winstreak_tracker`, `hyp_chat_search`, `hyp_anti_portal_trap_ui`
- **World (4)** : `wld_lighting_debug`, `wld_horse_stats`, `wld_book_page_num`, `wld_sign_search`

---

## 3. Checklist Obligatoire en 6 Étapes (Ajouter ou Modifier un Module)

Toute création ou modification de module **DOIT** traverser ces 6 étapes dans l'ordre :

1. **`src/main/java/dev/purefps/module/MashModules.java`**
   - Enregistrer le module avec son `id` snake_case préfixé (`hud_`/`pvp_`/`vis_`/`hyp_`/`wld_`/`eng_`), sa `MashCategory`, son état par défaut et ses `MashSetting` (`Boolean`, `Number`, `Mode`, `Keybind`, `Color`).
   - Si lié à `PureFPSConfig` : mettre à jour **les deux sens** — `syncFromPureConfig()` ET `pushModuleToPureConfig()` (et `pushEngineSettingsToPureConfig()` si sous-réglage moteur).
   - Mettre à jour `syncRuntimeFlags()` pour projeter l'état et les sous-réglages vers `MashFlags` en O(1).
2. **`src/main/java/dev/purefps/module/MashEnglishCatalog.java`**
   - Ajouter/mettre à jour le nom anglais, la description anglaise et les libellés EN de chaque sous-paramètre (le client supporte FR et EN dynamiquement, langue par défaut `en`).
3. **`src/main/java/dev/purefps/module/MashFlags.java`**
   - Ajouter les champs `public static volatile` primitifs nécessaires. **Ne jamais faire de lookup HashMap `MashModules.isOn(...)` / `num(...)` dans une boucle de rendu ou un Mixin hot-path !**
4. **`src/main/java/dev/purefps/config/PureFPSConfig.java`** *(uniquement si moteur, profil ou partagé avec le Launcher)*
   - Ajouter le champ statique, sa lecture/écriture dans `purefps.properties`, et ses valeurs dans `applyProfile(...)` (`FPS` / `BALANCED` / `QUALITY`).
5. **Mixin / Renderer / EventBridge**
   - Câbler le comportement réel en lisant `PureFPSConfig.enabled && MashFlags.<flag>`.
   - Vérifier que passer le module à **OFF** annule 100 % de l'effet en jeu (aucun `||` fantôme, aucun état transitoire bloqué).
   - Si nouveau Mixin : l'enregistrer dans `src/main/resources/mixins.purefps.json`.
6. **Launcher Rust/HTML & Tests de Parité**
   - `launcher/src/config.rs` : ajouter la clé dans `for_each_pure_setting!` (si `purefps.properties`) et dans `define_module_bidirectional_sync!` (si synchronisé avec `mashclient_modules.json`).
   - `launcher/src/ui.html` : ajouter l'entrée correspondante dans `MASH_CATALOG` (même `id`, catégorie, défauts et settings) + `MOD_TO_PURE_SETTING` / `ENGINE_DEFS` si mappé à `PureFPSConfig`.
   - **Tests** : exécuter `.\gradlew.bat test` et `cargo test` et vérifier la parité exacte des IDs entre `MashModules.java`, `MashEnglishCatalog.java` et `launcher/src/ui.html`.

---

## 4. Règles Critiques : Freelook & Autorité des Toggles

### 4.1 Contrat Freelook (`pvp_freelook`)
- **Modes Hold & Toggle** : contrôlés par `MashFlags.freelookToggleMode` (`false` = Hold par défaut, `true` = Toggle).
- **Entrées & Focus Windows/LWJGL2** :
  - Utiliser un check de focus stable (`BorderlessWindowHelper.isCachedDisplayActive()` / `mc.inGameHasFocus`) afin qu'Alt gauche (`WM_SYSKEYDOWN` / `SC_KEYMENU`) ne coupe pas aléatoirement le Freelook.
  - Verrouiller/ignorer les cycles `F5` pendant que `MashFlags.freelookActive == true` pour empêcher de repasser en 1re personne avec la souris découplée du corps.
- **Cycle de vie & restauration `thirdPersonView`** :
  - Sauvegarder la vue avant activation dans `MashFlags.freelookSavedThirdPerson` (`-1` si inactif).
  - Restaurer `mc.gameSettings.thirdPersonView` **avant** de remettre `freelookActive = false` dans tous les cas : relâchement, désactivation du module dans `syncRuntimeFlags()`, changement de monde (`loadWorld(world != null)`), et déconnexion (`loadWorld(null)` / `WorldEvent.Unload`).
  - Maintenir `prevFreelookYaw` / `prevFreelookPitch` pour une interpolation sub-frame fluide et garder le swap angles actif sur `orientCamera` + `ActiveRenderInfo` + `setupTerrain` + `RenderManager` (voir [RENDERING_INVARIANTS.md](RENDERING_INVARIANTS.md#invariant-8--freelook-yawpitch-maintenu-sur-setupterrain-activerenderinfo--rendermanager)).
- **Mapping souris Launcher (`ui.html`)** :
  - En DOM : `e.button === 1` = Molette, `e.button === 2` = Clic Droit.
  - En LWJGL 2 : `-98` (`-100 + 2`) = Molette, `-99` (`-100 + 1`) = Clic Droit.
  - Toujours convertir `e.button === 1 → -98` et `e.button === 2 → -99` dans la capture de keybind du Launcher.

### 4.2 Autorité Unique & Anti-Réactivation des Toggles
- **`eng_entity_culling`** :
  - `PureFPSConfig.entityOcclusionCulling` est toujours calculé comme `isOn("eng_entity_culling") && bool("eng_entity_culling", "occlusion", true)` (à la fois dans `pushModuleToPureConfig()` et `pushEngineSettingsToPureConfig()`).
  - Côté Launcher (`config.rs` et `ui.html`), `eng_entity_culling` est mappé sur `entity_distance_culling` (et non `entity_occlusion_culling`) pour correspondre exactement à `MashModules.syncFromPureConfig()`.
- **Découplage sous-paramètres (`pvp_no_hurtcam` & `pvp_toggle_sprint`)** :
  - `syncFromPureConfig()` ne doit jamais désactiver `pvp_no_hurtcam` quand `shake_pct > 1%`, ni désactiver `pvp_toggle_sprint` en mode Toggle Sneak seul (`sprint_on = false, sneak_on = true`).
  - Désactiver `pvp_toggle_sprint` coupe immédiatement `MashFlags.sneakerActive` et empêche `hud_sprint` d'afficher « Sprint actif ».
- **Autorité exclusive des distance cullers** :
  - `vis_cape_physics` (`MixinLayerCape`) dépend **uniquement** de `MashFlags.capeCullEnabled`.
  - `vis_armor_glint_toggle` (`MixinLayerArmorBase`) dépend **uniquement** de `MashFlags.armorGlintLimitEnabled`.
  - `vis_bed_hide_plates` (`MixinTileEntitySignRenderer`) dépend **uniquement** de `MashFlags.signTextLimitEnabled`.
  - `wld_async_screenshots` (`MixinScreenShotHelper`) dépend de `MashFlags.asyncScreenshotsEnabled`.
- **Synchronisation des profils & F11** :
  - Changer un profil dans `GuiMashClientMenu` marque `PureFPSConfig` et `MashModules` dirty (et sauvegarde dans le bon ordre).
  - Appuyer sur `F11` (`MixinMinecraft.toggleFullscreen`) resynchronise `MashModules.syncFromPureConfig()` pour garder `wld_borderless` aligné.
  - Modifier un module lié aux profils in-game appelle `PureFPSConfig.refreshProfileAfterManualEdit()` pour basculer `activeProfile` en `CUSTOM`.
