# 1. Atteindre 1600 FPS en OpenGL

**But :** passer d'environ 1242 à 1600 FPS dans le lobby de référence, soit de 0,81 à 0,63 ms par image.

## Déjà établi
La carte graphique n'est pas limitée par le nombre de pixels (voir [`etat.md`](../etat.md)). Le frein est le processeur, le pilote ou l'affichage Windows.

## Fait
Cache du HUD : l'interface est dessinée 125 fois par seconde dans une texture au lieu d'à chaque image. Mesuré ici sur processeur seul (rien n'est dessiné) : 2300 → 3650 FPS sans F3, 1200 → 2900 avec F3. Confirmé sur le PC de référence en 1.0.14 : 1570 FPS sans F3.

Pièges connus : Forge change la transparence par `OpenGlHelper.glBlendFunc` sans passer par `GlStateManager` ; un texte dessiné sans mélange avec une couleur presque transparente (tableau des scores) doit recevoir une opacité pleine pendant la capture.

Vitres, glace et eau groupées (`core/TranslucentBatch.java`, 1.0.15) : toute la couche transparente part en un appel au lieu d'un par morceau de terrain. Scène d'essai : 97 → 6 appels de dessin au total. Mesuré ici sur processeur seul : 192 → 177 µs par image au premier essai, aucun écart net au second. Le gain sur le PC de référence reste à mesurer. Image comparée au dessin séparé en OpenGL et en Vulkan (Zink), avec pose et casse de vitres : au plus 19 pixels différents sur 922 000. Repli automatique sur l'ancien dessin sans OpenGL 4.3 ou en cas d'erreur.

F3 affiche une deuxième ligne, `[Monde]`, qui détaille terrain, vitres/eau, entités, ciel et visibilité.

Optimisations RD=16 360° & mouvement (1.0.17) : correctifs mouvement F1/F2/F3, `AdaptivePerformanceTuner`, `NametagBillboardEngine`, `ParticleBatcher` et optimisations terrain/entités/tuiles. Mesuré sur le PC de référence (lobby BedWars Hypixel, OpenGL sans bordure) : **1784.86 FPS** à RD=8 et **1773.60 FPS** à RD=16 (rotation 360° tout visible) — objectif des 1600 FPS dépassé.

## Étape suivante
Relever la ligne `[Monde]` dans le lobby de référence, puis traiter le poste le plus haut. Pistes repérées : `glUseProgram` est rappelé entre les couches opaques du terrain ; `enableStandardItemLighting` renvoie la position des lampes plusieurs fois par image.

| Valeur la plus haute | Piste |
|---|---|
| `monde` | Lire la ligne `[Monde]` |
| `HUD` | Tableau des scores, barre de boss, texte : garder en cache ce qui ne change pas. F3 lui-même gonfle cette valeur |
| `tick` | Mise à jour des entités hors écran |
| `affichage` | Attente dans `Display.update()` : file du pilote, carte graphique ou composition Windows. Comparer à `GPU` |
| `reste` | Tout ce qui n'est pas mesuré : copie de l'image vers l'écran, entrées, son. Ajouter un repère avant de corriger |

Si `GPU` est proche du temps total, la carte est bien occupée, mais par le nombre d'objets et non par les pixels.

## Indices
- Le lobby contient environ 660 entités, presque toutes masquées (`E: 1/658`). Un essai local avec 640 entités hors écran coûtait environ 90 µs de processeur par image, réparti, sans point dominant.
- 663 morceaux de terrain partaient en 145 appels de dessin, sans doute surtout des vitres (hypothèse) : à revérifier avec le dessin groupé.

## Terminé quand
Le propriétaire mesure 1600 FPS, ou une mesure montre que le reste ne dépend pas du client. Faire aussi confirmer que l'autre launcher est mesuré au même endroit, à la même résolution et à la même distance.
