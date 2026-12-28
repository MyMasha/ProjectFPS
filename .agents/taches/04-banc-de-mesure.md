# 4. Banc de mesure dans le dépôt

**Constat :** les essais de vitesse de la 1.0.12 ont utilisé des scripts temporaires qui ne sont pas dans le dépôt.

**À faire :** ajouter sous `scripts/bench/` un petit mod de test et un script qui :
- crée un monde plat fixe, place des entités en nombre choisi (devant ou derrière la caméra), chauffe environ 17 s puis mesure 9 s ;
- écrit FPS moyen, temps processeur par image et une capture d'écran ;
- compare Forge seul et MashClient.

**Réglages utiles sous Linux avec Xvfb :**
- processeur seul (rien n'est dessiné) : `GALLIUM_NOOP=1 LIBGL_ALWAYS_SOFTWARE=1`
- Vulkan logiciel : `LIBGL_ALWAYS_SOFTWARE=1 LIBGL_KOPPER_DRI2=1 MESA_LOADER_DRIVER_OVERRIDE=zink GALLIUM_DRIVER=zink`

**Piège :** sans fenêtre active, le client se limite à 60 FPS. Couper ce limiteur dans la configuration de test.

**Résultats 1.0.12 pour comparaison (120 entités) :** processeur seul 3250 FPS contre 815 pour Forge ; Vulkan logiciel 101 contre 33.
