# 1. Atteindre 1600 FPS en OpenGL

**But :** passer d'environ 1242 à 1600 FPS dans le lobby de référence, soit de 0,81 à 0,63 ms par image.

## Déjà établi
La carte graphique n'est pas limitée par le nombre de pixels (voir [`etat.md`](../etat.md)). Le frein est le processeur, le pilote ou l'affichage Windows.

## Fait
Cache du HUD : l'interface est dessinée 125 fois par seconde dans une texture au lieu d'à chaque image. Mesuré ici sur processeur seul (rien n'est dessiné) : 2300 → 3650 FPS sans F3, 1200 → 2900 avec F3. Confirmé sur le PC de référence en 1.0.14 : 1570 FPS sans F3.

Pièges connus : Forge change la transparence par `OpenGlHelper.glBlendFunc` sans passer par `GlStateManager` ; un texte dessiné sans mélange avec une couleur presque transparente (tableau des scores) doit recevoir une opacité pleine pendant la capture.

Vitres, glace et eau groupées (`core/TranslucentBatch.java`, 1.0.15) : toute la couche transparente part en un appel au lieu d'un par morceau de terrain. Scène d'essai : 97 → 6 appels de dessin au total. Mesuré ici sur processeur seul : 192 → 177 µs par image au premier essai, aucun écart net au second. Le gain sur le PC de référence reste à mesurer. Image comparée au dessin séparé en OpenGL et en Vulkan (Zink), avec pose et casse de vitres : au plus 19 pixels différents sur 922 000. Repli automatique sur l'ancien dessin sans OpenGL 4.3 ou en cas d'erreur.

F3 affiche une deuxième ligne, `[Monde]`, qui détaille terrain, vitres/eau, entités, ciel et visibilité.

Tri des entités gardé jusqu'au tick suivant (`core/CullWindow.java`, pas encore publié) : les entités, têtes et panneaux écartés pour leur distance ou un mur ne sont plus retestés à chaque image. Refait si le tick change, si la caméra bouge d'un quart de bloc, si leur nombre change ou après 50 ms. Mesuré ici sur processeur seul, une fois : 205 → 143 µs par image (207 entités écartées ; environ 540 dans le lobby).

## Étape suivante
Confirmer `entities` sur le PC de référence (0,197 ms en 1.0.15), puis traiter `other` (0,130 ms), désormais séparé en particules, main et reste. Pistes : `glUseProgram` rappelé entre les couches opaques ; `enableStandardItemLighting` qui renvoie la position des lampes plusieurs fois par image.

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
- 663 morceaux de terrain partaient en 145 appels de dessin ; 13 depuis le dessin groupé des vitres (1.0.15).

## Terminé quand
Le propriétaire mesure 1600 FPS, ou une mesure montre que le reste ne dépend pas du client. Faire aussi confirmer que l'autre launcher est mesuré au même endroit, à la même résolution et à la même distance.
