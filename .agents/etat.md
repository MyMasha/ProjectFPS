# État du projet (28 décembre 2026)

Dernière version : **1.0.13**. La 1.0.12 contenait l'audit complet corrigé et l'optimisation.

Nouveautés de la 1.0.13 :
- ligne `[Image]` dans F3, qui montre où part le temps de chaque image (`core/FrameCost.java`) ;
- conseil d'affichage corrigé dans les réglages du launcher.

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

### Mesures à ne pas utiliser
- Avec le menu pause ou un menu ouvert : le client ralentit exprès le rendu du monde.
- Avec le jeu en arrière-plan : le client se limite exprès à 60 FPS.
