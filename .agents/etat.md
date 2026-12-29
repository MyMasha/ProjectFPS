# État du projet (28 décembre 2026)

Dernière version : **1.0.15**. La 1.0.12 contenait l'audit complet corrigé et l'optimisation.

Nouveautés de la 1.0.13 :
- ligne `[Image]` dans F3, qui montre où part le temps de chaque image (`core/FrameCost.java`) ;
- conseil d'affichage corrigé dans les réglages du launcher.

Nouveauté de la 1.0.14 : cache du HUD (`core/HudCache.java`), avec l'interrupteur `/mashclient hudcache`.

Nouveautés de la 1.0.15 : vitres et eau dessinées en un seul appel (`core/TranslucentBatch.java`) et ligne `[Monde]` dans F3.

## Où se trouve quoi
| Sujet | Fichier (sous `src/main/java/dev/purefps/`) |
|---|---|
| Rendu du terrain, entités, tuiles | `mixin/MixinRenderGlobal.java` |
| Boucle de jeu, échange d'image, fenêtre | `mixin/MixinMinecraft.java` |
| Sans bordure, +1px, plein écran | `core/BorderlessWindowHelper.java` |
| Répartition du temps dans F3 | `core/FrameCost.java`, `mixin/MixinGuiOverlayDebug.java` |
| Mesure détaillée vers un CSV | `core/LiveFrameProfiler.java` (`-Dpurefps.liveProfOut=<fichier>`) |
| Détection du mode Vulkan | `core/VulkanBackendHelper.java` |
| Réglages et profils | `config/PureFPSConfig.java` |
| Lancement du jeu | `launcher/src/runner.rs` |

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

### 1.0.15, distance 12 (et non 8), autre endroit du lobby
`0.78 ms | GPU 0.35 | world 0.47 + HUD 0.06 + tick 0.03 + display 0.16 + other 0.06`
`terrain 0.089 + glass/water 0.023 + entities 0.197 + sky 0.019 + visibility 0.013 + other 0.130`

1309 FPS avec F3, 1475 sans. 13 appels de dessin au lieu de 147. Non comparable aux relevés précédents, pris à distance 8. Entités : 2 affichées sur 697, 541 écartées, plus 414 têtes et panneaux.

### Mesures à ne pas utiliser
- Avec le menu pause ou un menu ouvert : le client ralentit exprès le rendu du monde.
- Avec le jeu en arrière-plan : le client se limite exprès à 60 FPS.
